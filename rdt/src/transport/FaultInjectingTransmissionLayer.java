package transport;

import core.*;

import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Wraps a real TransmissionLayer (e.g., NetworkTransmissionLayer) to inject
 * configurable packet loss, delay, jitter, duplication, and corruption live
 * on outgoing packets without needing OS-level tools.
 */
public class FaultInjectingTransmissionLayer implements TransmissionLayer {
    private final TransmissionLayer delegate;
    private final ScheduledExecutorService scheduler;
    private final Random random = new Random();
    private volatile NetworkConditions conditions;
    private volatile boolean enabled;

    public FaultInjectingTransmissionLayer(TransmissionLayer delegate, NetworkConditions conditions, boolean enabled) {
        this.delegate = delegate;
        this.conditions = conditions != null ? conditions : NetworkConditions.ideal();
        this.enabled = enabled;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "fault-injector-scheduler");
            t.setDaemon(true);
            return t;
        });
    }

    public void setConditions(NetworkConditions conditions) {
        this.conditions = conditions != null ? conditions : NetworkConditions.ideal();
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public NetworkConditions getConditions() {
        return conditions;
    }

    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public void send(Packet packet) throws Exception {
        NetworkConditions cond = this.conditions;
        if (!enabled || cond == null) {
            delegate.send(packet);
            return;
        }

        // 1. Drop
        if (cond.getLossRate() > 0 && random.nextDouble() < cond.getLossRate()) {
            return;
        }

        // 2. Corrupt
        Packet toSend = packet;
        if (cond.getCorruptionRate() > 0 && random.nextDouble() < cond.getCorruptionRate()) {
            byte[] bad = packet.getPayload().clone();
            if (bad.length > 0) {
                bad[0] ^= 0xFF;
            }
            toSend = new Packet(packet.getType(), packet.getSeqNum(), packet.getAckNum(), packet.getChecksum(), bad);
        }

        // 3. Delay & Jitter
        long delayMs = cond.getMinDelayMs();
        if (cond.getMaxDelayMs() > cond.getMinDelayMs()) {
            delayMs += (long) (random.nextDouble() * (cond.getMaxDelayMs() - cond.getMinDelayMs()));
        }

        boolean dup = cond.getDuplicationRate() > 0 && random.nextDouble() < cond.getDuplicationRate();
        scheduleSend(toSend, delayMs);
        if (dup) {
            scheduleSend(toSend, delayMs + 5);
        }
    }

    private void scheduleSend(Packet pkt, long delayMs) throws Exception {
        if (delayMs <= 0) {
            delegate.send(pkt);
        } else {
            scheduler.schedule(() -> {
                try {
                    delegate.send(pkt);
                } catch (Exception ignored) {
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public Packet receive(long timeoutMs) throws Exception {
        return delegate.receive(timeoutMs);
    }

    @Override
    public Packet pollNow() throws Exception {
        return delegate.pollNow();
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        delegate.close();
    }
}
