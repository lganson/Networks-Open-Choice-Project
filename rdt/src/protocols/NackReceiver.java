package protocols;

import core.*;
import transport.*;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * NACK-Based RDT Receiver.
 * Sends zero per-packet ACKs on in-order delivery. Emits NACKs only when
 * sequence gaps are detected or when FIN arrives with missing tail packets.
 */
public class NackReceiver implements RdtReceiver {
    private final TransmissionLayer layer;
    private final long lingerMs;
    private final TransferStats stats = new TransferStats();

    public NackReceiver(TransmissionLayer layer) {
        this(layer, RdtUtils.DEFAULT_LINGER_MS);
    }

    public NackReceiver(TransmissionLayer layer, long lingerMs) {
        this.layer = layer;
        this.lingerMs = lingerMs;
    }

    @Override
    public byte[] receiveData() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<Integer, byte[]> buffer = new HashMap<>();
        Set<Integer> nacked = new HashSet<>();
        int rcvBase = 0;
        int highestSeen = -1;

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
                    if (seq > highestSeen) {
                        for (int m = Math.max(rcvBase, highestSeen + 1); m < seq; m++) {
                            if (!buffer.containsKey(m) && !nacked.contains(m)) {
                                layer.send(Packet.createNack(m));
                                nacked.add(m);
                            }
                        }
                        highestSeen = seq;
                    }

                    nacked.remove(seq);
                    if (seq == rcvBase) {
                        RdtUtils.appendPayload(out, pkt.getPayload(), stats);
                        rcvBase++;
                        while (buffer.containsKey(rcvBase)) {
                            RdtUtils.appendPayload(out, buffer.remove(rcvBase), stats);
                            nacked.remove(rcvBase);
                            rcvBase++;
                        }
                    } else if (buffer.containsKey(seq)) {
                        stats.recordDuplicatePacketReceived();
                    } else {
                        stats.recordOutOfOrderPacketReceived();
                        buffer.put(seq, pkt.getPayload());
                    }
                } else {
                    stats.recordDuplicatePacketReceived();
                }
            } else if (pkt.getType() == Packet.Type.FIN) {
                int finSeq = pkt.getSeqNum();
                if (rcvBase == finSeq) {
                    RdtUtils.handleFinAndLinger(layer, finSeq, lingerMs, stats);
                    break;
                } else if (finSeq < rcvBase) {
                    stats.recordDuplicatePacketReceived();
                    layer.send(Packet.createAck(finSeq));
                } else {
                    // Tail or mid-stream packets are still missing; NACK every gap in [rcvBase, finSeq - 1]
                    for (int m = rcvBase; m < finSeq; m++) {
                        if (!buffer.containsKey(m)) {
                            layer.send(Packet.createNack(m));
                        }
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
        return RdtProtocol.NACK_BASED;
    }
}
