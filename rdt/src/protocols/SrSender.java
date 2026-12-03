package protocols;

import core.*;
import transport.*;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Selective Repeat (SR) Sender.
 * Uses a sliding window with per-packet timers and selective ACKs,
 * retransmitting only individual packets that time out.
 */
public class SrSender implements RdtSender {
    private final TransmissionLayer layer;
    private final int windowSize;
    private final long timeoutMs;
    private final int maxRetries;
    private final boolean enableCongestionAndFastRetx;
    private final TransferStats stats = new TransferStats();
    private int nextSeqStart = 0;

    public SrSender(TransmissionLayer layer) {
        this(layer, 8, 100, 100, true);
    }

    public SrSender(TransmissionLayer layer, int windowSize, long timeoutMs) {
        this(layer, windowSize, timeoutMs, 100, true);
    }

    public SrSender(TransmissionLayer layer, int windowSize, long timeoutMs, int maxRetries) {
        this(layer, windowSize, timeoutMs, maxRetries, true);
    }

    public SrSender(TransmissionLayer layer, int windowSize, long timeoutMs, int maxRetries, boolean enableCongestionAndFastRetx) {
        if (windowSize < 1) {
            throw new IllegalArgumentException("Window size must be >= 1");
        }
        this.layer = layer;
        this.windowSize = windowSize;
        this.timeoutMs = timeoutMs;
        this.maxRetries = maxRetries;
        this.enableCongestionAndFastRetx = enableCongestionAndFastRetx;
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

        int startSeq = nextSeqStart;
        int base = startSeq;
        int nextToSend = startSeq;
        int endSeq = startSeq + packets.size();
        nextSeqStart = endSeq;

        Set<Integer> acked = new HashSet<>();
        Map<Integer, Long> sendTimes = new HashMap<>();
        Map<Integer, Integer> retryCounts = new HashMap<>();

        boolean congestionControl = enableCongestionAndFastRetx && windowSize > 16;
        double cwnd = congestionControl ? Math.min(windowSize, 64.0) : windowSize;
        double ssthresh = windowSize * 0.75;
        double minCwnd = Math.min(windowSize, 64.0);
        int lastFastRetxSeq = -1;
        long lastFastRetxAt = 0;
        long lastBackoffAt = 0;

        while (base < endSeq) {
            int effectiveWindow = congestionControl
                    ? Math.max(4, Math.min(windowSize, (int) Math.floor(cwnd)))
                    : windowSize;

            // Send any unsent packets that fit in the current window
            while (nextToSend < base + effectiveWindow && nextToSend < endSeq) {
                Packet pkt = packets.get(nextToSend - startSeq);
                layer.send(pkt);
                stats.recordOriginalPacketSent();
                sendTimes.put(nextToSend, System.currentTimeMillis());
                retryCounts.put(nextToSend, 0);
                nextToSend++;
            }

            // Compute time until the earliest unacked packet times out
            long now = System.currentTimeMillis();
            long earliestDeadline = Long.MAX_VALUE;
            for (long t : sendTimes.values()) {
                long deadline = t + timeoutMs;
                if (deadline < earliestDeadline) {
                    earliestDeadline = deadline;
                }
            }

            long waitMs = earliestDeadline - now;
            if (waitMs > 0) {
                Packet response = layer.receive(waitMs);
                boolean hadLossSignal = false;
                while (response != null) {
                    if (!response.isValid()) {
                        stats.recordCorruptedPacketReceived();
                    } else if (response.getType() == Packet.Type.ACK) {
                        int newlyAcked = processAck(response, base, nextToSend, startSeq, packets, acked, sendTimes, retryCounts);
                        if (newlyAcked > 0 && congestionControl) {
                            if (cwnd < ssthresh) {
                                cwnd = Math.min(windowSize, cwnd + newlyAcked);
                            } else {
                                cwnd = Math.min(windowSize, cwnd + (newlyAcked / cwnd));
                            }
                        }
                        while (acked.contains(base)) {
                            acked.remove(base);
                            base++;
                        }
                    }
                    response = layer.pollNow();
                }

                // 3-SACK Fast Retransmit for stalled head-of-line packet `base`
                now = System.currentTimeMillis();
                if (enableCongestionAndFastRetx && base < nextToSend && sendTimes.containsKey(base) && acked.size() >= 4) {
                    long baseSentAt = sendTimes.get(base);
                    long cooldown = Math.max(30, timeoutMs / 3);
                    if ((now - baseSentAt) >= cooldown && (lastFastRetxSeq != base || (now - lastFastRetxAt) >= cooldown)) {
                        layer.send(packets.get(base - startSeq));
                        stats.recordRetransmission();
                        sendTimes.put(base, now);
                        lastFastRetxSeq = base;
                        lastFastRetxAt = now;
                        hadLossSignal = true;
                    }
                }
                if (hadLossSignal && congestionControl && (now - lastBackoffAt) >= Math.max(40, timeoutMs / 2)) {
                    ssthresh = Math.max(minCwnd, cwnd * 0.85);
                    cwnd = ssthresh;
                    lastBackoffAt = now;
                }
            }

            // Retransmit only packets whose individual timers have expired
            now = System.currentTimeMillis();
            boolean timedOutAny = false;
            for (Map.Entry<Integer, Long> entry : sendTimes.entrySet()) {
                int seq = entry.getKey();
                long sentAt = entry.getValue();
                if (now - sentAt >= timeoutMs) {
                    int retries = retryCounts.getOrDefault(seq, 0) + 1;
                    if (maxRetries > 0 && retries > maxRetries) {
                        throw new IllegalStateException("Max retries exceeded in SR at seq=" + seq);
                    }
                    retryCounts.put(seq, retries);
                    stats.addErrorHandlingTimeMs(now - sentAt);
                    layer.send(packets.get(seq - startSeq));
                    stats.recordRetransmission();
                    entry.setValue(System.currentTimeMillis());
                    timedOutAny = true;
                }
            }
            if (timedOutAny && congestionControl && (now - lastBackoffAt) >= Math.max(40, timeoutMs / 2)) {
                ssthresh = Math.max(minCwnd, cwnd * 0.8);
                cwnd = ssthresh;
                lastBackoffAt = now;
            }
        }
    }

    private int processAck(
            Packet response,
            int base,
            int nextToSend,
            int startSeq,
            List<Packet> packets,
            Set<Integer> acked,
            Map<Integer, Long> sendTimes,
            Map<Integer, Integer> retryCounts
    ) {
        int newlyAcked = 0;
        if (response.isSackAck()) {
            int cumWatermark = response.getAckNum();
            int mask31 = response.getSackMask31();

            if (cumWatermark >= base) {
                int limit = Math.min(cumWatermark, nextToSend - 1);
                for (int s = base; s <= limit; s++) {
                    if (acked.add(s)) {
                        sendTimes.remove(s);
                        retryCounts.remove(s);
                        stats.addBytesTransferred(packets.get(s - startSeq).getPayload().length);
                        newlyAcked++;
                    }
                }
            } else if (mask31 == 0) {
                stats.recordDuplicateAck();
            }

            for (int i = 0; i < 31; i++) {
                if ((mask31 & (1 << i)) != 0) {
                    int sackSeq = cumWatermark + 2 + i;
                    if (sackSeq >= base && sackSeq < nextToSend && acked.add(sackSeq)) {
                        sendTimes.remove(sackSeq);
                        retryCounts.remove(sackSeq);
                        stats.addBytesTransferred(packets.get(sackSeq - startSeq).getPayload().length);
                        newlyAcked++;
                    }
                }
            }
        } else {
            int ackNum = response.getAckNum();
            if (ackNum >= base && ackNum < nextToSend) {
                if (acked.contains(ackNum)) {
                    stats.recordDuplicateAck();
                } else {
                    acked.add(ackNum);
                    sendTimes.remove(ackNum);
                    retryCounts.remove(ackNum);
                    stats.addBytesTransferred(packets.get(ackNum - startSeq).getPayload().length);
                    newlyAcked++;
                }
            } else if (ackNum < base) {
                stats.recordDuplicateAck();
            }
        }
        return newlyAcked;
    }

    @Override
    public void finish() throws Exception {
        if (stats.getStartTimeMs() == 0) {
            stats.start();
        }
        Packet fin = Packet.createFin(nextSeqStart);
        RdtUtils.sendReliablyStopAndWait(layer, fin, timeoutMs, RdtUtils.DEFAULT_MAX_FIN_RETRIES, stats);
        nextSeqStart++;
        stats.finish();
    }

    @Override
    public TransferStats getStats() {
        return stats;
    }

    @Override
    public RdtProtocol getProtocol() {
        return RdtProtocol.SELECTIVE_REPEAT;
    }
}
