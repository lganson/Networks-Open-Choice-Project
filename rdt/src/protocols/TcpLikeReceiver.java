package protocols;

import core.*;
import transport.*;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * TCP-Like Receiver over TransmissionLayer.
 * Handles SYN handshake, buffers out-of-order packets within its receive window,
 * and sends cumulative ACKs indicating the next expected sequence number (rcvBase)
 * so out-of-order arrivals produce duplicate ACKs for Fast Retransmit.
 */
public class TcpLikeReceiver implements RdtReceiver {
    private static final int DEFAULT_RCV_WINDOW = 64;

    private final TransmissionLayer layer;
    private final int rcvWindow;
    private final long lingerMs;
    private final TransferStats stats = new TransferStats();

    public TcpLikeReceiver(TransmissionLayer layer) {
        this(layer, DEFAULT_RCV_WINDOW, RdtUtils.DEFAULT_LINGER_MS);
    }

    public TcpLikeReceiver(TransmissionLayer layer, int rcvWindow, long lingerMs) {
        this.layer = layer;
        this.rcvWindow = Math.max(2, rcvWindow);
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

            if (pkt.getType() == Packet.Type.SYN) {
                // Acknowledge SYN with next expected data sequence number (0 if transfer hasn't started)
                layer.send(Packet.createAck(rcvBase));
            } else if (pkt.getType() == Packet.Type.DATA) {
                int seq = pkt.getSeqNum();
                if (seq >= rcvBase && seq < rcvBase + rcvWindow) {
                    if (seq == rcvBase) {
                        RdtUtils.appendPayload(out, pkt.getPayload(), stats);
                        rcvBase++;
                        while (buffer.containsKey(rcvBase)) {
                            RdtUtils.appendPayload(out, buffer.remove(rcvBase), stats);
                            rcvBase++;
                        }
                    } else if (buffer.containsKey(seq)) {
                        stats.recordDuplicatePacketReceived();
                    } else {
                        stats.recordOutOfOrderPacketReceived();
                        buffer.put(seq, pkt.getPayload());
                    }
                    // Cumulative ACK for next expected sequence number (triggers dup ACKs on gaps)
                    layer.send(Packet.createAck(rcvBase));
                } else if (seq < rcvBase) {
                    stats.recordDuplicatePacketReceived();
                    layer.send(Packet.createAck(rcvBase));
                } else {
                    stats.recordOutOfOrderPacketReceived();
                    layer.send(Packet.createAck(rcvBase));
                }
            } else if (pkt.getType() == Packet.Type.FIN) {
                int finSeq = pkt.getSeqNum();
                if (finSeq == rcvBase) {
                    lingerForFin(finSeq);
                    break;
                } else if (finSeq < rcvBase) {
                    stats.recordDuplicatePacketReceived();
                    layer.send(Packet.createAck(finSeq + 1));
                } else {
                    stats.recordOutOfOrderPacketReceived();
                    layer.send(Packet.createAck(rcvBase));
                }
            }
        }

        stats.finish();
        return out.toByteArray();
    }

    private void lingerForFin(int finSeq) throws Exception {
        Packet finAck = Packet.createAck(finSeq + 1);
        layer.send(finAck);

        long deadline = System.currentTimeMillis() + lingerMs;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            Packet extra = layer.receive(remaining);
            if (extra == null) {
                break;
            }
            if (!extra.isValid()) {
                stats.recordCorruptedPacketReceived();
                continue;
            }
            if (extra.getType() == Packet.Type.FIN && extra.getSeqNum() <= finSeq) {
                stats.recordDuplicatePacketReceived();
                layer.send(Packet.createAck(extra.getSeqNum() + 1));
            }
        }
    }

    @Override
    public TransferStats getStats() {
        return stats;
    }

    @Override
    public RdtProtocol getProtocol() {
        return RdtProtocol.TCP_LIKE;
    }
}
