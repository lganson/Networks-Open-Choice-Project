package test;

import adaptive.*;
import core.*;
import transport.*;

import java.io.BufferedWriter;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone time-varying network condition experiment over a real Tailscale/LAN link.
 * Steps OS-level network conditions mid-transfer through a fixed schedule
 * (clean -> 60ms delay -> 8% loss -> 15% harsh loss -> clean recovery)
 * to showcase AUTO's live protocol adaptation compared against OS_TCP (and optional pinned modes).
 *
 * Usage:
 *   java -cp bin test.DynamicConditionTest --host <destIpOrHost> [--size-mb 32] [--phase-sec 4] [--modes "AUTO,OS_TCP,SELECTIVE_REPEAT"]
 */
public class DynamicConditionTest {

    private record PhaseSpec(String name, NetworkConditions conditions) {}

    private static volatile boolean useOsNetem = true;
    private static volatile String activeIface = "tailscale0";

    public static void main(String[] args) throws Exception {
        String host = null;
        int port = 9000;
        int sizeMb = 32;
        int phaseSec = 4;
        String iface = null;
        String clumsyPath = null;
        List<String> modes = new ArrayList<>(List.of("AUTO", "OS_TCP", "SELECTIVE_REPEAT"));

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--host" -> host = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--size-mb" -> sizeMb = Integer.parseInt(args[++i]);
                case "--phase-sec" -> phaseSec = Integer.parseInt(args[++i]);
                case "--iface" -> iface = args[++i];
                case "--clumsy" -> clumsyPath = args[++i];
                case "--no-os-netem" -> useOsNetem = false;
                case "--modes" -> {
                    modes.clear();
                    for (String m : args[++i].split(",")) {
                        String t = m.trim().toUpperCase(Locale.ROOT);
                        if (!t.isEmpty()) modes.add(t);
                    }
                }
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
            System.err.println("ERROR: --host <destIpOrHost> is required.");
            printUsage();
            return;
        }

        if (iface == null || iface.isBlank()) {
            iface = detectDefaultInterface();
        }
        activeIface = iface;
        if (clumsyPath == null || clumsyPath.isBlank()) {
            clumsyPath = OsNetemController.findClumsyExe();
        }

        if (useOsNetem) {
            if (OsNetemController.isLinux() && !OsNetemController.isRootOnLinux()) {
                System.err.println("ERROR: Linux tc netem requires root (run with sudo -E env HOME=$HOME) or pass --no-os-netem.");
                return;
            }
            if (OsNetemController.isWindows() && (!OsNetemController.isAdminOnWindows() || clumsyPath.isBlank())) {
                System.err.println("ERROR: Windows clumsy.exe requires Administrator PowerShell and a valid --clumsy path (or pass --no-os-netem).");
                return;
            }
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> cleanupOsNetwork(activeIface), "dynamic-netem-cleanup"));

        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Path logRoot = Paths.get("Logs", "dynamic_test_" + ts);
        Files.createDirectories(logRoot);

        Path testFile = ensureFixedPayloadFile(Paths.get("Logs", "test_payload_" + sizeMb + "MB.bin"), sizeMb);
        long fileBytes = Files.size(testFile);

        // Deterministic mixed sequence that continuously repeats every phaseSec seconds until the transfer finishes
        List<PhaseSpec> phases = List.of(
                new PhaseSpec("clean", new NetworkConditions(0.0, 0.0, 0.0, 0, 0)),
                new PhaseSpec("moderate_loss_8pct", new NetworkConditions(0.08, 0.01, 0.0, 30, 50)),
                new PhaseSpec("wan_latency_60ms", new NetworkConditions(0.0, 0.0, 0.0, 50, 70)),
                new PhaseSpec("harsh_loss_15pct", new NetworkConditions(0.15, 0.02, 0.01, 30, 60)),
                new PhaseSpec("clean_recovery", new NetworkConditions(0.0, 0.0, 0.0, 0, 0)),
                new PhaseSpec("mild_loss_3pct", new NetworkConditions(0.03, 0.0, 0.0, 20, 30)),
                new PhaseSpec("harsh_loss_15pct", new NetworkConditions(0.15, 0.02, 0.01, 30, 60)),
                new PhaseSpec("wan_latency_60ms", new NetworkConditions(0.0, 0.0, 0.0, 50, 70))
        );

        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(logRoot.resolve("dynamic_console.log")), true);
             BufferedWriter summaryCsv = Files.newBufferedWriter(logRoot.resolve("summary.csv"));
             BufferedWriter segCsv = Files.newBufferedWriter(logRoot.resolve("segments.csv"))) {

            summaryCsv.write("mode,file_bytes,duration_ms,throughput_kbps,orig_packets,retx_packets,retx_pct,segments,protocols_used,sha256_or_status\n");
            segCsv.write("mode,segment_idx,bytes,protocol,window_size,rtt_ms,jitter_ms,loss_pct,rto_ms,orig_pkts,retx_pkts,reason\n");

            logBoth(out, "==================================================================");
            logBoth(out, "  DYNAMIC TIME-VARYING CONDITION EXPERIMENT");
            logBoth(out, "==================================================================");
            logBoth(out, "Target:      " + host + ":" + port);
            logBoth(out, "Payload:     " + testFile.toAbsolutePath() + " (" + RdtUtils.formatBytes(fileBytes) + ")");
            logBoth(out, "Phase Step:  Continuous swap every " + phaseSec + "s across " + phases.size() + " states");
            logBoth(out, "Modes:       " + modes);
            logBoth(out, "Log Folder:  " + logRoot.toAbsolutePath());
            logBoth(out, "------------------------------------------------------------------");

            for (String mode : modes) {
                logBoth(out, "\n>>> Running Dynamic Schedule for Mode: " + mode + " <<<");
                ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "dynamic-phase-stepper");
                    t.setDaemon(true);
                    return t;
                });

                final String finalIface = iface;
                final String finalClumsy = clumsyPath;
                final int finalPort = port;
                final AtomicInteger phaseIdx = new AtomicInteger(0);
                try {
                    // Apply Phase 0 immediately and continuously swap every phaseSec seconds until transfer completes
                    applyPhase(phases.get(0), finalIface, finalClumsy, finalPort, out);
                    scheduler.scheduleAtFixedRate(() -> {
                        int idx = phaseIdx.incrementAndGet() % phases.size();
                        applyPhase(phases.get(idx), finalIface, finalClumsy, finalPort, out);
                    }, phaseSec, phaseSec, TimeUnit.SECONDS);

                    if ("OS_TCP".equals(mode)) {
                        TcpBaselineTransfer.Result res = TcpBaselineTransfer.sendFile(
                                host, port, testFile, null, line -> logBoth(out, "  " + line));
                        logBoth(out, String.format("  [RESULT] OS_TCP: %d ms | %.2f KB/s | sha256=%s",
                                res.durationMs(), res.throughputKBps(), res.sha256Hex()));
                        summaryCsv.write(String.format(Locale.US, "OS_TCP,%d,%d,%.2f,0,0,0.00,1,OS_TCP,%s%n",
                                fileBytes, res.durationMs(), res.throughputKBps(), res.sha256Hex()));
                    } else {
                        RdtProtocol forced = "AUTO".equals(mode) ? null : RdtProtocol.valueOf(mode);
                        try (NetworkTransmissionLayer layer = new NetworkTransmissionLayer(0, host, port)) {
                            AdaptiveTransferSender sender = new AdaptiveTransferSender(
                                    layer, AdaptiveTransferSender.AUTO_SEGMENT_BYTES, forced,
                                    OptimizationConfig.defaults(), true, line -> logBoth(out, "  " + line));
                            AdaptiveTransferSender.Report report = sender.sendFile(testFile);

                            long orig = 0, retx = 0;
                            List<String> protos = new ArrayList<>();
                            for (AdaptiveTransferSender.SegmentLog seg : report.segments()) {
                                orig += seg.stats().getOriginalPacketsSent();
                                retx += seg.stats().getRetransmissions();
                                String pName = seg.protocol().getDisplayName();
                                if (protos.isEmpty() || !protos.get(protos.size() - 1).equals(pName)) {
                                    protos.add(pName);
                                }
                                segCsv.write(String.format(Locale.US, "%s,%d,%d,%s,%d,%.2f,%.2f,%.2f,%d,%d,%d,\"%s\"%n",
                                        mode, seg.segmentIndex(), seg.bytes(), seg.protocol().name(),
                                        seg.windowSize(), seg.metricsUsed().getAvgRttMs(),
                                        seg.metricsUsed().getJitterMs(), seg.metricsUsed().getLossRate() * 100.0,
                                        seg.metricsUsed().getRecommendedTimeoutMs(),
                                        seg.stats().getOriginalPacketsSent(), seg.stats().getRetransmissions(),
                                        seg.reason().replace("\"", "'")));
                            }
                            double retxPct = (orig + retx) > 0 ? (100.0 * retx) / (orig + retx) : 0.0;
                            String protoChain = String.join(" -> ", protos);
                            logBoth(out, String.format("  [RESULT] %s: %d ms | %.2f KB/s | retx=%d (%.2f%%) | protos=%s",
                                    mode, report.totalDurationMs(), report.overallThroughputKBps(), retx, retxPct, protoChain));
                            summaryCsv.write(String.format(Locale.US, "%s,%d,%d,%.2f,%d,%d,%.2f,%d,\"%s\",%s%n",
                                    mode, fileBytes, report.totalDurationMs(), report.overallThroughputKBps(),
                                    orig, retx, retxPct, report.segments().size(), protoChain, report.sha256Hex()));
                        }
                    }
                    summaryCsv.flush();
                    segCsv.flush();
                } catch (Exception ex) {
                    logBoth(out, "  [ERROR] " + mode + ": " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    summaryCsv.write(String.format(Locale.US, "%s,%d,-1,0.00,0,0,0.00,0,\"ERROR\",\"%s\"%n",
                            mode, fileBytes, String.valueOf(ex.getMessage()).replace("\"", "'")));
                    summaryCsv.flush();
                } finally {
                    scheduler.shutdownNow();
                    cleanupOsNetwork(finalIface);
                    Thread.sleep(1500);
                }
            }
            logBoth(out, "\n=== Dynamic Test Complete! Logs saved to: " + logRoot.toAbsolutePath() + " ===");
        }
    }

    private static synchronized void applyPhase(PhaseSpec spec, String iface, String clumsyPath, int port, PrintWriter out) {
        logBoth(out, String.format("  [PHASE -> %s] %s", spec.name(), spec.conditions()));
        if (!useOsNetem) return;
        try {
            if ("clean".equals(spec.name()) || "clean_recovery".equals(spec.name())) {
                cleanupOsNetwork(iface);
            } else if (OsNetemController.isLinux()) {
                OsNetemController.applyNetem(iface, spec.conditions());
            } else if (OsNetemController.isWindows()) {
                OsNetemController.applyClumsy(clumsyPath, port, spec.conditions());
            }
        } catch (Exception e) {
            logBoth(out, "  [WARN] Failed to apply phase " + spec.name() + ": " + e.getMessage());
        }
    }

    private static void cleanupOsNetwork(String iface) {
        if (!useOsNetem) return;
        try {
            if (OsNetemController.isLinux()) {
                OsNetemController.resetNetem(iface);
            } else if (OsNetemController.isWindows()) {
                OsNetemController.stopClumsy();
            }
        } catch (Exception ignored) {
        }
    }

    private static Path ensureFixedPayloadFile(Path path, int sizeMb) throws Exception {
        long targetBytes = sizeMb * 1024L * 1024L;
        if (Files.exists(path) && Files.size(path) == targetBytes) {
            return path;
        }
        Files.createDirectories(path.getParent());
        Random rng = new Random(3540L);
        byte[] buf = new byte[64 * 1024];
        try (OutputStream out = Files.newOutputStream(path)) {
            long rem = targetBytes;
            while (rem > 0) {
                rng.nextBytes(buf);
                int n = (int) Math.min(buf.length, rem);
                out.write(buf, 0, n);
                rem -= n;
            }
        }
        return path;
    }

    private static String detectDefaultInterface() {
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

    private static void logBoth(PrintWriter out, String msg) {
        System.out.println(msg);
        out.println(msg);
        out.flush();
    }

    private static void printUsage() {
        System.out.println("Usage: java -cp bin test.DynamicConditionTest --host <destIpOrHost> [options]");
        System.out.println("  --port <port>        Target port (default: 9000)");
        System.out.println("  --size-mb <mb>       Payload size in MB (default: 32)");
        System.out.println("  --phase-sec <sec>    Seconds between condition shifts (default: 4)");
        System.out.println("  --modes <m1,m2,...>  Modes to compare (default: AUTO,OS_TCP,SELECTIVE_REPEAT)");
        System.out.println("  --clumsy <path>      Windows clumsy.exe path (auto-detected if omitted)");
        System.out.println("  --iface <name>       Linux tc netem interface (default: auto-detect)");
        System.out.println("  --no-os-netem        Run without OS-level fault injection");
    }
}
