package protocols;

import core.*;
import transport.*;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reliable Blast UDP (RBUDP) Receiver.
 * Buffers blasted DATA packets silently without per-packet ACKs, and responds
 * to SYN round markers with either a packed list of missing sequence numbers (NACK)
 * or a cumulative ACK when the batch is complete.
 */
public class RbudpReceiver implements RdtReceiver {
    private static final int MAX_MISSING_PER_NACK = Packet.MAX_PAYLOAD_SIZE / 4; // 350 ints = 1400 bytes

    private final TransmissionLayer layer;
    private final long lingerMs;
    private final TransferStats stats = new TransferStats();

    public RbudpReceiver(TransmissionLayer layer) {
        this(layer, RdtUtils.DEFAULT_LINGER_MS);
    }

    public RbudpReceiver(TransmissionLayer layer, long lingerMs) {
        this.layer = layer;
        this.lingerMs = lingerMs;
    }

    @Override
    public byte[] receiveData() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<Integer, byte[]> buffer = new HashMap<>();
        int rcvBase = 0;

        while (true) {
            Packet pkt = layer.receive(0);
            if (pkt == null) {
                break;
            }

            if (stats.getStartTimeMs() == 0) {
                stats.start();
            }

            if (!pkt.isValid()) {
                stats.recordCorruptedPacketReceived();
                continue;
            }

            stats.recordPacketReceived();

            if (pkt.getType() == Packet.Type.DATA) {
                int seq = pkt.getSeqNum();
                if (seq >= rcvBase) {
                    if (buffer.containsKey(seq)) {
                        stats.recordDuplicatePacketReceived();
                    } else {
                        buffer.put(seq, pkt.getPayload());
                    }
                } else {
                    stats.recordDuplicatePacketReceived();
                }
            } else if (pkt.getType() == Packet.Type.SYN) {
                int expectedEndSeq = pkt.getSeqNum();
                if (expectedEndSeq <= rcvBase) {
                    layer.send(Packet.createAck(expectedEndSeq));
                    continue;
                }

                List<Integer> missing = new ArrayList<>();
                for (int s = rcvBase; s < expectedEndSeq; s++) {
                    if (!buffer.containsKey(s)) {
                        missing.add(s);
                        if (missing.size() >= MAX_MISSING_PER_NACK) {
                            break;
                        }
                    }
                }

                if (missing.isEmpty()) {
                    for (int s = rcvBase; s < expectedEndSeq; s++) {
                        RdtUtils.appendPayload(out, buffer.remove(s), stats);
                    }
                    rcvBase = expectedEndSeq;
                    layer.send(Packet.createAck(expectedEndSeq));
                } else {
                    ByteBuffer bb = ByteBuffer.allocate(missing.size() * 4);
                    for (int m : missing) {
                        bb.putInt(m);
                    }
                    layer.send(Packet.createNack(expectedEndSeq, bb.array()));
                }
            } else if (pkt.getType() == Packet.Type.FIN) {
                int finSeq = pkt.getSeqNum();
                if (finSeq == rcvBase) {
                    RdtUtils.handleFinAndLinger(layer, finSeq, lingerMs, stats);
                    break;
                } else if (finSeq < rcvBase) {
                    stats.recordDuplicatePacketReceived();
                    layer.send(Packet.createAck(finSeq));
                } else {
                    stats.recordOutOfOrderPacketReceived();
                }
            }
        }

        stats.finish();
        return out.toByteArray();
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
