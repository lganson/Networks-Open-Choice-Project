package protocols;

import core.*;
import transport.*;

import java.io.ByteArrayOutputStream;

/**
 * Go-Back-N (GBN) Receiver.
 * Accepts strictly in-order packets, discards out-of-order packets,
 * and sends cumulative ACKs for the highest contiguous sequence number received.
 */
public class GbnReceiver implements RdtReceiver {
    private final TransmissionLayer layer;
    private final long lingerMs;
    private final TransferStats stats = new TransferStats();

    public GbnReceiver(TransmissionLayer layer) {
        this(layer, RdtUtils.DEFAULT_LINGER_MS);
    }

    public GbnReceiver(TransmissionLayer layer, long lingerMs) {
        this.layer = layer;
        this.lingerMs = lingerMs;
    }

    @Override
    public byte[] receiveData() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int expectedSeqNum = 0;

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
                if (seq == expectedSeqNum) {
                    RdtUtils.appendPayload(out, pkt.getPayload(), stats);
                    layer.send(Packet.createAck(expectedSeqNum));
                    expectedSeqNum++;
                } else {
                    if (seq < expectedSeqNum) {
                        stats.recordDuplicatePacketReceived();
                    } else {
                        stats.recordOutOfOrderPacketReceived();
                    }
                    // Re-send cumulative ACK for last in-order packet
                    if (expectedSeqNum > 0) {
                        layer.send(Packet.createAck(expectedSeqNum - 1));
                    }
                }
            } else if (pkt.getType() == Packet.Type.FIN) {
                if (pkt.getSeqNum() == expectedSeqNum) {
                    RdtUtils.handleFinAndLinger(layer, expectedSeqNum, lingerMs, stats);
                    break;
                } else if (pkt.getSeqNum() < expectedSeqNum) {
                    stats.recordDuplicatePacketReceived();
                    layer.send(Packet.createAck(pkt.getSeqNum()));
                } else {
                    stats.recordOutOfOrderPacketReceived();
                    if (expectedSeqNum > 0) {
                        layer.send(Packet.createAck(expectedSeqNum - 1));
                    }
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
        return RdtProtocol.GO_BACK_N;
    }
}
