package core;

import transport.*;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared protocol utilities for packet chunking, validation, and FIN teardown.
 */
public final class RdtUtils {
    public static final int DEFAULT_MAX_FIN_RETRIES = 15;
    public static final int DEFAULT_MAX_CONTROL_RETRIES = 100;
    public static final long DEFAULT_LINGER_MS = 120;
    private static final ThreadLocal<Integer> THREAD_PAYLOAD_SIZE = new ThreadLocal<>();

    private RdtUtils() {}

    public static void setThreadPayloadSize(Integer size) {
        if (size == null) {
            THREAD_PAYLOAD_SIZE.remove();
        } else {
            THREAD_PAYLOAD_SIZE.set(size);
        }
    }

    public static int getEffectiveMaxPayloadSize() {
        Integer override = THREAD_PAYLOAD_SIZE.get();
        return override != null ? override : Packet.MAX_PAYLOAD_SIZE;
    }

    /**
     * Splits raw data into DATA packets starting at startSeqNum.
     */
    public static List<Packet> chunkData(byte[] data, int startSeqNum) {
        return chunkData(data, startSeqNum, getEffectiveMaxPayloadSize());
    }

    /**
     * Splits raw data into DATA packets starting at startSeqNum with a custom max payload size.
     */
    public static List<Packet> chunkData(byte[] data, int startSeqNum, int maxPayloadSize) {
        List<Packet> packets = new ArrayList<>();
        if (data == null || data.length == 0) {
            return packets;
        }

        int seq = startSeqNum;
        int offset = 0;
        while (offset < data.length) {
            int len = Math.min(maxPayloadSize, data.length - offset);
            packets.add(Packet.createData(seq++, data, offset, len));
            offset += len;
        }
        return packets;
    }

    /**
     * Reliably sends a single control/data packet using stop-and-wait with retries.
     * Used by all protocols for the FIN teardown handshake after data is ACKed.
     */
    public static void sendReliablyStopAndWait(
            TransmissionLayer layer,
            Packet packet,
            long timeoutMs,
            int maxRetries,
            TransferStats stats
    ) throws Exception {
        int attempts = 0;
        while (true) {
            if (attempts == 0) {
                stats.recordOriginalPacketSent();
            } else {
                stats.recordRetransmission();
            }

            long sendTime = System.currentTimeMillis();
            layer.send(packet);
            long deadline = sendTime + timeoutMs;

            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    stats.addErrorHandlingTimeMs(System.currentTimeMillis() - sendTime);
                    break;
                }

                Packet response = layer.receive(remaining);
                if (response == null) {
                    stats.addErrorHandlingTimeMs(System.currentTimeMillis() - sendTime);
                    break;
                }

                if (!response.isValid()) {
                    stats.recordCorruptedPacketReceived();
                    continue;
                }

                if (response.getType() == Packet.Type.ACK) {
                    if (response.getAckNum() == packet.getSeqNum()) {
                        return;
                    } else if (response.getAckNum() < packet.getSeqNum()) {
                        stats.recordDuplicateAck();
                    }
                }
            }

            attempts++;
            if (maxRetries > 0 && attempts >= maxRetries) {
                if (packet.getType() == Packet.Type.FIN) {
                    // Receiver may have already completed after sending FIN-ACK that was lost
                    return;
                }
                throw new IllegalStateException("Max retries exceeded for packet seq=" + packet.getSeqNum());
            }
        }
    }

    /**
     * Sends FIN-ACK and lingers briefly to re-ACK any duplicate FIN packets
     * in case the initial FIN-ACK was dropped.
     */
    public static void handleFinAndLinger(
            TransmissionLayer layer,
            int finSeqNum,
            long lingerMs,
            TransferStats stats
    ) throws Exception {
        Packet finAck = Packet.createAck(finSeqNum);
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
            if (extra.getType() == Packet.Type.FIN && extra.getSeqNum() <= finSeqNum) {
                stats.recordDuplicatePacketReceived();
                layer.send(Packet.createAck(extra.getSeqNum()));
            }
        }
    }

    public static void appendPayload(ByteArrayOutputStream out, byte[] payload, TransferStats stats) {
        if (payload != null && payload.length > 0) {
            out.writeBytes(payload);
            stats.addBytesTransferred(payload.length);
        }
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format("%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        return String.format("%.2f MB", mb);
    }

    public static String formatProgressSummary(long done, long total, long startTimeMs, RdtProtocol protocol) {
        if (total <= 0) {
            return "Waiting for transfer...";
        }
        int pct = (int) Math.min(100, Math.round((done * 100.0) / total));
        long elapsedMs = Math.max(1, System.currentTimeMillis() - startTimeMs);
        double bytesPerSec = done / (elapsedMs / 1000.0);
        double kbps = bytesPerSec / 1024.0;

        String etaStr;
        if (done >= total) {
            etaStr = "";
        } else if (bytesPerSec <= 1.0) {
            etaStr = " | ETA --";
        } else {
            long etaSec = Math.round((total - done) / bytesPerSec);
            etaStr = " | ETA " + formatEtaSeconds(etaSec);
        }
        String protoStr = protocol != null ? " | " + protocol.getDisplayName() : "";
        return String.format("%d%% (%s / %s) | %.1f KB/s%s%s",
                pct, formatBytes(done), formatBytes(total), kbps, etaStr, protoStr);
    }

    public static String formatEtaSeconds(long totalSeconds) {
        if (totalSeconds < 60) {
            return totalSeconds + "s";
        }
        long minutes = totalSeconds / 60;
        long seconds = totalSeconds % 60;
        if (minutes < 60) {
            return String.format("%dm %02ds", minutes, seconds);
        }
        long hours = minutes / 60;
        long remMinutes = minutes % 60;
        return String.format("%dh %02dm", hours, remMinutes);
    }
}
