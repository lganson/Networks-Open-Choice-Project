package core;

/**
 * Immutable snapshot of sender-controlled protocol and transport optimizations.
 * Captured when a transfer starts so settings cannot change mid-transfer.
 */
public record OptimizationConfig(
        boolean largeWindows,
        boolean tailscaleMtuPayload,
        boolean combinedStartupProbe,
        boolean passiveTelemetry,
        boolean srCongestionAndFastRetx,
        boolean srSackBatching,
        boolean rbudpSubBatching
) {
    public static OptimizationConfig defaults() {
        return new OptimizationConfig(true, true, true, true, true, true, true);
    }

    public static OptimizationConfig legacyBaseline() {
        return new OptimizationConfig(false, false, false, false, false, false, false);
    }

    public int payloadSizeBytes() {
        return tailscaleMtuPayload ? 1200 : 1400;
    }

    public String summary() {
        return String.format(
                "LargeWin=%s, 1200B_MTU=%s, CombinedProbe=%s, PassiveTelem=%s, SR_AIMD_FastRetx=%s, SR_SackBatch=%s, RBUDP_SubBatch=%s",
                largeWindows, tailscaleMtuPayload, combinedStartupProbe, passiveTelemetry,
                srCongestionAndFastRetx, srSackBatching, rbudpSubBatching
        );
    }
}
