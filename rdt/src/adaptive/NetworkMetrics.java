package adaptive;

/**
 * Snapshot of live measured network metrics used by the adaptive protocol selector.
 */
public class NetworkMetrics {
    private final double avgRttMs;
    private final double jitterMs;
    private final double lossRate;
    private final int samples;

    public NetworkMetrics(double avgRttMs, double jitterMs, double lossRate, int samples) {
        this.avgRttMs = Math.max(0.0, avgRttMs);
        this.jitterMs = Math.max(0.0, jitterMs);
        this.lossRate = Math.max(0.0, Math.min(1.0, lossRate));
        this.samples = samples;
    }

    public double getAvgRttMs() { return avgRttMs; }
    public double getJitterMs() { return jitterMs; }
    public double getLossRate() { return lossRate; }
    public int getSamples() { return samples; }

    public long getRecommendedTimeoutMs() {
        long rto = Math.round(avgRttMs * 1.6 + jitterMs * 4.0 + 35.0);
        return Math.max(60L, Math.min(2000L, rto));
    }

    /**
     * Blends probe metrics with empirical loss observed from the most recent segment transfer.
     */
    public NetworkMetrics blendWithObservedLoss(double segmentRetxRate) {
        double blendedLoss = 0.4 * this.lossRate + 0.6 * Math.max(0.0, Math.min(1.0, segmentRetxRate));
        return new NetworkMetrics(this.avgRttMs, this.jitterMs, blendedLoss, this.samples);
    }

    @Override
    public String toString() {
        return String.format("NetworkMetrics[rtt=%.1fms, jitter=%.1fms, loss=%.1f%%, rto=%dms]",
                avgRttMs, jitterMs, lossRate * 100.0, getRecommendedTimeoutMs());
    }
}
