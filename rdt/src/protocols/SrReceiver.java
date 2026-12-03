package protocols;

import core.*;
import transport.*;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Selective Repeat (SR) Receiver with burst-aware delayed SACKs.
 * Buffers out-of-order packets within its receiver window, batches up to 4
 * contiguous in-order ACKs when packets are queued (flushing immediately when
 * the queue drains), and encodes a 31-bit SACK bitmap in ACK headers.
 */
public class SrReceiver implements RdtReceiver {
    private static final int ACK_BATCH_SIZE = 4;

    private final TransmissionLayer layer;
    private final int windowSize;
    private final long lingerMs;
    private final boolean enableSackBatching;
    private final TransferStats stats = new TransferStats();

    public SrReceiver(TransmissionLayer layer) {
        this(layer, 8, RdtUtils.DEFAULT_LINGER_MS, true);
    }

    public SrReceiver(TransmissionLayer layer, int windowSize) {
        this(layer, windowSize, RdtUtils.DEFAULT_LINGER_MS, true);
    }

    public SrReceiver(TransmissionLayer layer, int windowSize, long lingerMs) {
        this(layer, windowSize, lingerMs, true);
    }

    public SrReceiver(TransmissionLayer layer, int windowSize, long lingerMs, boolean enableSackBatching) {
        if (windowSize < 1) {
            throw new IllegalArgumentException("Window size must be >= 1");
        }
        this.layer = layer;
        this.windowSize = windowSize;
        this.lingerMs = lingerMs;
        this.enableSackBatching = enableSackBatching;
    }

    @Override
    public byte[] receiveData() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<Integer, byte[]> buffer = new HashMap<>();
        int rcvBase = 0;
        int inOrderBurst = 0;
        Packet pendingPkt = null;

        while (true) {
            Packet pkt;
            if (pendingPkt != null) {
                pkt = pendingPkt;
                pendingPkt = null;
            } else {
                pkt = layer.receive(0);
            }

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
                    if (seq == rcvBase) {
                        RdtUtils.appendPayload(out, pkt.getPayload(), stats);
                        rcvBase++;
                        while (buffer.containsKey(rcvBase)) {
                            RdtUtils.appendPayload(out, buffer.remove(rcvBase), stats);
                            rcvBase++;
                        }
                        inOrderBurst++;
                        int batchSize = !enableSackBatching ? 1 : (windowSize >= 256 ? 16 : (windowSize >= 128 ? 8 : ACK_BATCH_SIZE));

                        if (!enableSackBatching || windowSize < 16 || inOrderBurst >= batchSize) {
                            sendSack(rcvBase, buffer);
                            inOrderBurst = 0;
                        } else {
                            // Flush immediately if no more packets are queued right now
                            pendingPkt = layer.pollNow();
                            if (pendingPkt == null) {
                                sendSack(rcvBase, buffer);
                                inOrderBurst = 0;
                            }
                        }
                    } else {
                        if (buffer.containsKey(seq)) {
                            stats.recordDuplicatePacketReceived();
                        } else {
                            stats.recordOutOfOrderPacketReceived();
                            buffer.put(seq, pkt.getPayload());
                        }
                        sendSack(rcvBase, buffer);
                        inOrderBurst = 0;
                        // If packet is beyond the 31-bit SACK bitmap, also send individual ACK
                        if (seq - rcvBase > 31) {
                            layer.send(Packet.createAck(seq));
                        }
                    }
                } else if (seq < rcvBase) {
                    stats.recordDuplicatePacketReceived();
                    sendSack(rcvBase, buffer);
                    inOrderBurst = 0;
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
                    sendSack(rcvBase, buffer);
                }
            }
        }

        stats.finish();
        return out.toByteArray();
    }

    private void sendSack(int rcvBase, Map<Integer, byte[]> buffer) throws Exception {
        if (!enableSackBatching) {
            layer.send(Packet.createAck(rcvBase - 1));
            return;
        }
        int mask31 = 0;
        for (int i = 0; i < 31; i++) {
            if (buffer.containsKey(rcvBase + 1 + i)) {
                mask31 |= (1 << i);
            }
        }
        layer.send(Packet.createSackAck(rcvBase - 1, mask31));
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
