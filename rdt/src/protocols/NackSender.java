package protocols;

import core.*;
import transport.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * NACK-Based RDT Sender.
 * Streams DATA packets without waiting for per-packet ACKs.
 * Retransmits immediately upon receiving gap-triggered NACKs, and uses FIN
 * to verify all packets (including tail drops) have arrived before completing.
 */
public class NackSender implements RdtSender {
    private final TransmissionLayer layer;
    private final long timeoutMs;
    private final int maxRetries;
    private final TransferStats stats = new TransferStats();
    private final Map<Integer, Packet> sentPackets = new HashMap<>();
    private final Map<Integer, Long> lastRetxTime = new HashMap<>();
    private int nextSeqStart = 0;

    public NackSender(TransmissionLayer layer) {
        this(layer, 100, 100);
    }

    public NackSender(TransmissionLayer layer, long timeoutMs) {
        this(layer, timeoutMs, 100);
    }

    public NackSender(TransmissionLayer layer, long timeoutMs, int maxRetries) {
        this.layer = layer;
        this.timeoutMs = timeoutMs;
        this.maxRetries = maxRetries;
    }

    @Override
    public void sendData(byte[] data) throws Exception {
        if (stats.getStartTimeMs() == 0) {
            stats.start();
        }
        List<Packet> packets = RdtUtils.chunkData(data, nextSeqStart);
        if (packets.isEmpty()) {
            return;
        }

        for (Packet pkt : packets) {
            sentPackets.put(pkt.getSeqNum(), pkt);
            layer.send(pkt);
            stats.recordOriginalPacketSent();
            stats.addBytesTransferred(pkt.getPayload().length);
            nextSeqStart++;

            // Drain any NACKs that arrive during streaming periodically without stalling every 8 packets
            if (pkt.getSeqNum() % 256 == 255) {
                drainIncomingNacks();
            }
        }
    }

    private void drainIncomingNacks() throws Exception {
        while (true) {
            Packet pkt = layer.pollNow();
            if (pkt == null) {
                break;
            }
            handleNackPacket(pkt);
        }
    }

    private void handleNackPacket(Packet pkt) throws Exception {
        if (!pkt.isValid()) {
            stats.recordCorruptedPacketReceived();
            return;
        }
        if (pkt.getType() == Packet.Type.NACK) {
            int missingSeq = pkt.getSeqNum();
            Packet missing = sentPackets.get(missingSeq);
            if (missing != null) {
                long now = System.currentTimeMillis();
                Long last = lastRetxTime.get(missingSeq);
                if (last == null || (now - last) >= Math.max(10, timeoutMs / 2)) {
                    layer.send(missing);
                    stats.recordRetransmission();
                    lastRetxTime.put(missingSeq, now);
                }
            }
        }
    }

    @Override
    public void finish() throws Exception {
        if (stats.getStartTimeMs() == 0) {
            stats.start();
        }
        Packet fin = Packet.createFin(nextSeqStart);
        int finAttempts = 0;
        int silentTimeouts = 0;

        while (true) {
            if (finAttempts == 0) {
                stats.recordOriginalPacketSent();
            } else {
                stats.recordRetransmission();
            }

            long sendTime = System.currentTimeMillis();
            layer.send(fin);
            long deadline = sendTime + timeoutMs;
            boolean receivedAnyNack = false;

            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    if (!receivedAnyNack) {
                        stats.addErrorHandlingTimeMs(System.currentTimeMillis() - sendTime);
                    }
                    break;
                }

                Packet response = layer.receive(remaining);
                if (response == null) {
                    if (!receivedAnyNack) {
                        stats.addErrorHandlingTimeMs(System.currentTimeMillis() - sendTime);
                    }
                    break;
                }

                if (!response.isValid()) {
                    stats.recordCorruptedPacketReceived();
                    continue;
                }

                if (response.getType() == Packet.Type.ACK && response.getAckNum() == nextSeqStart) {
                    nextSeqStart++;
                    sentPackets.clear();
                    lastRetxTime.clear();
                    stats.finish();
                    return;
                } else if (response.getType() == Packet.Type.NACK) {
                    receivedAnyNack = true;
                    handleNackPacket(response);
                    // Extend deadline slightly while actively repairing NACKs
                    deadline = Math.max(deadline, System.currentTimeMillis() + Math.min(30, timeoutMs / 2));
                }
            }

            finAttempts++;
            if (receivedAnyNack) {
                silentTimeouts = 0;
            } else {
                silentTimeouts++;
            }
            if (silentTimeouts >= RdtUtils.DEFAULT_MAX_FIN_RETRIES || (maxRetries > 0 && finAttempts >= maxRetries)) {
                sentPackets.clear();
                lastRetxTime.clear();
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
        return RdtProtocol.NACK_BASED;
    }
}
