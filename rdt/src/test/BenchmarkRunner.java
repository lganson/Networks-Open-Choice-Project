package test;

import core.*;
import transport.*;
import protocols.*;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Automated Benchmark Runner for profiling all 7 RDT protocols across
 * latency, loss, jitter (reordering), and asymmetric reverse-path sweeps.
 * Outputs averaged results to CSV for graphing and report analysis.
 */
public class BenchmarkRunner {
    private static final int PAYLOAD_BYTES = 20 * 1024; // 20 KB (~15 packets)
    private static final int WINDOW_SIZE = 8;

    public static void main(String[] args) throws Exception {
        String outputCsv = args.length > 0 ? args[0] : "benchmark_results.csv";
        int trials = args.length > 1 ? Integer.parseInt(args[1]) : 3;

        byte[] payload = generatePayload(PAYLOAD_BYTES);
        String expectedHash = sha256Hex(payload);

        List<ScenarioSpec> scenarios = buildScenarios();
        List<BenchmarkRow> rows = new ArrayList<>();

        System.out.println("=========================================================================");
        System.out.println("                     RDT PROTOCOL BENCHMARK RUNNER                       ");
        System.out.println("=========================================================================");
        System.out.printf("Payload: %d bytes | Window: %d | Trials/Point: %d | Output: %s%n",
                PAYLOAD_BYTES, WINDOW_SIZE, trials, outputCsv);

        for (ScenarioSpec spec : scenarios) {
            System.out.printf("%n[%s] %s (timeout=%dms)%n", spec.sweepName, spec.label, spec.timeoutMs);
            for (RdtProtocol protocol : RdtProtocol.values()) {
                BenchmarkRow row = runTrials(spec, protocol, payload, expectedHash, trials);
                rows.add(row);
                System.out.printf(Locale.US,
                        "  %-18s | AvgTime: %6.1f ms | Throughput: %7.2f KB/s | Retx: %5.1f | ErrTime: %6.1f ms | Pass: %d/%d%n",
                        protocol.getDisplayName(),
                        row.avgDurationMs,
                        row.avgThroughputKBps,
                        row.avgRetransmissions,
                        row.avgErrorHandlingMs,
                        row.passes,
                        trials);
            }
        }

        writeCsv(outputCsv, rows);
        System.out.printf("%nBenchmark complete! Wrote %d rows to %s%n", rows.size(), outputCsv);
    }

    private static List<ScenarioSpec> buildScenarios() {
        List<ScenarioSpec> list = new ArrayList<>();

        // 1. Latency Sweep (0% loss, fixed one-way delay -> 0..160ms RTT)
        long[] delays = {0, 10, 25, 50, 80};
        for (long d : delays) {
            NetworkConditions cond = NetworkConditions.delayed(d, d);
            list.add(new ScenarioSpec(
                    "latency_sweep",
                    (d * 2) + "ms RTT",
                    cond,
                    cond,
                    computeTimeoutMs(cond, cond)
            ));
        }

        // 2. Packet Loss Sweep (15ms fixed one-way delay = 30ms RTT, symmetric loss)
        double[] losses = {0.0, 0.02, 0.05, 0.10, 0.20};
        for (double loss : losses) {
            NetworkConditions cond = new NetworkConditions(loss, 0.0, 0.0, 15, 15);
            list.add(new ScenarioSpec(
                    "loss_sweep",
                    String.format(Locale.US, "%.0f%% loss", loss * 100),
                    cond,
                    cond,
                    computeTimeoutMs(cond, cond)
            ));
        }

        // 3. Jitter / Reordering Sweep (0% loss, 30ms mean one-way delay)
        long[][] jitters = {{30, 30}, {25, 35}, {20, 40}, {10, 50}};
        for (long[] range : jitters) {
            NetworkConditions cond = NetworkConditions.delayed(range[0], range[1]);
            long halfSpread = (range[1] - range[0]) / 2;
            list.add(new ScenarioSpec(
                    "jitter_sweep",
                    String.format("30ms +/-%dms", halfSpread),
                    cond,
                    cond,
                    computeTimeoutMs(cond, cond)
            ));
        }

        // 4. Asymmetric Reverse-Path Loss Sweep (5% fwd loss @20ms, varying reverse ACK loss @50ms)
        double[] revLosses = {0.0, 0.10, 0.20, 0.35};
        NetworkConditions asymFwd = new NetworkConditions(0.05, 0.0, 0.0, 20, 20);
        for (double revLoss : revLosses) {
            NetworkConditions asymRev = new NetworkConditions(revLoss, 0.0, 0.0, 50, 50);
            list.add(new ScenarioSpec(
                    "asymmetric_reverse_sweep",
                    String.format(Locale.US, "%.0f%% rev loss", revLoss * 100),
                    asymFwd,
                    asymRev,
                    computeTimeoutMs(asymFwd, asymRev)
            ));
        }

        return list;
    }

    private static long computeTimeoutMs(NetworkConditions fwd, NetworkConditions rev) {
        long maxRtt = fwd.getMaxDelayMs() + rev.getMaxDelayMs();
        return Math.max(60, Math.round(maxRtt * 1.6) + 30);
    }

    private static BenchmarkRow runTrials(
            ScenarioSpec spec,
            RdtProtocol protocol,
            byte[] payload,
            String expectedHash,
            int trials
    ) throws Exception {
        double sumDuration = 0;
        double sumThroughput = 0;
        double sumOrig = 0;
        double sumRetx = 0;
        double sumErrTime = 0;
        long minDuration = Long.MAX_VALUE;
        long maxDuration = Long.MIN_VALUE;
        int passes = 0;

        for (int t = 0; t < trials; t++) {
            try (var pair = SimulatedTransmissionLayer.createConnectedPair(spec.forward, spec.reverse)) {
                RdtSender sender = createSender(protocol, pair.sender, WINDOW_SIZE, spec.timeoutMs);
                RdtReceiver receiver = createReceiver(protocol, pair.receiver, WINDOW_SIZE);

                AtomicReference<byte[]> receivedRef = new AtomicReference<>();
                AtomicReference<Exception> errRef = new AtomicReference<>();

                Thread recvThread = new Thread(() -> {
                    try {
                        receivedRef.set(receiver.receiveData());
                    } catch (Exception e) {
                        errRef.set(e);
                    }
                });
                recvThread.start();

                sender.sendData(payload);
                sender.finish();
                recvThread.join(60_000);

                if (errRef.get() != null) {
                    throw errRef.get();
                }

                byte[] received = receivedRef.get();
                boolean ok = received != null
                        && Arrays.equals(payload, received)
                        && expectedHash.equals(sha256Hex(received));
                if (ok) {
                    passes++;
                }

                TransferStats st = sender.getStats();
                long dur = st.getDurationMs();
                sumDuration += dur;
                sumThroughput += st.getThroughputKBps();
                sumOrig += st.getOriginalPacketsSent();
                sumRetx += st.getRetransmissions();
                sumErrTime += st.getErrorHandlingTimeMs();
                if (dur < minDuration) minDuration = dur;
                if (dur > maxDuration) maxDuration = dur;
            }
        }

        return new BenchmarkRow(
                spec,
                protocol,
                trials,
                sumDuration / trials,
                minDuration,
                maxDuration,
                sumThroughput / trials,
                sumOrig / trials,
                sumRetx / trials,
                sumErrTime / trials,
                passes
        );
    }

    private static void writeCsv(String path, List<BenchmarkRow> rows) throws Exception {
        try (PrintWriter out = new PrintWriter(new BufferedWriter(new FileWriter(path)))) {
            out.println("sweep,condition_label,fwd_loss_rate,fwd_dup_rate,fwd_corrupt_rate,"
                    + "fwd_min_delay_ms,fwd_max_delay_ms,rev_loss_rate,rev_min_delay_ms,rev_max_delay_ms,"
                    + "payload_bytes,window_size,timeout_ms,protocol,trials,"
                    + "avg_duration_ms,min_duration_ms,max_duration_ms,avg_throughput_kbps,"
                    + "avg_orig_packets,avg_retransmissions,avg_error_handling_ms,integrity_passes");

            for (BenchmarkRow r : rows) {
                ScenarioSpec s = r.spec;
                out.printf(Locale.US,
                        "%s,%s,%.4f,%.4f,%.4f,%d,%d,%.4f,%d,%d,%d,%d,%d,%s,%d,%.2f,%d,%d,%.2f,%.2f,%.2f,%.2f,%d%n",
                        csvEscape(s.sweepName),
                        csvEscape(s.label),
                        s.forward.getLossRate(),
                        s.forward.getDuplicationRate(),
                        s.forward.getCorruptionRate(),
                        s.forward.getMinDelayMs(),
                        s.forward.getMaxDelayMs(),
                        s.reverse.getLossRate(),
                        s.reverse.getMinDelayMs(),
                        s.reverse.getMaxDelayMs(),
                        PAYLOAD_BYTES,
                        WINDOW_SIZE,
                        s.timeoutMs,
                        csvEscape(r.protocol.getDisplayName()),
                        r.trials,
                        r.avgDurationMs,
                        r.minDurationMs,
                        r.maxDurationMs,
                        r.avgThroughputKBps,
                        r.avgOrigPackets,
                        r.avgRetransmissions,
                        r.avgErrorHandlingMs,
                        r.passes
                );
            }
        }
    }

    private static String csvEscape(String value) {
        if (value.contains(",") || value.contains("\"")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private static RdtSender createSender(RdtProtocol protocol, TransmissionLayer layer, int windowSize, long timeoutMs) {
        return switch (protocol) {
            case STOP_AND_WAIT -> new StopAndWaitSender(layer, timeoutMs);
            case GO_BACK_N -> new GbnSender(layer, windowSize, timeoutMs);
            case SELECTIVE_REPEAT -> new SrSender(layer, windowSize, timeoutMs);
            case HYBRID_FEC_SR -> new FecSrSender(layer, windowSize, 4, timeoutMs);
            case NACK_BASED -> new NackSender(layer, timeoutMs);
            case RBUDP -> new RbudpSender(layer, timeoutMs);
            case TCP_LIKE -> new TcpLikeSender(layer, timeoutMs);
        };
    }

    private static RdtReceiver createReceiver(RdtProtocol protocol, TransmissionLayer layer, int windowSize) {
        return switch (protocol) {
            case STOP_AND_WAIT -> new StopAndWaitReceiver(layer);
            case GO_BACK_N -> new GbnReceiver(layer);
            case SELECTIVE_REPEAT -> new SrReceiver(layer, windowSize);
            case HYBRID_FEC_SR -> new FecSrReceiver(layer, windowSize);
            case NACK_BASED -> new NackReceiver(layer);
            case RBUDP -> new RbudpReceiver(layer);
            case TCP_LIKE -> new TcpLikeReceiver(layer);
        };
    }

    private static byte[] generatePayload(int size) {
        byte[] data = new byte[size];
        new Random(12345).nextBytes(data);
        return data;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private record ScenarioSpec(
            String sweepName,
            String label,
            NetworkConditions forward,
            NetworkConditions reverse,
            long timeoutMs
    ) {}

    private record BenchmarkRow(
            ScenarioSpec spec,
            RdtProtocol protocol,
            int trials,
            double avgDurationMs,
            long minDurationMs,
            long maxDurationMs,
            double avgThroughputKBps,
            double avgOrigPackets,
            double avgRetransmissions,
            double avgErrorHandlingMs,
            int passes
    ) {}
}
