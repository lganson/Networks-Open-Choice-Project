public class TransferStats {
    private long startTimeMs;
    private long endTimeMs;
    private long totalBytesTransferred;
    private int originalPacketsSent;
    private int retransmissions;
    private int duplicateAcksReceived;

    public void start() { this.startTimeMs = System.currentTimeMillis(); }
    public void finish() { this.endTimeMs = System.currentTimeMillis(); }
    public void recordRetransmission() { this.retransmissions++; }

    public long getDurationMs() { return endTimeMs - startTimeMs; }
    public double getThroughputKBps() {
        double seconds = getDurationMs() / 1000.0;
        return seconds > 0 ? (totalBytesTransferred / 1024.0) / seconds : 0;
    }
}