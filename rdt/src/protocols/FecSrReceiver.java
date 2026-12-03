package protocols;

import core.*;
import transport.*;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Hybrid ARQ (XOR FEC + Selective Repeat) Receiver.
 * Buffers out-of-order packets like Selective Repeat and uses incoming FEC
 * parity packets to reconstruct single-packet losses without waiting for retransmissions.
 */
public class FecSrReceiver implements RdtReceiver {
    private final TransmissionLayer layer;
    private final int windowSize;
    private final long lingerMs;
    private final TransferStats stats = new TransferStats();

    public FecSrReceiver(TransmissionLayer layer) {
        this(layer, 8, RdtUtils.DEFAULT_LINGER_MS);
    }

    public FecSrReceiver(TransmissionLayer layer, int windowSize) {
        this(layer, windowSize, RdtUtils.DEFAULT_LINGER_MS);
    }

    public FecSrReceiver(TransmissionLayer layer, int windowSize, long lingerMs) {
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
        Map<Integer, byte[]> fecDataCache = new HashMap<>();
        Map<Integer, Packet> pendingFec = new HashMap<>();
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
                    fecDataCache.putIfAbsent(seq, pkt.getPayload());

                    if (seq == rcvBase) {
                        RdtUtils.appendPayload(out, pkt.getPayload(), stats);
                        rcvBase++;
                        rcvBase = flushContiguous(out, buffer, rcvBase);
                    } else if (buffer.containsKey(seq)) {
                        stats.recordDuplicatePacketReceived();
                    } else {
                        stats.recordOutOfOrderPacketReceived();
                        buffer.put(seq, pkt.getPayload());
                    }

                    rcvBase = tryFecRecoveries(out, buffer, fecDataCache, pendingFec, rcvBase);
                    final int pruneFloor = rcvBase - windowSize * 2;
                    fecDataCache.keySet().removeIf(k -> k < pruneFloor);
                } else if (seq < rcvBase) {
                    stats.recordDuplicatePacketReceived();
                    layer.send(Packet.createAck(seq));
                } else {
                    stats.recordOutOfOrderPacketReceived();
                }
            } else if (pkt.getType() == Packet.Type.FEC) {
                int blockStart = pkt.getSeqNum();
                int blockCount = pkt.getAckNum();
                if (blockStart + blockCount > rcvBase) {
                    pendingFec.put(blockStart, pkt);
                    rcvBase = tryFecRecoveries(out, buffer, fecDataCache, pendingFec, rcvBase);
                    final int pruneFloor = rcvBase - windowSize * 2;
                    fecDataCache.keySet().removeIf(k -> k < pruneFloor);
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

    private int flushContiguous(ByteArrayOutputStream out, Map<Integer, byte[]> buffer, int rcvBase) {
        while (buffer.containsKey(rcvBase)) {
            RdtUtils.appendPayload(out, buffer.remove(rcvBase), stats);
            rcvBase++;
        }
        return rcvBase;
    }

    private int tryFecRecoveries(
            ByteArrayOutputStream out,
            Map<Integer, byte[]> buffer,
            Map<Integer, byte[]> fecDataCache,
            Map<Integer, Packet> pendingFec,
            int rcvBase
    ) throws Exception {
        boolean recoveredAny;
        do {
            recoveredAny = false;
            Iterator<Map.Entry<Integer, Packet>> it = pendingFec.entrySet().iterator();
            while (it.hasNext()) {
                Packet fec = it.next().getValue();
                int blockStart = fec.getSeqNum();
                int blockCount = fec.getAckNum();
                int blockEnd = blockStart + blockCount;

                // Prune blocks completely below rcvBase
                if (blockEnd <= rcvBase) {
                    for (int s = blockStart; s < blockEnd; s++) {
                        fecDataCache.remove(s);
                    }
                    it.remove();
                    continue;
                }

                int missingSeq = -1;
                int missingCount = 0;
                for (int s = blockStart; s < blockEnd; s++) {
                    if (!fecDataCache.containsKey(s)) {
                        missingSeq = s;
                        missingCount++;
                    }
                }

                if (missingCount == 0) {
                    // All packets in block arrived normally
                    if (blockEnd <= rcvBase) {
                        for (int s = blockStart; s < blockEnd; s++) {
                            fecDataCache.remove(s);
                        }
                    }
                    it.remove();
                } else if (missingCount == 1 && missingSeq >= rcvBase && missingSeq < rcvBase + windowSize) {
                    byte[] recovered = recoverMissingPacket(fec, blockStart, blockCount, missingSeq, fecDataCache);
                    if (recovered != null) {
                        fecDataCache.put(missingSeq, recovered);
                        layer.send(Packet.createAck(missingSeq));

                        if (missingSeq == rcvBase) {
                            RdtUtils.appendPayload(out, recovered, stats);
                            rcvBase++;
                            rcvBase = flushContiguous(out, buffer, rcvBase);
                        } else {
                            buffer.put(missingSeq, recovered);
                        }
                        it.remove();
                        recoveredAny = true;
                    }
                }
            }
        } while (recoveredAny);

        return rcvBase;
    }

    private byte[] recoverMissingPacket(
            Packet fec,
            int blockStart,
            int blockCount,
            int missingSeq,
            Map<Integer, byte[]> fecDataCache
    ) {
        byte[] parityPayload = fec.getPayload();
        if (parityPayload.length < 2) {
            return null;
        }

        ByteBuffer bb = ByteBuffer.wrap(parityPayload);
        int xorLen = bb.getShort() & 0xFFFF;
        int maxPayloadBytes = parityPayload.length - 2;

        for (int s = blockStart; s < blockStart + blockCount; s++) {
            if (s == missingSeq) {
                continue;
            }
            byte[] other = fecDataCache.get(s);
            if (other == null) {
                return null;
            }
            xorLen ^= other.length;
        }

        if (xorLen < 0 || xorLen > maxPayloadBytes) {
            return null;
        }

        byte[] recovered = new byte[xorLen];
        System.arraycopy(parityPayload, 2, recovered, 0, xorLen);

        for (int s = blockStart; s < blockStart + blockCount; s++) {
            if (s == missingSeq) {
                continue;
            }
            byte[] other = fecDataCache.get(s);
            int limit = Math.min(xorLen, other.length);
            for (int i = 0; i < limit; i++) {
                recovered[i] ^= other[i];
            }
        }
        return recovered;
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
