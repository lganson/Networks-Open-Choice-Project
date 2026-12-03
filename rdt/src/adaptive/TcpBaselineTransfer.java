package adaptive;

import core.*;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.function.Consumer;

/**
 * Plain OS-kernel TCP (java.net.Socket) file transfer helper used as a baseline
 * for side-by-side diagnostic comparisons against the custom UDP RDT protocols.
 */
public final class TcpBaselineTransfer {

    public record Result(
            String fileName,
            long totalBytes,
            long durationMs,
            double throughputKBps,
            String sha256Hex,
            boolean integrityPassed,
            Path savedFile
    ) {}

    private static final int BUFFER_SIZE = 64 * 1024;

    private TcpBaselineTransfer() {}

    public static Result sendFile(
            String host,
            int port,
            Path filePath,
            TransferProgressListener progressListener,
            Consumer<String> logger
    ) throws Exception {
        long fileSize = Files.size(filePath);
        String fileName = filePath.getFileName().toString();
        String expectedSha256 = sha256FileHex(filePath);

        if (logger != null) {
            logger.accept(String.format("[TCP Baseline] Connecting to %s:%d to send '%s' (%s)...",
                    host, port, fileName, RdtUtils.formatBytes(fileSize)));
        }

        long startMs = System.currentTimeMillis();
        long lastProgressMs = 0;
        long bytesSent = 0;

        try (Socket socket = new Socket(host, port)) {
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(256 * 1024);

            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE));
            DataInputStream in = new DataInputStream(socket.getInputStream());

            out.writeUTF(fileName);
            out.writeLong(fileSize);
            out.writeUTF(expectedSha256);

            if (progressListener != null) {
                progressListener.onProgress(0, fileSize, null);
            }

            byte[] buf = new byte[BUFFER_SIZE];
            try (InputStream fileIn = new BufferedInputStream(Files.newInputStream(filePath), BUFFER_SIZE)) {
                int n;
                while ((n = fileIn.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    bytesSent += n;
                    long now = System.currentTimeMillis();
                    if (progressListener != null && (now - lastProgressMs >= 100 || bytesSent == fileSize)) {
                        progressListener.onProgress(bytesSent, fileSize, null);
                        lastProgressMs = now;
                    }
                }
            }
            out.flush();

            boolean ackOk = in.readBoolean();
            long durationMs = Math.max(1, System.currentTimeMillis() - startMs);
            double throughputKBps = (fileSize / 1024.0) / (durationMs / 1000.0);

            if (progressListener != null) {
                progressListener.onProgress(fileSize, fileSize, null);
            }

            return new Result(fileName, fileSize, durationMs, throughputKBps, expectedSha256, ackOk, null);
        }
    }

    public static Result receiveSingle(
            Socket socket,
            Path outputDir,
            TransferProgressListener progressListener,
            Consumer<String> logger
    ) throws Exception {
        Files.createDirectories(outputDir);
        long startMs = System.currentTimeMillis();
        long lastProgressMs = 0;

        try (socket) {
            socket.setReceiveBufferSize(256 * 1024);
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), BUFFER_SIZE));
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            String fileName = in.readUTF();
            long fileSize = in.readLong();
            String expectedSha256 = in.readUTF();

            Path safeName = Paths.get(fileName).getFileName();
            Path savedFile = outputDir.resolve("tcp_" + safeName);

            if (logger != null) {
                logger.accept(String.format("[TCP Baseline] Incoming '%s' (%s) from %s:%d",
                        fileName, RdtUtils.formatBytes(fileSize),
                        socket.getInetAddress().getHostAddress(), socket.getPort()));
            }

            if (progressListener != null) {
                progressListener.onProgress(0, fileSize, null);
            }

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[BUFFER_SIZE];
            long remaining = fileSize;
            long received = 0;

            try (OutputStream fileOut = new BufferedOutputStream(Files.newOutputStream(savedFile), BUFFER_SIZE)) {
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int n = in.read(buf, 0, toRead);
                    if (n < 0) {
                        throw new IllegalStateException("TCP stream closed unexpectedly after " + received + " bytes");
                    }
                    fileOut.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    received += n;
                    remaining -= n;

                    long now = System.currentTimeMillis();
                    if (progressListener != null && (now - lastProgressMs >= 100 || remaining == 0)) {
                        progressListener.onProgress(received, fileSize, null);
                        lastProgressMs = now;
                    }
                }
                fileOut.flush();
            }

            String actualSha256 = digestToHex(digest.digest());
            boolean ok = expectedSha256.isEmpty() || expectedSha256.equals(actualSha256);

            out.writeBoolean(ok);
            out.flush();

            long durationMs = Math.max(1, System.currentTimeMillis() - startMs);
            double throughputKBps = (received / 1024.0) / (durationMs / 1000.0);

            return new Result(fileName, received, durationMs, throughputKBps, actualSha256, ok, savedFile);
        }
    }

    private static String sha256FileHex(Path filePath) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[BUFFER_SIZE];
        try (InputStream in = Files.newInputStream(filePath)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return digestToHex(digest.digest());
    }

    private static String digestToHex(byte[] hash) {
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
