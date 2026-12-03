package transport;

public class NetworkConditions {
    private final double lossRate;        // [0.0, 1.0]
    private final double duplicationRate; // [0.0, 1.0]
    private final double corruptionRate;  // [0.0, 1.0]
    private final long minDelayMs;        // minimum latency in ms
    private final long maxDelayMs;        // maximum latency in ms

    public NetworkConditions(double lossRate, double duplicationRate, double corruptionRate, long minDelayMs, long maxDelayMs) {
        this.lossRate = lossRate;
        this.duplicationRate = duplicationRate;
        this.corruptionRate = corruptionRate;
        this.minDelayMs = Math.max(0, minDelayMs);
        this.maxDelayMs = Math.max(this.minDelayMs, maxDelayMs);
    }

    public static NetworkConditions ideal() {
        return new NetworkConditions(0.0, 0.0, 0.0, 0, 0);
    }

    public static NetworkConditions lossy(double lossRate) {
        return new NetworkConditions(lossRate, 0.0, 0.0, 0, 0);
    }

    public static NetworkConditions delayed(long minDelayMs, long maxDelayMs) {
        return new NetworkConditions(0.0, 0.0, 0.0, minDelayMs, maxDelayMs);
    }

    public static NetworkConditions realistic(double lossRate, long minDelayMs, long maxDelayMs) {
        return new NetworkConditions(lossRate, 0.01, 0.005, minDelayMs, maxDelayMs);
    }

    public double getLossRate() { return lossRate; }
    public double getDuplicationRate() { return duplicationRate; }
    public double getCorruptionRate() { return corruptionRate; }
    public long getMinDelayMs() { return minDelayMs; }
    public long getMaxDelayMs() { return maxDelayMs; }

    @Override
    public String toString() {
        return String.format("NetworkConditions{loss=%.2f%%, dup=%.2f%%, corrupt=%.2f%%, delay=%d-%dms}",
                lossRate * 100, duplicationRate * 100, corruptionRate * 100, minDelayMs, maxDelayMs);
    }
}
