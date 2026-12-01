import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Selective Repeat (SR) Receiver.
 * Buffers out-of-order packets within its receiver window, sends individual ACKs,
 * and delivers contiguous chunks in order as the window advances.
 */
public class SrReceiver implements RdtReceiver {
    private final TransmissionLayer layer;
    private final int windowSize;
    private final long lingerMs;
    private final TransferStats stats = new TransferStats();

    public SrReceiver(TransmissionLayer layer) {
        this(layer, 8, RdtUtils.DEFAULT_LINGER_MS);
    }

    public SrReceiver(TransmissionLayer layer, int windowSize) {
        this(layer, windowSize, RdtUtils.DEFAULT_LINGER_MS);
    }

    public SrReceiver(TransmissionLayer layer, int windowSize, long lingerMs) {
        if (windowSize < 1) {
            throw new IllegalArgumentException("Window size must be >= 1");
        }
        this.layer = layer;
        this.windowSize = windowSize;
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
                if (seq >= rcvBase && seq < rcvBase + windowSize) {
                    layer.send(Packet.createAck(seq));
                    if (seq == rcvBase) {
                        RdtUtils.appendPayload(out, pkt.getPayload(), stats);
                        rcvBase++;
                        while (buffer.containsKey(rcvBase)) {
                            RdtUtils.appendPayload(out, buffer.remove(rcvBase), stats);
                            rcvBase++;
                        }
                    } else {
                        if (buffer.containsKey(seq)) {
                            stats.recordDuplicatePacketReceived();
                        } else {
                            stats.recordOutOfOrderPacketReceived();
                            buffer.put(seq, pkt.getPayload());
                        }
                    }
                } else if (seq < rcvBase) {
                    stats.recordDuplicatePacketReceived();
                    layer.send(Packet.createAck(seq));
                } else {
                    stats.recordOutOfOrderPacketReceived();
                }
            } else if (pkt.getType() == Packet.Type.FIN) {
                if (pkt.getSeqNum() == rcvBase) {
                    RdtUtils.handleFinAndLinger(layer, rcvBase, lingerMs, stats);
                    break;
                } else if (pkt.getSeqNum() < rcvBase) {
                    stats.recordDuplicatePacketReceived();
                    layer.send(Packet.createAck(pkt.getSeqNum()));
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
        return RdtProtocol.SELECTIVE_REPEAT;
    }
}
