package core;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class TransferStats {
    private volatile long startTimeMs;
    private volatile long endTimeMs;

    private final AtomicLong totalBytesTransferred = new AtomicLong(0);
    private final AtomicInteger originalPacketsSent = new AtomicInteger(0);
    private final AtomicInteger retransmissions = new AtomicInteger(0);
    private final AtomicInteger duplicateAcksReceived = new AtomicInteger(0);
    private final AtomicInteger packetsReceived = new AtomicInteger(0);
    private final AtomicInteger duplicatePacketsReceived = new AtomicInteger(0);
    private final AtomicInteger corruptedPacketsReceived = new AtomicInteger(0);
    private final AtomicInteger outOfOrderPacketsReceived = new AtomicInteger(0);
    private final AtomicLong errorHandlingTimeMs = new AtomicLong(0);

    public void start() {
        this.startTimeMs = System.currentTimeMillis();
    }

    public void finish() {
        this.endTimeMs = System.currentTimeMillis();
    }

    public void addBytesTransferred(long bytes) {
        this.totalBytesTransferred.addAndGet(bytes);
    }

    public void recordOriginalPacketSent() {
        this.originalPacketsSent.incrementAndGet();
    }

    public void recordRetransmission() {
        this.retransmissions.incrementAndGet();
    }

    public void recordDuplicateAck() {
        this.duplicateAcksReceived.incrementAndGet();
    }

    public void recordPacketReceived() {
        this.packetsReceived.incrementAndGet();
    }

    public void recordDuplicatePacketReceived() {
        this.duplicatePacketsReceived.incrementAndGet();
    }

    public void recordCorruptedPacketReceived() {
        this.corruptedPacketsReceived.incrementAndGet();
    }

    public void recordOutOfOrderPacketReceived() {
        this.outOfOrderPacketsReceived.incrementAndGet();
    }

    public void addErrorHandlingTimeMs(long durationMs) {
        this.errorHandlingTimeMs.addAndGet(Math.max(0, durationMs));
    }

    public long getStartTimeMs() { return startTimeMs; }
    public long getEndTimeMs() { return endTimeMs; }
    public long getTotalBytesTransferred() { return totalBytesTransferred.get(); }
    public int getOriginalPacketsSent() { return originalPacketsSent.get(); }
    public int getRetransmissions() { return retransmissions.get(); }
    public int getDuplicateAcksReceived() { return duplicateAcksReceived.get(); }
    public int getPacketsReceived() { return packetsReceived.get(); }
    public int getDuplicatePacketsReceived() { return duplicatePacketsReceived.get(); }
    public int getCorruptedPacketsReceived() { return corruptedPacketsReceived.get(); }
    public int getOutOfOrderPacketsReceived() { return outOfOrderPacketsReceived.get(); }
    public long getErrorHandlingTimeMs() { return errorHandlingTimeMs.get(); }

    public long getDurationMs() {
        if (startTimeMs == 0) return 0;
        long end = endTimeMs > 0 ? endTimeMs : System.currentTimeMillis();
        return Math.max(0, end - startTimeMs);
    }

    public double getThroughputKBps() {
        double seconds = getDurationMs() / 1000.0;
        return seconds > 0 ? (totalBytesTransferred.get() / 1024.0) / seconds : 0;
    }

    public void reset() {
        startTimeMs = 0;
        endTimeMs = 0;
        totalBytesTransferred.set(0);
        originalPacketsSent.set(0);
        retransmissions.set(0);
        duplicateAcksReceived.set(0);
        packetsReceived.set(0);
        duplicatePacketsReceived.set(0);
        corruptedPacketsReceived.set(0);
        outOfOrderPacketsReceived.set(0);
        errorHandlingTimeMs.set(0);
    }

    @Override
    public String toString() {
        return String.format(
                "TransferStats[bytes=%d, duration=%dms, throughput=%.2f KB/s, origSent=%d, retx=%d, dupAck=%d, recv=%d, dupRecv=%d, corrupt=%d, ooo=%d, errTime=%dms]",
                totalBytesTransferred.get(), getDurationMs(), getThroughputKBps(),
                originalPacketsSent.get(), retransmissions.get(), duplicateAcksReceived.get(),
                packetsReceived.get(), duplicatePacketsReceived.get(), corruptedPacketsReceived.get(),
                outOfOrderPacketsReceived.get(), errorHandlingTimeMs.get()
        );
    }
}
