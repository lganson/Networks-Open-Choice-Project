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
    private final TransferStats stats = new TransferStats();
    private int nextSeqStart = 0;

    public SrSender(TransmissionLayer layer) {
        this(layer, 8, 100, 100);
    }

    public SrSender(TransmissionLayer layer, int windowSize, long timeoutMs) {
        this(layer, windowSize, timeoutMs, 100);
    }

    public SrSender(TransmissionLayer layer, int windowSize, long timeoutMs, int maxRetries) {
        if (windowSize < 1) {
            throw new IllegalArgumentException("Window size must be >= 1");
        }
        this.layer = layer;
        this.windowSize = windowSize;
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

        int startSeq = nextSeqStart;
        int base = startSeq;
        int nextToSend = startSeq;
        int endSeq = startSeq + packets.size();
        nextSeqStart = endSeq;

        Set<Integer> acked = new HashSet<>();
        Map<Integer, Long> sendTimes = new HashMap<>();
        Map<Integer, Integer> retryCounts = new HashMap<>();

        while (base < endSeq) {
            // Send any unsent packets that fit in the window
            while (nextToSend < base + windowSize && nextToSend < endSeq) {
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
                if (response != null) {
                    if (!response.isValid()) {
                        stats.recordCorruptedPacketReceived();
                    } else if (response.getType() == Packet.Type.ACK) {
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
                                    }
                                }
                            }

                            while (acked.contains(base)) {
                                acked.remove(base);
                                base++;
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

                                    while (acked.contains(base)) {
                                        acked.remove(base);
                                        base++;
                                    }
                                }
                            } else if (ackNum < base) {
                                stats.recordDuplicateAck();
                            }
                        }
                    }
                }
            }

            // Retransmit only packets whose individual timers have expired
            now = System.currentTimeMillis();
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
