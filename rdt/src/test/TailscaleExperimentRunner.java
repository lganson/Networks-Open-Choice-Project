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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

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

        try (PrintWriter consoleOut = new PrintWriter(Files.newBufferedWriter(consoleLogPath), true);
             BufferedWriter summaryCsv = Files.newBufferedWriter(summaryCsvPath);
             BufferedWriter segmentsCsv = Files.newBufferedWriter(segmentsCsvPath)) {

            summaryCsv.write("run_id,timestamp,part,trial,condition,mode,optimization_profile,"
                    + "opt_large_win,opt_1200_mtu,opt_combined_probe,opt_passive_telem,"
                    + "opt_sr_aimd_fastretx,opt_sr_sack_batch,opt_rbudp_subbatch,"
                    + "file_bytes,duration_ms,throughput_kbps,orig_packets,retx_packets,retx_pct,"
                    + "err_time_ms,segments,protocols_used,sha256_or_status\n");
            segmentsCsv.write("run_id,condition,mode,optimization_profile,segment_idx,bytes,"
                    + "protocol,window_size,timeout_ms,rtt_ms,jitter_ms,loss_pct,rto_ms,"
                    + "orig_pkts,retx_pkts,err_time_ms,reason\n");
            summaryCsv.flush();
            segmentsCsv.flush();

            logBoth(consoleOut, "==================================================================");
            logBoth(consoleOut, "  TAILSCALE REAL-NETWORK EXPERIMENT SUITE");
            logBoth(consoleOut, "==================================================================");
            logBoth(consoleOut, "Target:       " + host + ":" + port);
            logBoth(consoleOut, "Test File:    " + testFile.toAbsolutePath() + " (" + RdtUtils.formatBytes(fileBytes) + ")");
            logBoth(consoleOut, "Trials:       " + trials + (quick ? " (QUICK mode)" : ""));
            logBoth(consoleOut, "OS Emulation: " + (useOsNetem
                    ? (OsNetemController.isLinux() ? "Linux tc netem (iface=" + iface + ")"
                    : (OsNetemController.isWindows() ? "Windows Clumsy (" + clumsyPath + ")" : "Unsupported OS"))
                    : "DISABLED (--no-os-netem)"));
            logBoth(consoleOut, "Log Folder:   " + logRoot.toAbsolutePath());
            logBoth(consoleOut, "------------------------------------------------------------------");

            List<ConditionSpec> protocolConditions = buildProtocolConditions(quick);
            List<String> modes = buildModes(quick);
            List<ConditionSpec> optConditions = buildOptimizationConditions(quick);
            List<OptProfile> optProfiles = buildOptimizationProfiles(quick);

            int runCounter = 0;

            try {
                // PART A: Protocol & OS TCP Comparison across Network Conditions
                if ("all".equals(part) || "protocols".equals(part)) {
                    logBoth(consoleOut, "\n>>> PART A: Protocol & OS TCP Comparison <<<");
                    for (ConditionSpec cond : protocolConditions) {
                        applyOsNetwork(iface, clumsyPath, port, cond, consoleOut);
                        for (int t = 1; t <= trials; t++) {
                            for (String mode : modes) {
                                runCounter++;
                                String runId = String.format("A_%03d_%s_%s_t%d", runCounter, cond.name(), mode, t);
                                executeSingleRun(runId, "protocols", t, cond, mode,
                                        new OptProfile("default", OptimizationConfig.defaults()),
                                        host, port, testFile, fileBytes, runsDir, consoleOut, summaryCsv, segmentsCsv);
                                Thread.sleep(1000);
                            }
                        }
                        cleanupOsNetwork(iface);
                    }
                }

                // PART B: Optimization Ablation Study (AUTO mode)
                if ("all".equals(part) || "optimizations".equals(part)) {
                    logBoth(consoleOut, "\n>>> PART B: Optimization Ablation Study (AUTO) <<<");
                    for (ConditionSpec cond : optConditions) {
                        applyOsNetwork(iface, clumsyPath, port, cond, consoleOut);
                        for (int t = 1; t <= trials; t++) {
                            for (OptProfile opt : optProfiles) {
                                runCounter++;
                                String runId = String.format("B_%03d_%s_%s_t%d", runCounter, cond.name(), opt.name(), t);
                                executeSingleRun(runId, "optimizations", t, cond, "AUTO",
                                        opt, host, port, testFile, fileBytes, runsDir, consoleOut, summaryCsv, segmentsCsv);
                                Thread.sleep(1000);
                            }
                        }
                        cleanupOsNetwork(iface);
                    }
                }
            } finally {
                cleanupOsNetwork(iface);
            }

            logBoth(consoleOut, "\n==================================================================");
            logBoth(consoleOut, "  EXPERIMENT SUITE COMPLETE (" + runCounter + " total transfers)");
            logBoth(consoleOut, "  Summary CSV:  " + summaryCsvPath.toAbsolutePath());
            logBoth(consoleOut, "  Segments CSV: " + segmentsCsvPath.toAbsolutePath());
            logBoth(consoleOut, "  Run Logs:     " + runsDir.toAbsolutePath());
            logBoth(consoleOut, "==================================================================");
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
            BufferedWriter segmentsCsv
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
    }
}
