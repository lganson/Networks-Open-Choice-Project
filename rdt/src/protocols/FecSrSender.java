package protocols;

import core.*;
import transport.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hybrid ARQ (XOR FEC + Selective Repeat) Sender.
 * Sends blocks of data packets followed by an XOR parity (FEC) packet.
 * Single-packet losses within a block are recovered immediately at the receiver
 * without waiting for a timeout; multi-packet losses fall back to Selective Repeat.
 */
public class FecSrSender implements RdtSender {
    public static final int MAX_FEC_DATA_PAYLOAD = Packet.MAX_PAYLOAD_SIZE - 2; // Reserve 2 bytes for XOR length

    private final TransmissionLayer layer;
    private final int windowSize;
    private final int blockSize;
    private final long timeoutMs;
    private final int maxRetries;
    private final TransferStats stats = new TransferStats();
    private int nextSeqStart = 0;

    public FecSrSender(TransmissionLayer layer) {
        this(layer, 8, 4, 100, 100);
    }

    public FecSrSender(TransmissionLayer layer, int windowSize, int blockSize, long timeoutMs) {
        this(layer, windowSize, blockSize, timeoutMs, 100);
    }

    public FecSrSender(TransmissionLayer layer, int windowSize, int blockSize, long timeoutMs, int maxRetries) {
        if (windowSize < 1) {
            throw new IllegalArgumentException("Window size must be >= 1");
        }
        if (blockSize < 2) {
            throw new IllegalArgumentException("FEC block size must be >= 2");
        }
        this.layer = layer;
        this.windowSize = windowSize;
        this.blockSize = blockSize;
        this.timeoutMs = timeoutMs;
        this.maxRetries = maxRetries;
    }

    @Override
    public void sendData(byte[] data) throws Exception {
        if (stats.getStartTimeMs() == 0) {
            stats.start();
        }
        List<Packet> packets = RdtUtils.chunkData(data, nextSeqStart, MAX_FEC_DATA_PAYLOAD);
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
        List<Packet> currentFecBlock = new ArrayList<>(blockSize);
        int currentBlockStart = startSeq;

        while (base < endSeq) {
            // Fill window and emit an XOR FEC packet at each block boundary
            while (nextToSend < base + windowSize && nextToSend < endSeq) {
                Packet pkt = packets.get(nextToSend - startSeq);
                layer.send(pkt);
                stats.recordOriginalPacketSent();
                sendTimes.put(nextToSend, System.currentTimeMillis());
                retryCounts.put(nextToSend, 0);

                if (currentFecBlock.isEmpty()) {
                    currentBlockStart = nextToSend;
                }
                currentFecBlock.add(pkt);
                nextToSend++;

                if (currentFecBlock.size() == blockSize || (nextToSend == endSeq && currentFecBlock.size() >= 2)) {
                    Packet fec = buildFecPacket(currentBlockStart, currentFecBlock);
                    layer.send(fec);
                    stats.recordOriginalPacketSent();
                    currentFecBlock.clear();
                }
            }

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

            // Selective Repeat fallback for unrecovered losses
            now = System.currentTimeMillis();
            for (Map.Entry<Integer, Long> entry : sendTimes.entrySet()) {
                int seq = entry.getKey();
                long sentAt = entry.getValue();
                if (now - sentAt >= timeoutMs) {
                    int retries = retryCounts.getOrDefault(seq, 0) + 1;
                    if (maxRetries > 0 && retries > maxRetries) {
                        throw new IllegalStateException("Max retries exceeded in Hybrid FEC+SR at seq=" + seq);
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

    private Packet buildFecPacket(int blockStartSeq, List<Packet> blockPackets) {
        int maxLen = 0;
        short xorLen = 0;
        for (Packet p : blockPackets) {
            int len = p.getPayload().length;
            if (len > maxLen) {
                maxLen = len;
            }
            xorLen ^= (short) len;
        }

        ByteBuffer parity = ByteBuffer.allocate(2 + maxLen);
        parity.putShort(xorLen);
        byte[] xorBytes = new byte[maxLen];
        for (Packet p : blockPackets) {
            byte[] data = p.getPayload();
            for (int i = 0; i < data.length; i++) {
                xorBytes[i] ^= data[i];
            }
        }
        parity.put(xorBytes);
        return Packet.createFec(blockStartSeq, blockPackets.size(), parity.array());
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
        return RdtProtocol.HYBRID_FEC_SR;
    }
}
