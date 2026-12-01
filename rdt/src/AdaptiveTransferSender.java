import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Adaptive file/data transfer sender that probes live network conditions,
 * partitions payloads into segments, selects the best RDT protocol per segment
 * using empirical benchmark rules, and switches protocols dynamically mid-transfer.
 */
public class AdaptiveTransferSender {
    public static final int DEFAULT_SEGMENT_BYTES = 32 * 1024; // 32 KB per adaptive segment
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

    private final TransmissionLayer layer;
    private final int segmentBytes;
    private final RdtProtocol forcedProtocol; // null = adaptive AUTO mode
    private final boolean verbose;
    private final Consumer<String> logger;
    private int nextCtrlSeq = CTRL_SEQ_START;

    public AdaptiveTransferSender(TransmissionLayer layer) {
        this(layer, DEFAULT_SEGMENT_BYTES, null, true, System.out::println);
    }

    public AdaptiveTransferSender(TransmissionLayer layer, int segmentBytes, RdtProtocol forcedProtocol, boolean verbose) {
        this(layer, segmentBytes, forcedProtocol, verbose, System.out::println);
    }

    public AdaptiveTransferSender(TransmissionLayer layer, int segmentBytes, RdtProtocol forcedProtocol, boolean verbose, Consumer<String> logger) {
        this.layer = layer;
        this.segmentBytes = Math.max(Packet.MAX_PAYLOAD_SIZE, segmentBytes);
        this.forcedProtocol = forcedProtocol;
        this.verbose = verbose;
        this.logger = logger != null ? logger : System.out::println;
    }

    private void log(String msg) {
        if (verbose) {
            logger.accept(msg);
        }
    }

    public Report send(String fileName, byte[] data) throws Exception {
        long transferStart = System.currentTimeMillis();
        String sha256 = sha256Hex(data);
        List<SegmentLog> segmentLogs = new ArrayList<>();

        // 1. Initial live network probe
        int probeRound = 0;
        NetworkMetrics metrics = NetworkProber.probe(layer, probeRound++, 8, 500);
        log("[AdaptiveSender] Initial probe: " + metrics);

        // 2. Send FILE metadata handshake reliably
        String safeName = fileName.replace(":", "_");
        String fileHeader = "FILE:" + safeName + ":" + data.length + ":" + sha256;
        sendControlAndWaitAck(nextCtrlSeq--, fileHeader, Math.max(150, metrics.getRecommendedTimeoutMs()));

        // 3. Stream segments, adapting protocol selection between segments
        int offset = 0;
        int segmentIndex = 0;
        RdtProtocol previousProtocol = null;

        if (data.length == 0) {
            // Send a single empty segment so receiver writes an empty file cleanly
            ProtocolSelector.Decision decision = chooseDecision(metrics, 0);
            String segCmd = "SEG:" + segmentIndex + ":" + decision.protocol().name() + ":" + decision.windowSize();
            sendControlAndWaitAck(nextCtrlSeq--, segCmd, decision.timeoutMs());

            RdtSender sender = RdtFactory.createSender(decision.protocol(), layer, decision.windowSize(), decision.timeoutMs());
            sender.sendData(new byte[0]);
            sender.finish();
            segmentLogs.add(new SegmentLog(segmentIndex, 0, decision.protocol(), decision.windowSize(),
                    decision.timeoutMs(), decision.reason(), sender.getStats(), metrics));
        }

        while (offset < data.length) {
            int len = Math.min(segmentBytes, data.length - offset);
            byte[] chunk = Arrays.copyOfRange(data, offset, offset + len);

            if (segmentIndex > 0) {
                // Re-probe quickly between segments to detect live RTT/jitter/loss shifts
                NetworkMetrics freshProbe = NetworkProber.probe(layer, probeRound++, 5, 400);
                SegmentLog prev = segmentLogs.get(segmentLogs.size() - 1);
                int orig = prev.stats().getOriginalPacketsSent();
                int retx = prev.stats().getRetransmissions();
                double observedRetxRate = (orig + retx) > 0 ? (double) retx / (orig + retx) : 0.0;
                metrics = freshProbe.blendWithObservedLoss(observedRetxRate);
            }

            ProtocolSelector.Decision decision = chooseDecision(metrics, len);
            if (previousProtocol == null) {
                log(String.format("[AdaptiveSender] Seg %d (%d B): Selected %s (win=%d, rto=%dms) [%s]",
                        segmentIndex, len, decision.protocol(), decision.windowSize(), decision.timeoutMs(), decision.reason()));
            } else if (previousProtocol != decision.protocol()) {
                log(String.format("[AdaptiveSender] Seg %d (%d B): SWITCH %s -> %s | %s [%s]",
                        segmentIndex, len, previousProtocol, decision.protocol(), metrics, decision.reason()));
            } else {
                log(String.format("[AdaptiveSender] Seg %d (%d B): Keeping %s | %s",
                        segmentIndex, len, decision.protocol(), metrics));
            }
            previousProtocol = decision.protocol();

            String segCmd = "SEG:" + segmentIndex + ":" + decision.protocol().name() + ":" + decision.windowSize();
            sendControlAndWaitAck(nextCtrlSeq--, segCmd, Math.max(120, decision.timeoutMs()));

            RdtSender sender = RdtFactory.createSender(decision.protocol(), layer, decision.windowSize(), decision.timeoutMs());
            sender.sendData(chunk);
            sender.finish();

            segmentLogs.add(new SegmentLog(segmentIndex, len, decision.protocol(), decision.windowSize(),
                    decision.timeoutMs(), decision.reason(), sender.getStats(), metrics));

            offset += len;
            segmentIndex++;
        }

        // 4. Send DONE handshake
        String doneCmd = "DONE:" + segmentIndex;
        sendControlAndWaitAck(nextCtrlSeq--, doneCmd, Math.max(150, metrics.getRecommendedTimeoutMs()));

        long durationMs = Math.max(1, System.currentTimeMillis() - transferStart);
        double throughputKBps = (data.length / 1024.0) / (durationMs / 1000.0);

        return new Report(fileName, data.length, durationMs, throughputKBps, sha256, segmentLogs);
    }

    private ProtocolSelector.Decision chooseDecision(NetworkMetrics metrics, int chunkBytes) {
        if (forcedProtocol != null) {
            return new ProtocolSelector.Decision(forcedProtocol, 8, metrics.getRecommendedTimeoutMs(), "user-forced protocol");
        }
        return ProtocolSelector.select(metrics, chunkBytes);
    }

    private void sendControlAndWaitAck(int ctrlSeq, String command, long timeoutMs) throws Exception {
        Packet syn = Packet.createSyn(ctrlSeq, command.getBytes(StandardCharsets.UTF_8));
        TransferStats dummyStats = new TransferStats();
        RdtUtils.sendReliablyStopAndWait(layer, syn, Math.max(100, timeoutMs), 25, dummyStats);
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
}
