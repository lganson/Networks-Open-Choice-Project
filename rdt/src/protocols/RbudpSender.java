package protocols;

import core.*;
import transport.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Reliable Blast UDP (RBUDP) Sender.
 * Blasts packets in paced rounds without per-packet ACKs, then queries the
 * receiver via SYN for a compact list of missing sequence numbers to retransmit.
 */
public class RbudpSender implements RdtSender {
    private final TransmissionLayer layer;
    private final long timeoutMs;
    private final long paceDelayMs;
    private final int maxRounds;
    private final boolean enableSubBatching;
    private final TransferStats stats = new TransferStats();
    private int nextSeqStart = 0;

    public RbudpSender(TransmissionLayer layer) {
        this(layer, 100, 0, 100, true);
    }

    public RbudpSender(TransmissionLayer layer, long timeoutMs) {
        this(layer, timeoutMs, 0, 100, true);
    }

    public RbudpSender(TransmissionLayer layer, long timeoutMs, long paceDelayMs, int maxRounds) {
        this(layer, timeoutMs, paceDelayMs, maxRounds, true);
    }

    public RbudpSender(TransmissionLayer layer, long timeoutMs, long paceDelayMs, int maxRounds, boolean enableSubBatching) {
        this.layer = layer;
        this.timeoutMs = timeoutMs;
        this.paceDelayMs = Math.max(0, paceDelayMs);
        this.maxRounds = maxRounds;
        this.enableSubBatching = enableSubBatching;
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
        int endSeq = startSeq + packets.size();
        nextSeqStart = endSeq;

        // Blast in bounded sub-batches (<= 512 packets) when enabled, or full segment otherwise
        final int subBatchSize = enableSubBatching ? 512 : packets.size();
        for (int batchOffset = 0; batchOffset < packets.size(); batchOffset += subBatchSize) {
            int batchEndOffset = Math.min(packets.size(), batchOffset + subBatchSize);
            int batchStartSeq = startSeq + batchOffset;
            int batchEndSeq = startSeq + batchEndOffset;

            for (int i = batchOffset; i < batchEndOffset; i++) {
                layer.send(packets.get(i));
                stats.recordOriginalPacketSent();
                if (paceDelayMs > 0) {
                    Thread.sleep(paceDelayMs);
                }
            }

            int rounds = 0;
            while (true) {
                rounds++;
                if (maxRounds > 0 && rounds > maxRounds) {
                    throw new IllegalStateException("Max rounds exceeded in RBUDP at endSeq=" + batchEndSeq);
                }

                long syncSentAt = System.currentTimeMillis();
                layer.send(Packet.createSyn(batchEndSeq, new byte[0]));
                Packet feedback = waitForSyncFeedback(batchEndSeq, syncSentAt + timeoutMs);

                if (feedback == null) {
                    stats.addErrorHandlingTimeMs(System.currentTimeMillis() - syncSentAt);
                    continue;
                }

                if (feedback.getType() == Packet.Type.ACK && feedback.getAckNum() == batchEndSeq) {
                    for (int i = batchOffset; i < batchEndOffset; i++) {
                        stats.addBytesTransferred(packets.get(i).getPayload().length);
                    }
                    break;
                }

                if (feedback.getType() == Packet.Type.NACK && feedback.getSeqNum() == batchEndSeq) {
                    List<Integer> missingSeqs = unpackMissingSeqs(feedback.getPayload());
                    stats.addErrorHandlingTimeMs(System.currentTimeMillis() - syncSentAt);
                    for (int seq : missingSeqs) {
                        if (seq >= batchStartSeq && seq < batchEndSeq) {
                            layer.send(packets.get(seq - startSeq));
                            stats.recordRetransmission();
                            if (paceDelayMs > 0) {
                                Thread.sleep(paceDelayMs);
                            }
                        }
                    }
                }
            }
        }
    }

    private Packet waitForSyncFeedback(int expectedEndSeq, long deadline) throws Exception {
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return null;
            }
            Packet pkt = layer.receive(remaining);
            if (pkt == null) {
                return null;
            }
            if (!pkt.isValid()) {
                stats.recordCorruptedPacketReceived();
                continue;
            }
            if (pkt.getType() == Packet.Type.ACK && pkt.getAckNum() == expectedEndSeq) {
                return pkt;
            }
            if (pkt.getType() == Packet.Type.NACK && pkt.getSeqNum() == expectedEndSeq) {
                return pkt;
            }
        }
    }

    private List<Integer> unpackMissingSeqs(byte[] payload) {
        List<Integer> list = new ArrayList<>();
        ByteBuffer bb = ByteBuffer.wrap(payload);
        while (bb.remaining() >= 4) {
            list.add(bb.getInt());
        }
        return list;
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
        return RdtProtocol.RBUDP;
    }
}
