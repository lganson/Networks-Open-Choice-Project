package core;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32;

public class Packet {
    public static final int HEADER_SIZE = 20;
    public static final int MAX_PAYLOAD_SIZE = 1200; // Fits within 1280B Tailscale/WireGuard MTU without fragmentation
    public static final int MAX_PACKET_SIZE = HEADER_SIZE + MAX_PAYLOAD_SIZE;

    public enum Type {
        DATA((byte) 1),
        ACK((byte) 2),
        SYN((byte) 3),
        FIN((byte) 4),
        NACK((byte) 5),
        FEC((byte) 6);

        private final byte code;
        Type(byte code) { this.code = code; }
        public byte getCode() { return code; }

        public static Type fromCode(byte code) {
            for (Type t : values()) {
                if (t.code == code) return t;
            }
            throw new IllegalArgumentException("Unknown packet type: " + code);
        }
    }

    private static final int SACK_FLAG = 0x80000000;
    private static final ThreadLocal<CRC32> CRC_TL = ThreadLocal.withInitial(CRC32::new);
    private static final ThreadLocal<byte[]> HEADER_TL = ThreadLocal.withInitial(() -> new byte[9]);

    private final Type type;
    private final int seqNum;
    private final int ackNum;
    private final long checksum; // CRC32 (stored as 64-bit long)
    private final byte[] payload;

    public Packet(Type type, int seqNum, int ackNum, long checksum, byte[] payload) {
        this.type = type;
        this.seqNum = seqNum;
        this.ackNum = ackNum;
        this.checksum = checksum;
        this.payload = payload != null ? payload : new byte[0];
    }

    //region Packet defaults
    public static Packet createData(int seqNum, byte[] data, int offset, int length) {
        byte[] payload = Arrays.copyOfRange(data, offset, offset + length);
        long checksum = computeChecksum(Type.DATA, seqNum, 0, payload);
        return new Packet(Type.DATA, seqNum, 0, checksum, payload);
    }

    public static Packet createAck(int ackNum) {
        long checksum = computeChecksum(Type.ACK, 0, ackNum, new byte[0]);
        return new Packet(Type.ACK, 0, ackNum, checksum, new byte[0]);
    }

    /**
     * Creates a SACK-enabled ACK carrying a cumulative watermark (ackNum = rcvBase - 1)
     * and a 31-bit selective ACK mask in seqNum (bit i = packet ackNum + 2 + i received).
     */
    public static Packet createSackAck(int cumulativeWatermark, int mask31) {
        int taggedMask = SACK_FLAG | (mask31 & 0x7FFFFFFF);
        long checksum = computeChecksum(Type.ACK, taggedMask, cumulativeWatermark, new byte[0]);
        return new Packet(Type.ACK, taggedMask, cumulativeWatermark, checksum, new byte[0]);
    }

    public boolean isSackAck() {
        return type == Type.ACK && (seqNum & SACK_FLAG) != 0;
    }

    public int getSackMask31() {
        return seqNum & 0x7FFFFFFF;
    }

    public static Packet createSyn(int seqNum, byte[] metadata) {
        byte[] payload = metadata != null ? metadata : new byte[0];
        long checksum = computeChecksum(Type.SYN, seqNum, 0, payload);
        return new Packet(Type.SYN, seqNum, 0, checksum, payload);
    }

    public static Packet createFin(int seqNum) {
        long checksum = computeChecksum(Type.FIN, seqNum, 0, new byte[0]);
        return new Packet(Type.FIN, seqNum, 0, checksum, new byte[0]);
    }

    public static Packet createNack(int missingSeqNum) {
        return createNack(missingSeqNum, new byte[0]);
    }

    public static Packet createNack(int seqNum, byte[] missingPayload) {
        byte[] payload = missingPayload != null ? missingPayload : new byte[0];
        long checksum = computeChecksum(Type.NACK, seqNum, 0, payload);
        return new Packet(Type.NACK, seqNum, 0, checksum, payload);
    }

    public static Packet createFec(int blockStartSeq, int blockCount, byte[] parityPayload) {
        byte[] payload = parityPayload != null ? parityPayload : new byte[0];
        long checksum = computeChecksum(Type.FEC, blockStartSeq, blockCount, payload);
        return new Packet(Type.FEC, blockStartSeq, blockCount, checksum, payload);
    }

    // Serialize packet to byte array
    public byte[] toBytes() {
        ByteBuffer buffer = ByteBuffer.allocate(HEADER_SIZE + payload.length);
        buffer.put(type.getCode());
        buffer.put((byte) 0); // reserved
        buffer.putShort((short) payload.length);
        buffer.putInt(seqNum);
        buffer.putInt(ackNum);
        buffer.putLong(checksum);
        if (payload.length > 0) {
            buffer.put(payload);
        }
        return buffer.array();
    }

    // Deserialize packet from byte array
    public static Packet fromBytes(byte[] raw, int length) {
        if (length < HEADER_SIZE) {
            throw new IllegalArgumentException("Packet smaller than header size: " + length);
        }

        ByteBuffer buffer = ByteBuffer.wrap(raw, 0, length);
        Type type = Type.fromCode(buffer.get());
        buffer.get(); // skip reserved
        int payloadLen = buffer.getShort() & 0xFFFF;
        int seqNum = buffer.getInt();
        int ackNum = buffer.getInt();
        long checksum = buffer.getLong();

        byte[] payload = new byte[payloadLen];
        if (payloadLen > 0) {
            buffer.get(payload);
        }

        return new Packet(type, seqNum, ackNum, checksum, payload);
    }

    // Check if packet was corrupted in transit
    public boolean isValid() {
        long computed = computeChecksum(this.type, this.seqNum, this.ackNum, this.payload);
        return computed == this.checksum;
    }

    public static long computeChecksum(Type type, int seqNum, int ackNum, byte[] payload) {
        CRC32 crc = CRC_TL.get();
        crc.reset();

        byte[] h = HEADER_TL.get();
        h[0] = type.getCode();
        h[1] = (byte) (seqNum >>> 24);
        h[2] = (byte) (seqNum >>> 16);
        h[3] = (byte) (seqNum >>> 8);
        h[4] = (byte) seqNum;
        h[5] = (byte) (ackNum >>> 24);
        h[6] = (byte) (ackNum >>> 16);
        h[7] = (byte) (ackNum >>> 8);
        h[8] = (byte) ackNum;

        crc.update(h, 0, 9);
        if (payload != null && payload.length > 0) {
            crc.update(payload);
        }
        return crc.getValue();
    }

    // Getters
    public Type getType() { return type; }
    public int getSeqNum() { return seqNum; }
    public int getAckNum() { return ackNum; }
    public long getChecksum() { return checksum; }
    public byte[] getPayload() { return payload; }

    @Override
    public String toString() {
        return String.format("Packet{type=%s, seq=%d, ack=%d, len=%d, valid=%b}",
                type, seqNum, ackNum, payload.length, isValid());
    }
}