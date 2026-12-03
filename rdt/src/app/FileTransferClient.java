package app;

import core.*;
import transport.*;
import adaptive.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * CLI File Transfer Client for transferring files over UDP (e.g., localhost, LAN, or Tailscale)
 * using either live adaptive protocol switching (AUTO) or a manually pinned RDT protocol.
 *
 * Usage:
 *   Receiver: java -cp bin FileTransferClient receive <listenPort> <outputDir>
 *   Sender:   java -cp bin FileTransferClient send <destHost> <destPort> <filePath> [AUTO|STOP_AND_WAIT|GO_BACK_N|SELECTIVE_REPEAT|HYBRID_FEC_SR|NACK_BASED|RBUDP|TCP_LIKE] [segmentKB]
 */
public class FileTransferClient {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            printUsage();
            return;
        }

        String mode = args[0].toLowerCase();
        switch (mode) {
            case "receive" -> runReceiver(args);
            case "send" -> runSender(args);
            default -> {
                System.err.println("Unknown mode: " + mode);
                printUsage();
            }
        }
    }

    private static void runReceiver(String[] args) throws Exception {
        if (args.length < 3) {
            printUsage();
            return;
        }
        int listenPort = Integer.parseInt(args[1]);
        Path outputDir = Paths.get(args[2]);
        Files.createDirectories(outputDir);

        System.out.printf("Listening for UDP file transfer on port %d (output dir: %s)...%n",
                listenPort, outputDir.toAbsolutePath());

        try (NetworkTransmissionLayer layer = new NetworkTransmissionLayer(listenPort)) {
            CliProgressRenderer cli = new CliProgressRenderer();
            AdaptiveTransferReceiver receiver = new AdaptiveTransferReceiver(layer, 40, true, cli::logLine);
            receiver.setProgressListener(cli::updateProgress);
            AdaptiveTransferReceiver.Result result = receiver.receiveToDirectory(outputDir);
            cli.finishProgress();

            Path outFile = result.savedFile() != null ? result.savedFile() : outputDir.resolve(result.fileName());

            System.out.println("\n=== Receive Complete ===");
            System.out.printf("Saved File:       %s (%d bytes)%n", outFile.toAbsolutePath(), result.totalBytes());
            System.out.printf("Duration:         %d ms (%.2f KB/s)%n", result.durationMs(), result.throughputKBps());
            System.out.printf("Peer:             %s:%d%n", layer.getDestinationAddress(), layer.getDestinationPort());
            System.out.printf("Segments:         %d%n", result.segmentProtocols().size());
            System.out.printf("SHA-256 Match:    %s (%s)%n",
                    result.integrityPassed() ? "PASS" : "FAIL",
                    result.actualSha256());
        }
    }

    private static void runSender(String[] args) throws Exception {
        if (args.length < 4) {
            printUsage();
            return;
        }
        String destHost = args[1];
        int destPort = Integer.parseInt(args[2]);
        Path filePath = Paths.get(args[3]);

        RdtProtocol forcedProtocol = null;
        if (args.length >= 5 && !"AUTO".equalsIgnoreCase(args[4])) {
            forcedProtocol = RdtProtocol.valueOf(args[4].toUpperCase());
        }

        int segmentBytes = AdaptiveTransferSender.AUTO_SEGMENT_BYTES;
        if (args.length >= 6) {
            segmentBytes = Integer.parseInt(args[5]) * 1024;
        }

        long fileSize = Files.size(filePath);
        String fileName = filePath.getFileName().toString();

        System.out.printf("Sending '%s' (%s) to %s:%d | Mode: %s | Segment Size: %s%n",
                fileName, RdtUtils.formatBytes(fileSize), destHost, destPort,
                forcedProtocol == null ? "ADAPTIVE (AUTO)" : forcedProtocol,
                segmentBytes == 0 ? "AUTO" : (segmentBytes / 1024) + " KB");

        try (NetworkTransmissionLayer layer = new NetworkTransmissionLayer(0, destHost, destPort)) {
            CliProgressRenderer cli = new CliProgressRenderer();
            AdaptiveTransferSender sender = new AdaptiveTransferSender(layer, segmentBytes, forcedProtocol, true, cli::logLine);
            sender.setProgressListener(cli::updateProgress);
            AdaptiveTransferSender.Report report = sender.sendFile(filePath);
            cli.finishProgress();

            System.out.println("\n=== Transfer Report ===");
            System.out.printf("Total Duration:   %d ms%n", report.totalDurationMs());
            System.out.printf("Throughput:       %.2f KB/s%n", report.overallThroughputKBps());
            System.out.printf("SHA-256:          %s%n", report.sha256Hex());
            System.out.printf("Segments Sent:    %d%n", report.segments().size());
            int shown = 0;
            for (var seg : report.segments()) {
                if (shown < 20) {
                    System.out.printf("  Seg %d | %6d B | %-18s | Retx: %2d | %s%n",
                            seg.segmentIndex(), seg.bytes(), seg.protocol().getDisplayName(),
                            seg.stats().getRetransmissions(), seg.reason());
                }
                shown++;
            }
            if (report.segments().size() > 20) {
                System.out.printf("  ... (%d more segments omitted)%n", report.segments().size() - 20);
            }
        }
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  Receive: java -cp bin FileTransferClient receive <listenPort> <outputDir>");
        System.out.println("  Send:    java -cp bin FileTransferClient send <destHost> <destPort> <filePath> [AUTO|<protocol>] [segmentKB]");
        System.out.println("  Protocols: AUTO, " + Arrays.toString(RdtProtocol.values()));
    }

    /**
     * Renders an in-place terminal progress bar while keeping log lines clean.
     */
    private static class CliProgressRenderer {
        private static final int BAR_WIDTH = 24;
        private long startTimeMs = 0;
        private boolean progressLineActive = false;

        synchronized void updateProgress(long done, long total, RdtProtocol protocol) {
            if (startTimeMs == 0) {
                startTimeMs = System.currentTimeMillis();
            }
            int pct = total > 0 ? (int) Math.min(100, Math.round((done * 100.0) / total)) : 100;
            int filled = (int) Math.round((pct / 100.0) * BAR_WIDTH);
            String bar = "=".repeat(Math.max(0, filled)) + (filled < BAR_WIDTH ? ">" : "")
                    + " ".repeat(Math.max(0, BAR_WIDTH - filled - (filled < BAR_WIDTH ? 1 : 0)));
            String summary = RdtUtils.formatProgressSummary(done, total, startTimeMs, protocol);
            System.out.print("\r[" + bar + "] " + summary + "   ");
            System.out.flush();
            progressLineActive = true;
        }

        synchronized void logLine(String msg) {
            if (progressLineActive) {
                System.out.print("\r" + " ".repeat(96) + "\r");
                progressLineActive = false;
            }
            System.out.println(msg);
        }

        synchronized void finishProgress() {
            if (progressLineActive) {
                System.out.println();
                progressLineActive = false;
            }
        }
    }
}
