package adaptive;

import core.*;

/**
 * Selects the optimal RDT protocol, window size, and timeout based on
 * live NetworkMetrics and empirical findings from benchmark_results.csv.
 */
public final class ProtocolSelector {

    public record Decision(RdtProtocol protocol, int windowSize, long timeoutMs, String reason) {}

    private ProtocolSelector() {}

    public static Decision select(NetworkMetrics metrics, int payloadBytes) {
        return select(metrics, payloadBytes, true);
    }

    public static Decision select(NetworkMetrics metrics, int payloadBytes, boolean largeWindows) {
        double rtt = metrics.getAvgRttMs();
        double jitter = metrics.getJitterMs();
        double loss = metrics.getLossRate();
        long timeoutMs = metrics.getRecommendedTimeoutMs();
        int effPayload = RdtUtils.getEffectiveMaxPayloadSize();

        // 1. Very small transfer on clean low-latency link: Stop-and-Wait avoids setup/windowing overhead
        if (payloadBytes <= effPayload * 2 && rtt < 15.0 && loss < 0.02) {
            return new Decision(
                    RdtProtocol.STOP_AND_WAIT,
                    1,
                    timeoutMs,
                    "tiny payload on clean low-RTT link (O(1) overhead)"
            );
        }

        // 2. Heavy loss (>= 12%): RBUDP avoids sliding-window timeout stalls
        if (loss >= 0.12) {
            return new Decision(
                    RdtProtocol.RBUDP,
                    largeWindows ? 256 : 16,
                    timeoutMs,
                    String.format("high loss (%.1f%%) -> RBUDP bulk missing-list rounds", loss * 100)
            );
        }

        // 3. Moderate loss (2%..12%) with meaningful latency: Hybrid XOR FEC + SR cuts retransmissions
        if (loss >= 0.02 && rtt >= 15.0) {
            return new Decision(
                    RdtProtocol.HYBRID_FEC_SR,
                    largeWindows ? 128 : 8,
                    timeoutMs,
                    String.format("moderate loss (%.1f%%) & RTT %.1fms -> Hybrid FEC+SR recovers single drops in 0 RTT", loss * 100, rtt)
            );
        }

        // 4. Clean high-RTT link (even with moderate Wi-Fi jitter): NACK-Based avoids half-duplex ACK contention
        if (rtt >= 20.0 && loss < 0.02 && jitter < 30.0) {
            return new Decision(
                    RdtProtocol.NACK_BASED,
                    largeWindows ? 512 : 16,
                    timeoutMs,
                    String.format("high RTT (%.1fms) & clean link -> NACK-Based avoids ACK-window stalls", rtt)
            );
        }

        // 5. High jitter / reordering with low-to-moderate loss: Selective Repeat + SACK buffers out-of-order packets cleanly
        if (jitter >= 15.0) {
            int window = largeWindows ? (rtt >= 20.0 ? 512 : 256) : 8;
            return new Decision(
                    RdtProtocol.SELECTIVE_REPEAT,
                    window,
                    timeoutMs,
                    String.format("elevated jitter (%.1fms) -> Selective Repeat (SACK) prevents GBN reordering collapse", jitter)
            );
        }

        // 6. Strictly ordered, low-loss, moderate-latency link: Go-Back-N matches SR with O(1) receiver state
        if (loss < 0.02 && jitter < 4.0 && rtt >= 10.0) {
            return new Decision(
                    RdtProtocol.GO_BACK_N,
                    largeWindows ? 256 : 8,
                    timeoutMs,
                    String.format("low-jitter ordered link (rtt=%.1fms, loss=%.1f%%) -> Go-Back-N", rtt, loss * 100)
            );
        }

        // Default fallback: Selective Repeat (SACK) is the safest general-purpose pipelined protocol
        return new Decision(
                RdtProtocol.SELECTIVE_REPEAT,
                largeWindows ? 256 : 8,
                timeoutMs,
                "balanced general-purpose link -> Selective Repeat (SACK)"
        );
    }
}
