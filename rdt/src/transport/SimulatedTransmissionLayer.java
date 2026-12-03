package transport;

import core.*;

import java.util.Random;
import java.util.concurrent.*;

public class SimulatedTransmissionLayer implements TransmissionLayer {
    private final BlockingQueue<Packet> incomingQueue = new LinkedBlockingQueue<>();
    private final ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;
    private final Random random = new Random();
    private final SimulationStats stats = new SimulationStats();

    private volatile NetworkConditions conditions;
    private volatile SimulatedTransmissionLayer peer;

    public SimulatedTransmissionLayer(NetworkConditions conditions) {
        this(conditions, Executors.newSingleThreadScheduledExecutor(), true);
    }

    public SimulatedTransmissionLayer(NetworkConditions conditions, ScheduledExecutorService scheduler, boolean ownsScheduler) {
        this.conditions = conditions != null ? conditions : NetworkConditions.ideal();
        this.scheduler = scheduler;
        this.ownsScheduler = ownsScheduler;
    }

    /**
     * Connects this layer to its peer endpoint.
     */
    public void setPeer(SimulatedTransmissionLayer peer) {
        this.peer = peer;
    }

    /**
     * Updates network conditions dynamically (useful for simulating changing network conditions).
     */
    public void setConditions(NetworkConditions conditions) {
        this.conditions = conditions != null ? conditions : NetworkConditions.ideal();
    }

    public NetworkConditions getConditions() {
        return conditions;
    }

    public SimulationStats getStats() {
        return stats;
    }

    /**
     * Sends a packet to the peer according to configured network conditions (loss, delay, corruption, duplication).
     */
    @Override
    public void send(Packet packet) throws Exception {
        if (peer == null) {
            throw new IllegalStateException("Simulated layer has no peer connected.");
        }

        stats.recordSent();

        // 1. Packet Loss Simulation
        if (random.nextDouble() < conditions.getLossRate()) {
            stats.recordDropped();
            return; // Dropped packet: silently do not deliver
        }

        // 2. Packet Corruption Simulation
        Packet packetToSend = packet;
        if (random.nextDouble() < conditions.getCorruptionRate()) {
            stats.recordCorrupted();
            packetToSend = corruptPacket(packet);
        }

        // 3. Packet Delay & Duplication Simulation
        long delay = calculateDelay(conditions);
        boolean duplicate = random.nextDouble() < conditions.getDuplicationRate();

        deliverPacket(peer, packetToSend, delay);

        if (duplicate) {
            stats.recordDuplicated();
            // Deliver duplicate with slight additional jitter
            deliverPacket(peer, packetToSend, delay + 5);
        }
    }

    private void deliverPacket(SimulatedTransmissionLayer destination, Packet packet, long delayMs) {
        if (delayMs <= 0) {
            destination.incomingQueue.offer(packet);
            stats.recordDelivered();
        } else {
            scheduler.schedule(() -> {
                destination.incomingQueue.offer(packet);
                stats.recordDelivered();
            }, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private long calculateDelay(NetworkConditions cond) {
        if (cond.getMaxDelayMs() <= cond.getMinDelayMs()) {
            return cond.getMinDelayMs();
        }
        long range = cond.getMaxDelayMs() - cond.getMinDelayMs();
        return cond.getMinDelayMs() + (long) (random.nextDouble() * range);
    }

    private Packet corruptPacket(Packet p) {
        byte[] corruptedPayload = p.getPayload().clone();
        if (corruptedPayload.length > 0) {
            corruptedPayload[0] ^= 0xFF; // Flip bits in payload
        }
        // Preserve original checksum so that p.isValid() will evaluate to false
        return new Packet(p.getType(), p.getSeqNum(), p.getAckNum(), p.getChecksum(), corruptedPayload);
    }

    /**
     * Receives the next packet from the incoming queue.
     * @param timeoutMs maximum time to wait in ms; 0 waits indefinitely.
     * @return Packet received, or null if timed out.
     */
    @Override
    public Packet receive(long timeoutMs) throws InterruptedException {
        if (timeoutMs <= 0) {
            return incomingQueue.take();
        } else {
            return incomingQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public Packet pollNow() {
        return incomingQueue.poll();
    }

    @Override
    public void close() {
        if (ownsScheduler && !scheduler.isShutdown()) {
            scheduler.shutdownNow();
        }
        incomingQueue.clear();
    }

    /**
     * Factory to create two connected simulated endpoints (e.g. Sender and Receiver).
     */
    public static Pair createConnectedPair(NetworkConditions forwardConditions, NetworkConditions reverseConditions) {
        ScheduledExecutorService sharedScheduler = Executors.newSingleThreadScheduledExecutor();
        SimulatedTransmissionLayer sender = new SimulatedTransmissionLayer(forwardConditions, sharedScheduler, false);
        SimulatedTransmissionLayer receiver = new SimulatedTransmissionLayer(reverseConditions, sharedScheduler, false);

        sender.setPeer(receiver);
        receiver.setPeer(sender);

        return new Pair(sender, receiver, sharedScheduler);
    }

    public static class Pair implements AutoCloseable {
        public final SimulatedTransmissionLayer sender;
        public final SimulatedTransmissionLayer receiver;
        private final ScheduledExecutorService scheduler;

        public Pair(SimulatedTransmissionLayer sender, SimulatedTransmissionLayer receiver, ScheduledExecutorService scheduler) {
            this.sender = sender;
            this.receiver = receiver;
            this.scheduler = scheduler;
        }

        @Override
        public void close() {
            sender.close();
            receiver.close();
            if (scheduler != null && !scheduler.isShutdown()) {
                scheduler.shutdownNow();
            }
        }
    }
}
