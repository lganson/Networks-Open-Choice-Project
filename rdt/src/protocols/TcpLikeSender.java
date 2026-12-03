package protocols;

import core.*;
import transport.*;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * TCP-Like (Reno / NewReno) User-Space RDT Sender over TransmissionLayer.
 * Implements SYN handshake for initial RTT measurement, cumulative ACKs,
 * Jacobson-Karels adaptive RTO, 3-dup-ACK fast retransmit / fast recovery,
 * and AIMD congestion control (Slow Start + Congestion Avoidance).
 */
public class TcpLikeSender implements RdtSender {
    private static final int DEFAULT_MAX_CWND = 64;
    private static final long MIN_RTO_MS = 30;
    private static final long MAX_RTO_MS = 2000;

    private final TransmissionLayer layer;
    private final int maxCwnd;
    private final long initialTimeoutMs;
    private final int maxRetries;
    private final TransferStats stats = new TransferStats();

    private boolean connected = false;
    private int nextSeqStart = 0;

    // Congestion control & RTT state
    private double cwnd = 2.0;
    private double ssthresh = 32.0;
    private double estimatedRttMs;
    private double devRttMs;
    private long rtoMs;

    public TcpLikeSender(TransmissionLayer layer) {
        this(layer, DEFAULT_MAX_CWND, 100, 100);
    }

    public TcpLikeSender(TransmissionLayer layer, long initialTimeoutMs) {
        this(layer, DEFAULT_MAX_CWND, initialTimeoutMs, 100);
    }

    public TcpLikeSender(TransmissionLayer layer, int maxCwnd, long initialTimeoutMs, int maxRetries) {
        this.layer = layer;
        this.maxCwnd = Math.max(2, maxCwnd);
        this.initialTimeoutMs = Math.max(MIN_RTO_MS, initialTimeoutMs);
        this.maxRetries = maxRetries;
        this.estimatedRttMs = this.initialTimeoutMs / 2.0;
        this.devRttMs = this.initialTimeoutMs / 4.0;
        this.rtoMs = this.initialTimeoutMs;
    }

    private void ensureConnected() throws Exception {
        if (connected) {
            return;
        }
        Packet syn = Packet.createSyn(0, new byte[0]);
        int attempts = 0;
        while (true) {
            if (attempts == 0) {
                stats.recordOriginalPacketSent();
            } else {
                stats.recordRetransmission();
            }

            long sentAt = System.currentTimeMillis();
            layer.send(syn);
            long deadline = sentAt + initialTimeoutMs;

            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    stats.addErrorHandlingTimeMs(System.currentTimeMillis() - sentAt);
                    break;
                }
                Packet resp = layer.receive(remaining);
                if (resp == null) {
                    stats.addErrorHandlingTimeMs(System.currentTimeMillis() - sentAt);
                    break;
                }
                if (!resp.isValid()) {
                    stats.recordCorruptedPacketReceived();
                    continue;
                }
                if (resp.getType() == Packet.Type.ACK && resp.getAckNum() == 0) {
                    if (attempts == 0) {
                        double sampleRtt = Math.max(1.0, System.currentTimeMillis() - sentAt);
                        estimatedRttMs = sampleRtt;
                        devRttMs = sampleRtt / 2.0;
                        recomputeRto();
                    }
                    connected = true;
                    return;
                }
            }

            attempts++;
            if (maxRetries > 0 && attempts >= maxRetries) {
                throw new IllegalStateException("TCP-like SYN handshake timed out");
            }
        }
    }

    @Override
    public void sendData(byte[] data) throws Exception {
        if (stats.getStartTimeMs() == 0) {
            stats.start();
        }
        ensureConnected();

        List<Packet> packets = RdtUtils.chunkData(data, nextSeqStart);
        if (packets.isEmpty()) {
            return;
        }

        int startSeq = nextSeqStart;
        int base = startSeq;
        int nextToSend = startSeq;
        int endSeq = startSeq + packets.size();
        nextSeqStart = endSeq;

        Map<Integer, Long> sendTimes = new HashMap<>();
        Set<Integer> retransmitted = new HashSet<>();

        int dupAckCount = 0;
        int recover = -1;
        int consecutiveTimeouts = 0;
        int backoffMultiplier = 1;

        while (base < endSeq) {
            int effectiveWindow = Math.max(1, Math.min(maxCwnd, (int) Math.floor(cwnd)));
            while (nextToSend < base + effectiveWindow && nextToSend < endSeq) {
                Packet pkt = packets.get(nextToSend - startSeq);
                layer.send(pkt);
                stats.recordOriginalPacketSent();
                sendTimes.put(nextToSend, System.currentTimeMillis());
                nextToSend++;
            }

            long baseSentAt = sendTimes.getOrDefault(base, System.currentTimeMillis());
            long currentRto = Math.min(MAX_RTO_MS, rtoMs * backoffMultiplier);
            long remaining = (baseSentAt + currentRto) - System.currentTimeMillis();

            if (remaining > 0) {
                Packet resp = layer.receive(remaining);
                if (resp != null) {
                    if (!resp.isValid()) {
                        stats.recordCorruptedPacketReceived();
                        continue;
                    }

                    if (resp.getType() == Packet.Type.ACK) {
                        int ackNum = resp.getAckNum();
                        if (ackNum > base && ackNum <= nextToSend) {
                            long now = System.currentTimeMillis();
                            int newlyAcked = ackNum - base;

                            // Karn's algorithm: update RTT only for single-packet, non-retransmitted ACKs
                            // (multi-packet cumulative ACKs after a stall reflect the lost packet's delay, not link RTT)
                            if (newlyAcked == 1 && !retransmitted.contains(base)) {
                                Long sentAt = sendTimes.get(base);
                                if (sentAt != null) {
                                    updateRtt(now - sentAt);
                                }
                            }

                            for (int s = base; s < ackNum; s++) {
                                stats.addBytesTransferred(packets.get(s - startSeq).getPayload().length);
                                sendTimes.remove(s);
                                retransmitted.remove(s);
                            }

                            base = ackNum;
                            dupAckCount = 0;
                            consecutiveTimeouts = 0;
                            backoffMultiplier = 1;

                            if (recover != -1 && base <= recover) {
                                // NewReno partial ACK during fast recovery: retransmit next missing packet
                                layer.send(packets.get(base - startSeq));
                                stats.recordRetransmission();
                                retransmitted.add(base);
                                sendTimes.put(base, now);
                            } else {
                                if (recover != -1) {
                                    // Exiting fast recovery
                                    cwnd = ssthresh;
                                    recover = -1;
                                }
                                if (cwnd < ssthresh) {
                                    // Slow Start
                                    cwnd = Math.min(maxCwnd, cwnd + newlyAcked);
                                } else {
                                    // Congestion Avoidance
                                    cwnd = Math.min(maxCwnd, cwnd + (newlyAcked / cwnd));
                                }
                            }
                        } else if (ackNum == base && base < nextToSend) {
                            stats.recordDuplicateAck();
                            dupAckCount++;
                            if (dupAckCount == 3) {
                                if (recover == -1 || base > recover) {
                                    ssthresh = Math.max(2.0, cwnd / 2.0);
                                    cwnd = Math.min(maxCwnd, ssthresh + 3.0);
                                    recover = nextToSend - 1;
                                }
                                layer.send(packets.get(base - startSeq));
                                stats.recordRetransmission();
                                retransmitted.add(base);
                                sendTimes.put(base, System.currentTimeMillis());
                            } else if (dupAckCount > 3 && recover != -1) {
                                cwnd = Math.min(maxCwnd, cwnd + 1.0);
                            }
                        }
                    }
                    continue;
                }
            }

            // RTO Timeout: drop cwnd to 1 (Slow Start) and retransmit oldest unacked packet
            consecutiveTimeouts++;
            if (maxRetries > 0 && consecutiveTimeouts > maxRetries) {
                throw new IllegalStateException("Max retries exceeded in TCP-like sender at base=" + base);
            }

            long now = System.currentTimeMillis();
            stats.addErrorHandlingTimeMs(now - baseSentAt);

            ssthresh = Math.max(2.0, cwnd / 2.0);
            cwnd = 1.0;
            dupAckCount = 0;
            recover = -1;
            backoffMultiplier = Math.min(8, backoffMultiplier * 2);

            layer.send(packets.get(base - startSeq));
            stats.recordRetransmission();
            retransmitted.add(base);
            sendTimes.put(base, System.currentTimeMillis());
        }
    }

    private void updateRtt(long sampleRttMs) {
        double sample = Math.max(1.0, sampleRttMs);
        estimatedRttMs = 0.875 * estimatedRttMs + 0.125 * sample;
        devRttMs = 0.75 * devRttMs + 0.25 * Math.abs(sample - estimatedRttMs);
        recomputeRto();
    }

    private void recomputeRto() {
        // RFC 6298 clock-granularity safety floor prevents RTO collapsing onto RTT on zero-jitter links
        long computed = Math.round(estimatedRttMs + Math.max(25.0, 4.0 * devRttMs));
        rtoMs = Math.max(MIN_RTO_MS, Math.min(MAX_RTO_MS, computed));
    }

    @Override
    public void finish() throws Exception {
        if (stats.getStartTimeMs() == 0) {
            stats.start();
        }
        ensureConnected();

        int finSeq = nextSeqStart;
        int expectedFinAck = finSeq + 1;
        Packet fin = Packet.createFin(finSeq);
        int attempts = 0;

        while (true) {
            if (attempts == 0) {
                stats.recordOriginalPacketSent();
            } else {
                stats.recordRetransmission();
            }

            long sentAt = System.currentTimeMillis();
            layer.send(fin);
            long deadline = sentAt + rtoMs;

            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    stats.addErrorHandlingTimeMs(System.currentTimeMillis() - sentAt);
                    break;
                }
                Packet resp = layer.receive(remaining);
                if (resp == null) {
                    stats.addErrorHandlingTimeMs(System.currentTimeMillis() - sentAt);
                    break;
                }
                if (!resp.isValid()) {
                    stats.recordCorruptedPacketReceived();
                    continue;
                }
                if (resp.getType() == Packet.Type.ACK && resp.getAckNum() == expectedFinAck) {
                    nextSeqStart++;
                    stats.finish();
                    return;
                }
            }

            attempts++;
            if (attempts >= RdtUtils.DEFAULT_MAX_FIN_RETRIES) {
                nextSeqStart++;
                stats.finish();
                return;
            }
        }
    }

    @Override
    public TransferStats getStats() {
        return stats;
    }

    @Override
    public RdtProtocol getProtocol() {
        return RdtProtocol.TCP_LIKE;
    }
}
