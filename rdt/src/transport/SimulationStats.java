package transport;

import java.util.concurrent.atomic.AtomicLong;

public class SimulationStats {
    private final AtomicLong packetsSent = new AtomicLong(0);
    private final AtomicLong packetsDelivered = new AtomicLong(0);
    private final AtomicLong packetsDropped = new AtomicLong(0);
    private final AtomicLong packetsDuplicated = new AtomicLong(0);
    private final AtomicLong packetsCorrupted = new AtomicLong(0);

    public void recordSent() { packetsSent.incrementAndGet(); }
    public void recordDelivered() { packetsDelivered.incrementAndGet(); }
    public void recordDropped() { packetsDropped.incrementAndGet(); }
    public void recordDuplicated() { packetsDuplicated.incrementAndGet(); }
    public void recordCorrupted() { packetsCorrupted.incrementAndGet(); }

    public long getPacketsSent() { return packetsSent.get(); }
    public long getPacketsDelivered() { return packetsDelivered.get(); }
    public long getPacketsDropped() { return packetsDropped.get(); }
    public long getPacketsDuplicated() { return packetsDuplicated.get(); }
    public long getPacketsCorrupted() { return packetsCorrupted.get(); }

    public void reset() {
        packetsSent.set(0);
        packetsDelivered.set(0);
        packetsDropped.set(0);
        packetsDuplicated.set(0);
        packetsCorrupted.set(0);
    }

    @Override
    public String toString() {
        return String.format("SimulationStats[sent=%d, delivered=%d, dropped=%d, duped=%d, corrupt=%d]",
                packetsSent.get(), packetsDelivered.get(), packetsDropped.get(),
                packetsDuplicated.get(), packetsCorrupted.get());
    }
}
