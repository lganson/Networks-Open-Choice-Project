package protocols;

import core.*;
import transport.*;

import java.util.List;

/**
 * Go-Back-N (GBN) Sender.
 * Uses a sliding window with cumulative ACKs and a single timer for the oldest unacked packet.
 */
public class GbnSender implements RdtSender {
    private final TransmissionLayer layer;
    private final int windowSize;
    private final long timeoutMs;
    private final int maxRetries;
    private final TransferStats stats = new TransferStats();
    private int nextSeqStart = 0;

    public GbnSender(TransmissionLayer layer) {
        this(layer, 8, 100, 100);
    }

    public GbnSender(TransmissionLayer layer, int windowSize, long timeoutMs) {
        this(layer, windowSize, timeoutMs, 100);
    }

    public GbnSender(TransmissionLayer layer, int windowSize, long timeoutMs, int maxRetries) {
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

        long timerStartMs = System.currentTimeMillis();
        int consecutiveTimeouts = 0;

        while (base < endSeq) {
            // Fill the sliding window
            while (nextToSend < base + windowSize && nextToSend < endSeq) {
                Packet pkt = packets.get(nextToSend - startSeq);
                layer.send(pkt);
                stats.recordOriginalPacketSent();
                if (base == nextToSend) {
                    timerStartMs = System.currentTimeMillis();
                }
                nextToSend++;
            }

            // Wait for cumulative ACK up to remaining timer duration
            long remaining = (timerStartMs + timeoutMs) - System.currentTimeMillis();
            if (remaining > 0) {
                Packet response = layer.receive(remaining);
                if (response != null) {
                    if (!response.isValid()) {
                        stats.recordCorruptedPacketReceived();
                        continue;
                    }
                    if (response.getType() == Packet.Type.ACK) {
                        int ackNum = response.getAckNum();
                        if (ackNum >= base && ackNum < nextToSend) {
                            for (int s = base; s <= ackNum; s++) {
                                stats.addBytesTransferred(packets.get(s - startSeq).getPayload().length);
                            }
                            base = ackNum + 1;
                            consecutiveTimeouts = 0;
                            if (base < nextToSend) {
                                timerStartMs = System.currentTimeMillis();
                            }
                        } else if (ackNum < base) {
                            stats.recordDuplicateAck();
                        }
                    }
                    continue;
                }
            }

            // Timeout occurred: retransmit entire unacked window [base, nextToSend - 1]
            consecutiveTimeouts++;
            if (maxRetries > 0 && consecutiveTimeouts > maxRetries) {
                throw new IllegalStateException("Max retries exceeded in GBN at base=" + base);
            }
            stats.addErrorHandlingTimeMs(System.currentTimeMillis() - timerStartMs);
            for (int s = base; s < nextToSend; s++) {
                layer.send(packets.get(s - startSeq));
                stats.recordRetransmission();
            }
            timerStartMs = System.currentTimeMillis();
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
        return RdtProtocol.GO_BACK_N;
    }
}
