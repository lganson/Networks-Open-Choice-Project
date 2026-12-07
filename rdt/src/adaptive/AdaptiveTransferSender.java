package adaptive;

import core.*;
import transport.*;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Adaptive file/data transfer sender that performs one initial live probe,
 * auto-scales segment size for large files, streams directly from disk,
 * and uses passive in-band telemetry (PassiveTelemetryLayer) to switch
 * protocols mid-transfer without stalling to re-probe between segments.
 */
public class AdaptiveTransferSender {
    public static final int AUTO_SEGMENT_BYTES = 0;
    public static final int DEFAULT_SEGMENT_BYTES = 32 * 1024;
    private static final int CTRL_SEQ_START = -1000;

    public record SegmentLog(
            int segmentIndex,
            int bytes,
            RdtProtocol protocol,
            int windowSize,
            long timeoutMs,
            String reason,
            TransferStats stats,
            NetworkMetrics metricsUsed
    ) {}

    public record Report(
            String fileName,
            long totalBytes,
            long totalDurationMs,
            double overallThroughputKBps,
            String sha256Hex,
            List<SegmentLog> segments
    ) {}

    private final PassiveTelemetryLayer telemetryLayer;
    private final int configuredSegmentBytes; // 0 = auto-scale based on file size
    private final RdtProtocol forcedProtocol; // null = adaptive AUTO mode
    private final OptimizationConfig config;
    private final boolean verbose;
    private final Consumer<String> logger;
    private volatile TransferProgressListener progressListener;
    private int nextCtrlSeq = CTRL_SEQ_START;

    private volatile long completedSegmentBytes = 0;
    private volatile long totalBytesForTransfer = 0;
    private volatile TransferStats activeSegmentStats = null;
    private volatile RdtProtocol activeProtocol = null;

    public AdaptiveTransferSender(TransmissionLayer layer) {
        this(layer, DEFAULT_SEGMENT_BYTES, null, OptimizationConfig.defaults(), true, System.out::println);
    }

    public AdaptiveTransferSender(TransmissionLayer layer, int segmentBytes, RdtProtocol forcedProtocol, boolean verbose) {
        this(layer, segmentBytes, forcedProtocol, OptimizationConfig.defaults(), verbose, System.out::println);
    }

    public AdaptiveTransferSender(TransmissionLayer layer, int segmentBytes, RdtProtocol forcedProtocol, boolean verbose, Consumer<String> logger) {
        this(layer, segmentBytes, forcedProtocol, OptimizationConfig.defaults(), verbose, logger);
    }

    public AdaptiveTransferSender(
            TransmissionLayer layer,
            int segmentBytes,
            RdtProtocol forcedProtocol,
            OptimizationConfig config,
            boolean verbose,
            Consumer<String> logger
    ) {
        this.telemetryLayer = new PassiveTelemetryLayer(layer);
        this.configuredSegmentBytes = segmentBytes <= 0 ? AUTO_SEGMENT_BYTES : Math.max(Packet.MAX_PAYLOAD_SIZE, segmentBytes);
        this.forcedProtocol = forcedProtocol;
        this.config = config != null ? config : OptimizationConfig.defaults();
        this.verbose = verbose;
        this.logger = logger != null ? logger : System.out::println;
    }

    public void setProgressListener(TransferProgressListener progressListener) {
        this.progressListener = progressListener;
    }

    public static int recommendSegmentBytes(long totalBytes) {
        if (totalBytes <= 256L * 1024) {
            return 32 * 1024;          // <= 256 KB -> 32 KB segments
        } else if (totalBytes <= 8L * 1024 * 1024) {
            return 256 * 1024;         // <= 8 MB -> 256 KB segments
        } else if (totalBytes <= 128L * 1024 * 1024) {
            return 2 * 1024 * 1024;    // <= 128 MB -> 2 MB segments
        } else {
            return 32 * 1024 * 1024;   // > 128 MB -> 32 MB segments (~10 segments for 323 MB)
        }
    }

    private void log(String msg) {
        if (verbose) {
            logger.accept(msg);
        }
    }

    private void emitProgress(long bytesDone, long total, RdtProtocol protocol) {
        TransferProgressListener listener = this.progressListener;
        if (listener != null) {
            listener.onProgress(bytesDone, total, protocol);
        }
    }

    public Report sendFile(Path filePath) throws Exception {
        long fileSize = Files.size(filePath);
        String fileName = filePath.getFileName().toString();
        String sha256 = sha256FileHex(filePath);
        try (InputStream in = new BufferedInputStream(Files.newInputStream(filePath), 256 * 1024)) {
            return sendStream(fileName, fileSize, sha256, in);
        }
    }

    public Report send(String fileName, byte[] data) throws Exception {
        String sha256 = sha256Hex(data);
        try (InputStream in = new ByteArrayInputStream(data)) {
            return sendStream(fileName, data.length, sha256, in);
        }
    }

    private Report sendStream(String fileName, long totalBytes, String sha256, InputStream in) throws Exception {
        long transferStart = System.currentTimeMillis();
        int effectiveSegmentBytes = configuredSegmentBytes == AUTO_SEGMENT_BYTES
                ? recommendSegmentBytes(totalBytes)
                : configuredSegmentBytes;

        List<SegmentLog> segmentLogs = new ArrayList<>();
        completedSegmentBytes = 0;
        totalBytesForTransfer = totalBytes;
        activeSegmentStats = null;
        activeProtocol = null;

        ScheduledExecutorService progressTicker = null;
        if (progressListener != null) {
            progressTicker = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sender-progress-ticker");
                t.setDaemon(true);
                return t;
            });
            progressTicker.scheduleAtFixedRate(() -> {
                TransferStats st = activeSegmentStats;
                long inSeg = st != null ? st.getTotalBytesTransferred() : 0;
                long done = Math.min(totalBytesForTransfer, completedSegmentBytes + inSeg);
                emitProgress(done, totalBytesForTransfer, activeProtocol);
            }, 100, 100, TimeUnit.MILLISECONDS);
        }

        try {
            RdtUtils.setThreadPayloadSize(config.payloadSizeBytes());
            log("[AdaptiveSender] Optimizations: " + config.summary());

            String safeName = fileName.replace(":", "_");
            String fileHeader = "FILE:" + safeName + ":" + totalBytes + ":" + sha256;
            NetworkMetrics metrics;
            if (config.combinedStartupProbe()) {
                metrics = NetworkProber.probeWithControl(
                        telemetryLayer, nextCtrlSeq--, fileHeader.getBytes(StandardCharsets.UTF_8), 2, 1000);
                log(String.format("[AdaptiveSender] Combined FILE+Probe: %s | Segment size: %s",
                        metrics, RdtUtils.formatBytes(effectiveSegmentBytes)));
            } else {
                metrics = NetworkProber.probe(telemetryLayer, 0, 8, 500);
                sendControlAndWaitAck(nextCtrlSeq--, fileHeader, Math.max(150, metrics.getRecommendedTimeoutMs()));
                log(String.format("[AdaptiveSender] Separate Probe+FILE: %s | Segment size: %s",
                        metrics, RdtUtils.formatBytes(effectiveSegmentBytes)));
            }
            emitProgress(0, totalBytes, null);

            // 3. Stream segments, adapting via passive in-band telemetry or active re-probing
            long remaining = totalBytes;
            int segmentIndex = 0;
            RdtProtocol previousProtocol = null;

            if (totalBytes == 0) {
                ProtocolSelector.Decision decision = chooseDecision(metrics, 0);
                String segCmd = "SEG:" + segmentIndex + ":" + decision.protocol().name() + ":" + decision.windowSize() + ":" + config.srSackBatching();
                sendControlAndWaitAck(nextCtrlSeq--, segCmd, decision.timeoutMs());

                RdtSender sender = RdtFactory.createSender(decision.protocol(), telemetryLayer, decision.windowSize(), decision.timeoutMs(), config);
                activeProtocol = decision.protocol();
                activeSegmentStats = sender.getStats();
                sender.sendData(new byte[0]);
                sender.finish();
                activeSegmentStats = null;
                segmentLogs.add(new SegmentLog(segmentIndex, 0, decision.protocol(), decision.windowSize(),
                        decision.timeoutMs(), decision.reason(), sender.getStats(), metrics));
            }

            byte[] readBuf = new byte[(int) Math.min(effectiveSegmentBytes, Math.max(1L, totalBytes))];
            while (remaining > 0) {
                int targetLen = (int) Math.min(effectiveSegmentBytes, remaining);
                int len = readFully(in, readBuf, targetLen);
                if (len <= 0) {
                    break;
                }
                byte[] chunk = (len == readBuf.length) ? readBuf : Arrays.copyOf(readBuf, len);

                if (segmentIndex > 0) {
                    SegmentLog prev = segmentLogs.get(segmentLogs.size() - 1);
                    int orig = prev.stats().getOriginalPacketsSent();
                    int retx = prev.stats().getRetransmissions();
                    double observedRetxRate = (orig + retx) > 0 ? (double) retx / (orig + retx) : 0.0;
                    if (config.passiveTelemetry()) {
                        metrics = telemetryLayer.buildMetrics(metrics, observedRetxRate);
                    } else {
                        metrics = NetworkProber.probe(telemetryLayer, segmentIndex, 5, 400).blendWithObservedLoss(observedRetxRate);
                    }
                }

                ProtocolSelector.Decision decision = chooseDecision(metrics, len);
                if (previousProtocol == null) {
                    log(String.format("[AdaptiveSender] Seg %d (%s): Selected %s (win=%d, rto=%dms) [%s]",
                            segmentIndex, RdtUtils.formatBytes(len), decision.protocol(), decision.windowSize(), decision.timeoutMs(), decision.reason()));
                } else if (previousProtocol != decision.protocol()) {
                    log(String.format("[AdaptiveSender] Seg %d (%s): SWITCH %s -> %s | %s [%s]",
                            segmentIndex, RdtUtils.formatBytes(len), previousProtocol, decision.protocol(), metrics, decision.reason()));
                } else if (segmentIndex % 10 == 0 || totalBytes <= 1024 * 1024) {
                    log(String.format("[AdaptiveSender] Seg %d (%s): Keeping %s | %s",
                            segmentIndex, RdtUtils.formatBytes(len), decision.protocol(), metrics));
                }
                previousProtocol = decision.protocol();

                telemetryLayer.beginSegment(decision.protocol());
                String segCmd = "SEG:" + segmentIndex + ":" + decision.protocol().name() + ":" + decision.windowSize() + ":" + config.srSackBatching();
                sendControlAndWaitAck(nextCtrlSeq--, segCmd, Math.max(120, decision.timeoutMs()));

                RdtSender sender = RdtFactory.createSender(decision.protocol(), telemetryLayer, decision.windowSize(), decision.timeoutMs(), config);
                activeProtocol = decision.protocol();
                activeSegmentStats = sender.getStats();
                sender.sendData(chunk);
                sender.finish();
                activeSegmentStats = null;

                completedSegmentBytes += len;
                emitProgress(completedSegmentBytes, totalBytes, decision.protocol());

                segmentLogs.add(new SegmentLog(segmentIndex, len, decision.protocol(), decision.windowSize(),
                        decision.timeoutMs(), decision.reason(), sender.getStats(), metrics));

                remaining -= len;
                segmentIndex++;
            }

            // 4. Send DONE handshake
            String doneCmd = "DONE:" + segmentIndex;
            sendControlAndWaitAck(nextCtrlSeq--, doneCmd, Math.max(150, metrics.getRecommendedTimeoutMs()));
            emitProgress(totalBytes, totalBytes, activeProtocol);

            long durationMs = Math.max(1, System.currentTimeMillis() - transferStart);
            double throughputKBps = (totalBytes / 1024.0) / (durationMs / 1000.0);

            return new Report(fileName, totalBytes, durationMs, throughputKBps, sha256, segmentLogs);
        } finally {
            RdtUtils.setThreadPayloadSize(null);
            activeSegmentStats = null;
            if (progressTicker != null) {
                progressTicker.shutdownNow();
            }
        }
    }

    private static int readFully(InputStream in, byte[] buf, int targetLen) throws Exception {
        int totalRead = 0;
        while (totalRead < targetLen) {
            int n = in.read(buf, totalRead, targetLen - totalRead);
            if (n < 0) {
                break;
            }
            totalRead += n;
        }
        return totalRead;
    }

    private ProtocolSelector.Decision chooseDecision(NetworkMetrics metrics, int chunkBytes) {
        if (forcedProtocol != null) {
            int win = config.largeWindows() ? (metrics.getAvgRttMs() >= 15.0 ? 256 : 128) : 8;
            return new ProtocolSelector.Decision(forcedProtocol, win, metrics.getRecommendedTimeoutMs(), "user-forced protocol");
        }
        return ProtocolSelector.select(metrics, chunkBytes, config.largeWindows());
    }

    private void sendControlAndWaitAck(int ctrlSeq, String command, long timeoutMs) throws Exception {
        Packet syn = Packet.createSyn(ctrlSeq, command.getBytes(StandardCharsets.UTF_8));
        TransferStats dummyStats = new TransferStats();
        RdtUtils.sendReliablyStopAndWait(telemetryLayer, syn, Math.max(300, timeoutMs), RdtUtils.DEFAULT_MAX_CONTROL_RETRIES, dummyStats);
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return digestToHex(digest.digest(data));
    }

    private static String sha256FileHex(Path filePath) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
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
