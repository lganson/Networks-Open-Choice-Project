package test;

import adaptive.*;
import core.*;
import transport.*;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Automated real-network experiment runner for Tailscale (and loopback dry-runs).
 *
 * Designed to run on the SENDER machine (typically as root on Linux for `tc netem`
 * or Administrator on Windows for `clumsy.exe`), while the RECEIVER stays untouched
 * running `app.FileTransferUI` (Receive tab) or `app.FileTransferClient serve <port> <dir>`.
 *
 * Outputs a timestamped folder under `Logs/tailscale_suite_<timestamp>/` containing:
 *   - summary.csv        (one row per transfer: RDT & OS TCP)
 *   - segments.csv       (one row per RDT segment: protocol, window, RTT/jitter/loss, retx)
 *   - runs/<run_id>.log  (full per-transfer log)
 *   - suite_console.log  (master suite log)
 */
public class TailscaleExperimentRunner {

    private record ConditionSpec(String name, NetworkConditions conditions) {}
    private record OptProfile(String name, OptimizationConfig config) {}

    private static volatile String activeCleanupIface = null;
    private static volatile boolean useOsNetem = true;

    public static void main(String[] args) throws Exception {
        String host = null;
        int port = 9000;
        int sizeMb = 16;
        Path customFile = null;
        int trials = 3;
        String iface = null;
        String clumsyPath = OsNetemController.findClumsyExe();
        boolean quick = false;
        String part = "all";
        Path logRoot = null;
        boolean resume = false;
        long runTimeoutSec = 600;
        Set<String> includeModes = new HashSet<>();
        Set<String> skipModes = new HashSet<>();
        Set<String> includeConditions = new HashSet<>();
        Set<String> skipConditions = new HashSet<>();
        Set<String> includeProfiles = new HashSet<>();
        Set<String> skipProfiles = new HashSet<>();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--host" -> host = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--size-mb" -> sizeMb = Integer.parseInt(args[++i]);
                case "--file" -> customFile = Paths.get(args[++i]);
                case "--trials" -> trials = Integer.parseInt(args[++i]);
                case "--iface" -> iface = args[++i];
                case "--clumsy" -> clumsyPath = args[++i];
                case "--no-os-netem" -> useOsNetem = false;
                case "--quick" -> quick = true;
                case "--part" -> part = args[++i].toLowerCase(Locale.ROOT);
                case "--log-dir" -> logRoot = Paths.get(args[++i]);
                case "--resume" -> {
                    logRoot = Paths.get(args[++i]);
                    resume = true;
                }
                case "--run-timeout-sec" -> runTimeoutSec = Long.parseLong(args[++i]);
                case "--modes" -> addCsvTokens(args[++i], includeModes, true);
                case "--skip-mode" -> addCsvTokens(args[++i], skipModes, true);
                case "--conditions" -> addCsvTokens(args[++i], includeConditions, false);
                case "--skip-condition" -> addCsvTokens(args[++i], skipConditions, false);
                case "--profiles" -> addCsvTokens(args[++i], includeProfiles, false);
                case "--skip-profile" -> addCsvTokens(args[++i], skipProfiles, false);
                case "--help", "-h" -> {
                    printUsage();
                    return;
                }
                default -> {
                    System.err.println("Unknown argument: " + args[i]);
                    printUsage();
                    return;
                }
            }
        }

        if (host == null || host.isBlank()) {
            System.err.println("ERROR: --host <destIpOrHostname> is required.");
            printUsage();
            return;
        }

        if (quick && trials == 3) {
            trials = 1;
        }

        if (iface == null || iface.isBlank()) {
            iface = detectDefaultInterface(host);
        }

        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        if (logRoot == null) {
            logRoot = Paths.get("Logs", "tailscale_suite_" + ts);
        }
        Path runsDir = logRoot.resolve("runs");
        Files.createDirectories(runsDir);

        Path testFile = (customFile != null)
                ? customFile
                : ensureFixedPayloadFile(Paths.get("Logs", "test_payload_" + sizeMb + "MB.bin"), sizeMb);

        long fileBytes = Files.size(testFile);

        if (useOsNetem) {
            if (OsNetemController.isLinux() && !OsNetemController.isRootOnLinux()) {
                System.err.println("WARNING: Not running as root on Linux; `tc netem` will fail unless run with `sudo -E env HOME=$HOME`.");
            } else if (OsNetemController.isWindows() && !OsNetemController.isAdminOnWindows()) {
                System.err.println("WARNING: Not running as Administrator on Windows; `clumsy.exe` requires an elevated shell.");
            }
        }

        final String cleanupIface = iface;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> cleanupOsNetwork(cleanupIface), "netem-cleanup-hook"));

        Path consoleLogPath = logRoot.resolve("suite_console.log");
        Path summaryCsvPath = logRoot.resolve("summary.csv");
        Path segmentsCsvPath = logRoot.resolve("segments.csv");

        Set<String> completedRunKeys = new HashSet<>();
        int initialRunCounter = 0;
        if (resume && Files.isRegularFile(summaryCsvPath)) {
            initialRunCounter = loadCompletedRuns(summaryCsvPath, completedRunKeys);
        }

        StandardOpenOption[] appendOpts = resume
                ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.APPEND}
                : new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING};

        boolean writeSummaryHeader = !resume || !Files.exists(summaryCsvPath) || Files.size(summaryCsvPath) == 0;
        boolean writeSegmentsHeader = !resume || !Files.exists(segmentsCsvPath) || Files.size(segmentsCsvPath) == 0;

        try (PrintWriter consoleOut = new PrintWriter(Files.newBufferedWriter(consoleLogPath, appendOpts), true);
             BufferedWriter summaryCsv = Files.newBufferedWriter(summaryCsvPath, appendOpts);
             BufferedWriter segmentsCsv = Files.newBufferedWriter(segmentsCsvPath, appendOpts)) {

            if (writeSummaryHeader) {
                summaryCsv.write("run_id,timestamp,part,trial,condition,mode,optimization_profile,"
                        + "opt_large_win,opt_1200_mtu,opt_combined_probe,opt_passive_telem,"
                        + "opt_sr_aimd_fastretx,opt_sr_sack_batch,opt_rbudp_subbatch,"
                        + "file_bytes,duration_ms,throughput_kbps,orig_packets,retx_packets,retx_pct,"
                        + "err_time_ms,segments,protocols_used,sha256_or_status\n");
            }
            if (writeSegmentsHeader) {
                segmentsCsv.write("run_id,condition,mode,optimization_profile,segment_idx,bytes,"
                        + "protocol,window_size,timeout_ms,rtt_ms,jitter_ms,loss_pct,rto_ms,"
                        + "orig_pkts,retx_pkts,err_time_ms,reason\n");
            }
            summaryCsv.flush();
            segmentsCsv.flush();

            logBoth(consoleOut, "==================================================================");
            logBoth(consoleOut, "  TAILSCALE REAL-NETWORK EXPERIMENT SUITE");
            logBoth(consoleOut, "==================================================================");
            logBoth(consoleOut, "Target:       " + host + ":" + port);
            logBoth(consoleOut, "Test File:    " + testFile.toAbsolutePath() + " (" + RdtUtils.formatBytes(fileBytes) + ")");
            logBoth(consoleOut, "Trials:       " + trials + (quick ? " (QUICK mode)" : ""));
            logBoth(consoleOut, "Run Timeout:  " + (runTimeoutSec > 0 ? runTimeoutSec + "s" : "DISABLED"));
            if (resume) {
                logBoth(consoleOut, "Resume Mode:  YES (" + completedRunKeys.size() + " completed runs loaded)");
            }
            if (!includeModes.isEmpty() || !skipModes.isEmpty()) {
                logBoth(consoleOut, "Mode Filter:  include=" + includeModes + " skip=" + skipModes);
            }
            if (!includeConditions.isEmpty() || !skipConditions.isEmpty()) {
                logBoth(consoleOut, "Cond Filter:  include=" + includeConditions + " skip=" + skipConditions);
            }
            if (!includeProfiles.isEmpty() || !skipProfiles.isEmpty()) {
                logBoth(consoleOut, "Prof Filter:  include=" + includeProfiles + " skip=" + skipProfiles);
            }
            logBoth(consoleOut, "OS Emulation: " + (useOsNetem
                    ? (OsNetemController.isLinux() ? "Linux tc netem (iface=" + iface + ")"
                    : (OsNetemController.isWindows() ? "Windows Clumsy (" + clumsyPath + ")" : "Unsupported OS"))
                    : "DISABLED (--no-os-netem)"));
            logBoth(consoleOut, "Log Folder:   " + logRoot.toAbsolutePath());
            logBoth(consoleOut, "------------------------------------------------------------------");

            List<ConditionSpec> protocolConditions = filterConditions(buildProtocolConditions(quick), includeConditions, skipConditions);
            List<String> modes = filterModes(buildModes(quick), includeModes, skipModes);
            List<ConditionSpec> optConditions = filterConditions(buildOptimizationConditions(quick), includeConditions, skipConditions);
            List<OptProfile> optProfiles = filterProfiles(buildOptimizationProfiles(quick), includeProfiles, skipProfiles);

            int runCounter = initialRunCounter;
            int executedCount = 0;

            try {
                // PART A: Protocol & OS TCP Comparison across Network Conditions
                if (("all".equals(part) || "protocols".equals(part)) && !modes.isEmpty()) {
                    logBoth(consoleOut, "\n>>> PART A: Protocol & OS TCP Comparison <<<");
                    for (ConditionSpec cond : protocolConditions) {
                        boolean netemApplied = false;
                        for (int t = 1; t <= trials; t++) {
                            for (String mode : modes) {
                                String key = runKey("protocols", t, cond.name(), mode, "default");
                                if (completedRunKeys.contains(key)) {
                                    logBoth(consoleOut, "[RESUME] Skipping completed: " + key);
                                    continue;
                                }
                                if (!netemApplied) {
                                    applyOsNetwork(iface, clumsyPath, port, cond, consoleOut);
                                    netemApplied = true;
                                }
                                runCounter++;
                                executedCount++;
                                String runId = String.format("A_%03d_%s_%s_t%d", runCounter, cond.name(), mode, t);
                                executeSingleRunWithTimeout(runId, "protocols", t, cond, mode,
                                        new OptProfile("default", OptimizationConfig.defaults()),
                                        host, port, testFile, fileBytes, runsDir, consoleOut, summaryCsv, segmentsCsv,
                                        runTimeoutSec);
                                Thread.sleep(1000);
                            }
                        }
                        if (netemApplied) {
                            cleanupOsNetwork(iface);
                        }
                    }
                }

                // PART B: Optimization Ablation Study (AUTO mode)
                if (("all".equals(part) || "optimizations".equals(part)) && !optProfiles.isEmpty()) {
                    logBoth(consoleOut, "\n>>> PART B: Optimization Ablation Study (AUTO) <<<");
                    for (ConditionSpec cond : optConditions) {
                        boolean netemApplied = false;
                        for (int t = 1; t <= trials; t++) {
                            for (OptProfile opt : optProfiles) {
                                String key = runKey("optimizations", t, cond.name(), "AUTO", opt.name());
                                if (completedRunKeys.contains(key)) {
                                    logBoth(consoleOut, "[RESUME] Skipping completed: " + key);
                                    continue;
                                }
                                if (!netemApplied) {
                                    applyOsNetwork(iface, clumsyPath, port, cond, consoleOut);
                                    netemApplied = true;
                                }
                                runCounter++;
                                executedCount++;
                                String runId = String.format("B_%03d_%s_%s_t%d", runCounter, cond.name(), opt.name(), t);
                                executeSingleRunWithTimeout(runId, "optimizations", t, cond, "AUTO",
                                        opt, host, port, testFile, fileBytes, runsDir, consoleOut, summaryCsv, segmentsCsv,
                                        runTimeoutSec);
                                Thread.sleep(1000);
                            }
                        }
                        if (netemApplied) {
                            cleanupOsNetwork(iface);
                        }
                    }
                }
            } finally {
                cleanupOsNetwork(iface);
            }

            logBoth(consoleOut, "\n==================================================================");
            logBoth(consoleOut, "  EXPERIMENT SUITE COMPLETE (" + executedCount + " transfers executed)");
            logBoth(consoleOut, "  Summary CSV:  " + summaryCsvPath.toAbsolutePath());
            logBoth(consoleOut, "  Segments CSV: " + segmentsCsvPath.toAbsolutePath());
            logBoth(consoleOut, "  Run Logs:     " + runsDir.toAbsolutePath());
            logBoth(consoleOut, "==================================================================");
        }
    }

    private static void executeSingleRunWithTimeout(
            String runId,
            String part,
            int trial,
            ConditionSpec cond,
            String mode,
            OptProfile opt,
            String host,
            int port,
            Path testFile,
            long fileBytes,
            Path runsDir,
            PrintWriter consoleOut,
            BufferedWriter summaryCsv,
            BufferedWriter segmentsCsv,
            long runTimeoutSec
    ) throws IOException {
        if (runTimeoutSec <= 0) {
            executeSingleRun(runId, part, trial, cond, mode, opt, host, port, testFile, fileBytes,
                    runsDir, consoleOut, summaryCsv, segmentsCsv, null);
            return;
        }

        AtomicReference<AutoCloseable> activeLayer = new AtomicReference<>();
        ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "suite-run-" + runId);
            t.setDaemon(true);
            return t;
        });

        Future<?> future = exec.submit(() -> {
            try {
                executeSingleRun(runId, part, trial, cond, mode, opt, host, port, testFile, fileBytes,
                        runsDir, consoleOut, summaryCsv, segmentsCsv, activeLayer);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });

        try {
            future.get(runTimeoutSec, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            String msg = "Timed out after " + runTimeoutSec + "s";
            logBoth(consoleOut, "  -> [TIMEOUT] " + msg);
            AutoCloseable layer = activeLayer.getAndSet(null);
            if (layer != null) {
                try {
                    layer.close();
                } catch (Exception ignored) {
                }
            }
            future.cancel(true);
            Path runLogPath = runsDir.resolve(runId + ".log");
            try {
                Files.writeString(runLogPath, "\n[TIMEOUT] " + msg + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
            }
            String nowIso = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            OptimizationConfig cfg = opt.config();
            summaryCsv.write(String.format(Locale.US,
                    "%s,%s,%s,%d,%s,%s,%s,%b,%b,%b,%b,%b,%b,%b,%d,-1,0.00,0,0,0.00,0,0,\"TIMEOUT\",\"%s\"%n",
                    runId, nowIso, part, trial, cond.name(), mode, opt.name(),
                    cfg.largeWindows(), cfg.tailscaleMtuPayload(), cfg.combinedStartupProbe(),
                    cfg.passiveTelemetry(), cfg.srCongestionAndFastRetx(), cfg.srSackBatching(),
                    cfg.rbudpSubBatching(), fileBytes, msg));
            summaryCsv.flush();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof RuntimeException && cause.getCause() instanceof IOException ioe) {
                throw ioe;
            }
            logBoth(consoleOut, "  -> [ERROR] " + (cause != null ? cause.getMessage() : ee.getMessage()));
        } finally {
            exec.shutdownNow();
        }
    }

    private static void executeSingleRun(
            String runId,
            String part,
            int trial,
            ConditionSpec cond,
            String mode,
            OptProfile opt,
            String host,
            int port,
            Path testFile,
            long fileBytes,
            Path runsDir,
            PrintWriter consoleOut,
            BufferedWriter summaryCsv,
            BufferedWriter segmentsCsv,
            AtomicReference<AutoCloseable> activeLayer
    ) throws IOException {
        String nowIso = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        Path runLogPath = runsDir.resolve(runId + ".log");
        OptimizationConfig cfg = opt.config();

        logBoth(consoleOut, String.format("[%s] Running: cond=%s, mode=%s, opt=%s, trial=%d ...",
                runId, cond.name(), mode, opt.name(), trial));

        try (PrintWriter runLog = new PrintWriter(Files.newBufferedWriter(runLogPath), true)) {
            runLog.printf("=== Run %s | %s | cond=%s (%s) | mode=%s | opt=%s ===%n",
                    runId, nowIso, cond.name(), cond.conditions(), mode, cfg.summary());

            if ("OS_TCP".equals(mode)) {
                TcpBaselineTransfer.Result tcp = TcpBaselineTransfer.sendFile(host, port, testFile, null, runLog::println);
                String line = String.format(Locale.US,
                        "%s,%s,%s,%d,%s,%s,%s,%b,%b,%b,%b,%b,%b,%b,%d,%d,%.2f,0,0,0.00,0,1,OS_TCP,%s%n",
                        runId, nowIso, part, trial, cond.name(), mode, opt.name(),
                        cfg.largeWindows(), cfg.tailscaleMtuPayload(), cfg.combinedStartupProbe(),
                        cfg.passiveTelemetry(), cfg.srCongestionAndFastRetx(), cfg.srSackBatching(),
                        cfg.rbudpSubBatching(),
                        tcp.totalBytes(), tcp.durationMs(), tcp.throughputKBps(), tcp.sha256Hex());
                summaryCsv.write(line);
                summaryCsv.flush();
                logBoth(consoleOut, String.format("  -> OS_TCP: %d ms | %.2f KB/s", tcp.durationMs(), tcp.throughputKBps()));
                return;
            }

            RdtProtocol forced = "AUTO".equals(mode) ? null : RdtProtocol.valueOf(mode);
            try (NetworkTransmissionLayer layer = new NetworkTransmissionLayer(0, host, port)) {
                if (activeLayer != null) {
                    activeLayer.set(layer);
                }
                AdaptiveTransferSender sender = new AdaptiveTransferSender(
                        layer, AdaptiveTransferSender.AUTO_SEGMENT_BYTES, forced, cfg, true, runLog::println);
                AdaptiveTransferSender.Report report = sender.sendFile(testFile);

                long totalOrig = 0;
                long totalRetx = 0;
                long totalErrMs = 0;
                Set<String> protos = new LinkedHashSet<>();

                for (AdaptiveTransferSender.SegmentLog seg : report.segments()) {
                    long orig = seg.stats().getOriginalPacketsSent();
                    long retx = seg.stats().getRetransmissions();
                    long errMs = seg.stats().getErrorHandlingTimeMs();
                    totalOrig += orig;
                    totalRetx += retx;
                    totalErrMs += errMs;
                    protos.add(seg.protocol().getDisplayName());

                    NetworkMetrics m = seg.metricsUsed();
                    String segLine = String.format(Locale.US,
                            "%s,%s,%s,%s,%d,%d,%s,%d,%d,%.2f,%.2f,%.2f,%d,%d,%d,%d,\"%s\"%n",
                            runId, cond.name(), mode, opt.name(),
                            seg.segmentIndex(), seg.bytes(),
                            seg.protocol().name(), seg.windowSize(), seg.timeoutMs(),
                            m != null ? m.getAvgRttMs() : 0.0,
                            m != null ? m.getJitterMs() : 0.0,
                            m != null ? m.getLossRate() * 100.0 : 0.0,
                            m != null ? m.getRecommendedTimeoutMs() : 0L,
                            orig, retx, errMs,
                            seg.reason().replace("\"", "'"));
                    segmentsCsv.write(segLine);
                }
                segmentsCsv.flush();

                double retxPct = (totalOrig + totalRetx) > 0
                        ? (totalRetx * 100.0) / (totalOrig + totalRetx)
                        : 0.0;
                String protoList = String.join(" -> ", protos);

                String line = String.format(Locale.US,
                        "%s,%s,%s,%d,%s,%s,%s,%b,%b,%b,%b,%b,%b,%b,%d,%d,%.2f,%d,%d,%.2f,%d,%d,\"%s\",%s%n",
                        runId, nowIso, part, trial, cond.name(), mode, opt.name(),
                        cfg.largeWindows(), cfg.tailscaleMtuPayload(), cfg.combinedStartupProbe(),
                        cfg.passiveTelemetry(), cfg.srCongestionAndFastRetx(), cfg.srSackBatching(),
                        cfg.rbudpSubBatching(),
                        report.totalBytes(), report.totalDurationMs(), report.overallThroughputKBps(),
                        totalOrig, totalRetx, retxPct, totalErrMs,
                        report.segments().size(), protoList, report.sha256Hex());
                summaryCsv.write(line);
                summaryCsv.flush();

                logBoth(consoleOut, String.format("  -> %s: %d ms | %.2f KB/s | retx=%d (%.2f%%) | protos=%s",
                        mode, report.totalDurationMs(), report.overallThroughputKBps(), totalRetx, retxPct, protoList));
            } finally {
                if (activeLayer != null) {
                    activeLayer.set(null);
                }
            }
        } catch (Exception ex) {
            String errMsg = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            logBoth(consoleOut, "  -> [ERROR] " + errMsg);
            try {
                Files.writeString(runLogPath, "\n[ERROR] " + errMsg + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
            }
            summaryCsv.write(String.format(Locale.US,
                    "%s,%s,%s,%d,%s,%s,%s,%b,%b,%b,%b,%b,%b,%b,%d,-1,0.00,0,0,0.00,0,0,\"ERROR\",\"%s\"%n",
                    runId, nowIso, part, trial, cond.name(), mode, opt.name(),
                    cfg.largeWindows(), cfg.tailscaleMtuPayload(), cfg.combinedStartupProbe(),
                    cfg.passiveTelemetry(), cfg.srCongestionAndFastRetx(), cfg.srSackBatching(),
                    cfg.rbudpSubBatching(), fileBytes, errMsg.replace("\"", "'")));
            summaryCsv.flush();
        }
    }

    private static List<ConditionSpec> buildProtocolConditions(boolean quick) {
        List<ConditionSpec> list = new ArrayList<>();
        list.add(new ConditionSpec("clean", NetworkConditions.ideal()));
        list.add(new ConditionSpec("wan_latency_60ms", NetworkConditions.delayed(50, 70)));
        if (!quick) {
            list.add(new ConditionSpec("mild_loss_3pct", new NetworkConditions(0.03, 0.0, 0.0, 20, 30)));
        }
        list.add(new ConditionSpec("moderate_loss_8pct", new NetworkConditions(0.08, 0.01, 0.0, 30, 50)));
        if (!quick) {
            list.add(new ConditionSpec("harsh_loss_15pct", new NetworkConditions(0.15, 0.02, 0.01, 30, 60)));
        }
        return list;
    }

    private static List<String> buildModes(boolean quick) {
        if (quick) {
            return List.of("OS_TCP", "AUTO", "SELECTIVE_REPEAT", "NACK_BASED");
        }
        return List.of(
                "OS_TCP",
                "AUTO",
                "SELECTIVE_REPEAT",
                "HYBRID_FEC_SR",
                "NACK_BASED",
                "RBUDP",
                "GO_BACK_N",
                "TCP_LIKE"
        );
    }

    private static List<ConditionSpec> buildOptimizationConditions(boolean quick) {
        if (quick) {
            return List.of(new ConditionSpec("clean", NetworkConditions.ideal()));
        }
        return List.of(
                new ConditionSpec("clean", NetworkConditions.ideal()),
                new ConditionSpec("moderate_loss_8pct", new NetworkConditions(0.08, 0.01, 0.0, 30, 50))
        );
    }

    private static List<OptProfile> buildOptimizationProfiles(boolean quick) {
        List<OptProfile> list = new ArrayList<>();
        list.add(new OptProfile("all_on", OptimizationConfig.defaults()));
        list.add(new OptProfile("legacy_baseline", OptimizationConfig.legacyBaseline()));
        if (!quick) {
            list.add(new OptProfile("no_large_win", new OptimizationConfig(false, true, true, true, true, true, true)));
            list.add(new OptProfile("no_1200_mtu", new OptimizationConfig(true, false, true, true, true, true, true)));
            list.add(new OptProfile("no_combined_probe", new OptimizationConfig(true, true, false, true, true, true, true)));
            list.add(new OptProfile("no_passive_telem", new OptimizationConfig(true, true, true, false, true, true, true)));
            list.add(new OptProfile("no_sr_aimd_fastretx", new OptimizationConfig(true, true, true, true, false, true, true)));
            list.add(new OptProfile("no_sr_sack_batch", new OptimizationConfig(true, true, true, true, true, false, true)));
            list.add(new OptProfile("no_rbudp_subbatch", new OptimizationConfig(true, true, true, true, true, true, false)));
        }
        return list;
    }

    private static void applyOsNetwork(String iface, String clumsyPath, int port, ConditionSpec spec, PrintWriter consoleOut) throws Exception {
        cleanupOsNetwork(iface);
        if (!useOsNetem) {
            logBoth(consoleOut, "\n[Condition: " + spec.name() + "] OS emulation skipped (--no-os-netem).");
            return;
        }
        NetworkConditions c = spec.conditions();
        boolean isClean = c.getLossRate() == 0 && c.getDuplicationRate() == 0
                && c.getCorruptionRate() == 0 && c.getMinDelayMs() == 0 && c.getMaxDelayMs() == 0;
        if (isClean) {
            logBoth(consoleOut, "\n[Condition: " + spec.name() + "] Clean network (no tc netem / clumsy applied).");
            return;
        }

        if (OsNetemController.isLinux()) {
            OsNetemController.applyNetem(iface, c);
            activeCleanupIface = iface;
            logBoth(consoleOut, "\n[Condition: " + spec.name() + "] Applied Linux tc netem on " + iface + ": " + c);
        } else if (OsNetemController.isWindows()) {
            OsNetemController.applyClumsy(clumsyPath, port, c);
            logBoth(consoleOut, "\n[Condition: " + spec.name() + "] Applied Windows Clumsy on port " + port + ": " + c);
        }
        Thread.sleep(500);
    }

    private static void cleanupOsNetwork(String iface) {
        if (!useOsNetem) {
            return;
        }
        if (OsNetemController.isLinux() && activeCleanupIface != null) {
            String target = activeCleanupIface;
            activeCleanupIface = null;
            try {
                OsNetemController.resetNetem(target);
            } catch (Exception ignored) {
            }
        } else if (OsNetemController.isWindows()) {
            OsNetemController.stopClumsy();
        }
    }

    private static Path ensureFixedPayloadFile(Path path, int sizeMb) throws IOException {
        long targetBytes = (long) sizeMb * 1024L * 1024L;
        if (Files.isRegularFile(path) && Files.size(path) == targetBytes) {
            return path;
        }
        Files.createDirectories(path.getParent());
        byte[] chunk = new byte[1024 * 1024];
        Random rng = new Random(3540L);
        try (OutputStream out = Files.newOutputStream(path)) {
            for (int m = 0; m < sizeMb; m++) {
                rng.nextBytes(chunk);
                out.write(chunk);
            }
        }
        return path;
    }

    private static String detectDefaultInterface(String host) {
        if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) {
            return "lo";
        }
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (nif.isUp() && nif.getName().startsWith("tailscale")) {
                    return nif.getName();
                }
            }
        } catch (Exception ignored) {
        }
        return "tailscale0";
    }

    private static void logBoth(PrintWriter fileOut, String msg) {
        System.out.println(msg);
        fileOut.println(msg);
        fileOut.flush();
    }

    private static void printUsage() {
        System.out.println("Usage: java -cp bin test.TailscaleExperimentRunner --host <destIpOrHost> [options]");
        System.out.println("Options:");
        System.out.println("  --port <port>              Target UDP/TCP port (default: 9000)");
        System.out.println("  --size-mb <mb>             Fixed payload size in MB (default: 16)");
        System.out.println("  --file <path>              Use an existing fixed file instead of generating one");
        System.out.println("  --trials <n>               Trials per configuration (default: 3, or 1 with --quick)");
        System.out.println("  --iface <name>             Linux tc netem interface (default: auto-detect tailscale0)");
        System.out.println("  --clumsy <path>            Windows clumsy.exe path (default: auto-detect)");
        System.out.println("  --no-os-netem              Skip tc netem / clumsy (baseline or non-root dry-run)");
        System.out.println("  --part <all|protocols|optimizations>  Which experiment block to run (default: all)");
        System.out.println("  --quick                    Smoke-test mode (1 trial, smaller condition/mode subset)");
        System.out.println("  --log-dir <path>           Custom output directory (default: Logs/tailscale_suite_<ts>)");
        System.out.println("  --resume <log-dir>         Resume an existing suite directory, skipping completed runs");
        System.out.println("  --run-timeout-sec <sec>    Per-transfer timeout in seconds (default: 600, 0 to disable)");
        System.out.println("  --modes <m1,m2,...>        Only run these modes (e.g. OS_TCP,AUTO,SELECTIVE_REPEAT)");
        System.out.println("  --skip-mode <m1,m2,...>    Skip these modes (e.g. GO_BACK_N,TCP_LIKE)");
        System.out.println("  --conditions <c1,c2,...>   Only run these conditions (e.g. clean,wan_latency_60ms)");
        System.out.println("  --skip-condition <c1,...>  Skip these conditions (e.g. harsh_loss_15pct)");
        System.out.println("  --profiles <p1,p2,...>     Only run these Part B optimization profiles");
        System.out.println("  --skip-profile <p1,...>    Skip these Part B optimization profiles");
    }

    private static void addCsvTokens(String csv, Set<String> target, boolean upper) {
        for (String raw : csv.split(",")) {
            String trimmed = raw.trim();
            if (!trimmed.isEmpty()) {
                target.add(upper ? trimmed.toUpperCase(Locale.ROOT) : trimmed.toLowerCase(Locale.ROOT));
            }
        }
    }

    private static boolean shouldInclude(String name, Set<String> include, Set<String> skip, boolean upper) {
        String norm = upper ? name.toUpperCase(Locale.ROOT) : name.toLowerCase(Locale.ROOT);
        if (!include.isEmpty() && !include.contains(norm)) {
            return false;
        }
        return !skip.contains(norm);
    }

    private static List<String> filterModes(List<String> modes, Set<String> include, Set<String> skip) {
        List<String> out = new ArrayList<>();
        for (String m : modes) {
            if (shouldInclude(m, include, skip, true)) {
                out.add(m);
            }
        }
        return out;
    }

    private static List<ConditionSpec> filterConditions(List<ConditionSpec> conds, Set<String> include, Set<String> skip) {
        List<ConditionSpec> out = new ArrayList<>();
        for (ConditionSpec c : conds) {
            if (shouldInclude(c.name(), include, skip, false)) {
                out.add(c);
            }
        }
        return out;
    }

    private static List<OptProfile> filterProfiles(List<OptProfile> profiles, Set<String> include, Set<String> skip) {
        List<OptProfile> out = new ArrayList<>();
        for (OptProfile p : profiles) {
            if (shouldInclude(p.name(), include, skip, false)) {
                out.add(p);
            }
        }
        return out;
    }

    private static String runKey(String part, int trial, String condition, String mode, String profile) {
        return part.toLowerCase(Locale.ROOT)
                + "|" + trial
                + "|" + condition.toLowerCase(Locale.ROOT)
                + "|" + mode.toUpperCase(Locale.ROOT)
                + "|" + profile.toLowerCase(Locale.ROOT);
    }

    private static int loadCompletedRuns(Path summaryCsvPath, Set<String> completedRunKeys) throws IOException {
        int maxCounter = 0;
        List<String> lines = Files.readAllLines(summaryCsvPath);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty() || (i == 0 && line.startsWith("run_id,"))) {
                continue;
            }
            String[] cols = line.split(",", -1);
            if (cols.length < 16) {
                continue;
            }
            String runId = cols[0];
            int underscore1 = runId.indexOf('_');
            if (underscore1 >= 0) {
                int underscore2 = runId.indexOf('_', underscore1 + 1);
                if (underscore2 > underscore1 + 1) {
                    try {
                        int num = Integer.parseInt(runId.substring(underscore1 + 1, underscore2));
                        if (num > maxCounter) {
                            maxCounter = num;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            try {
                long durationMs = Long.parseLong(cols[15]);
                if (durationMs < 0) {
                    continue;
                }
                int trial = Integer.parseInt(cols[3]);
                completedRunKeys.add(runKey(cols[2], trial, cols[4], cols[5], cols[6]));
            } catch (NumberFormatException ignored) {
            }
        }
        return maxCounter;
    }
}
