import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Passive TransmissionLayer wrapper for AdaptiveTransferSender.
 * Observes normal DATA, SYN, and FIN packets and their ACKs to measure live RTT
 * and jitter without injecting extra between-segment probe packets.
 */
public class PassiveTelemetryLayer implements TransmissionLayer {
    private final TransmissionLayer delegate;
    private final Map<Integer, Long> dataSentAt = new HashMap<>();
    private final Set<Integer> retransmittedData = new HashSet<>();
    private final Map<Integer, Long> ctrlSentAt = new HashMap<>();
    private final Set<Integer> retransmittedCtrl = new HashSet<>();
    private final List<Long> rttSamples = new ArrayList<>();

    private RdtProtocol activeProtocol = null;
    private int lastTcpAck = -1;

    public PassiveTelemetryLayer(TransmissionLayer delegate) {
        this.delegate = delegate;
    }

    public void beginSegment(RdtProtocol protocol) {
        this.activeProtocol = protocol;
        this.dataSentAt.clear();
        this.retransmittedData.clear();
        this.lastTcpAck = -1;
        this.rttSamples.clear();
    }

    public void resetControlSamples() {
        this.ctrlSentAt.clear();
        this.retransmittedCtrl.clear();
    }

    @Override
    public void send(Packet packet) throws Exception {
        long now = System.currentTimeMillis();
        if (packet.getType() == Packet.Type.DATA) {
            int seq = packet.getSeqNum();
            if (dataSentAt.containsKey(seq)) {
                retransmittedData.add(seq);
            } else {
                dataSentAt.put(seq, now);
            }
        } else if (packet.getType() == Packet.Type.SYN || packet.getType() == Packet.Type.FIN) {
            int seq = packet.getSeqNum();
            if (ctrlSentAt.containsKey(seq)) {
                retransmittedCtrl.add(seq);
            } else {
                ctrlSentAt.put(seq, now);
            }
        }
        delegate.send(packet);
    }

    @Override
    public Packet receive(long timeoutMs) throws Exception {
        Packet pkt = delegate.receive(timeoutMs);
        observeIncoming(pkt);
        return pkt;
    }

    @Override
    public Packet pollNow() throws Exception {
        Packet pkt = delegate.pollNow();
        observeIncoming(pkt);
        return pkt;
    }

    private void observeIncoming(Packet pkt) {
        if (pkt == null || !pkt.isValid() || pkt.getType() != Packet.Type.ACK) {
            return;
        }
        long now = System.currentTimeMillis();
        int ackNum = pkt.getAckNum();

        // Check control (SYN / FIN) RTT first
        int ctrlKey = (activeProtocol == RdtProtocol.TCP_LIKE && !ctrlSentAt.containsKey(ackNum) && ctrlSentAt.containsKey(ackNum - 1))
                ? ackNum - 1
                : ackNum;
        Long ctrlT0 = ctrlSentAt.remove(ctrlKey);
        if (ctrlT0 != null) {
            if (!retransmittedCtrl.remove(ctrlKey)) {
                rttSamples.add(Math.max(1L, now - ctrlT0));
            }
            return;
        }

        // Check DATA RTT (respecting Karn's algorithm)
        if (activeProtocol == RdtProtocol.TCP_LIKE) {
            if (lastTcpAck != -1 && ackNum == lastTcpAck + 1) {
                int seq = ackNum - 1;
                Long t0 = dataSentAt.remove(seq);
                if (t0 != null && !retransmittedData.contains(seq)) {
                    rttSamples.add(Math.max(1L, now - t0));
                }
            }
            if (ackNum > lastTcpAck) {
                lastTcpAck = ackNum;
            }
        } else {
            Long t0 = dataSentAt.remove(ackNum);
            if (t0 != null && !retransmittedData.contains(ackNum)) {
                rttSamples.add(Math.max(1L, now - t0));
            }
        }
    }

    /**
     * Builds updated NetworkMetrics from the passively collected RTT samples
     * combined with the completed segment's observed retransmission rate.
     */
    public NetworkMetrics buildMetrics(NetworkMetrics previous, double observedRetxRate) {
        double avgRtt = previous.getAvgRttMs();
        double jitter = previous.getJitterMs();

        if (rttSamples.size() >= 2) {
            double sum = 0;
            for (long s : rttSamples) {
                sum += s;
            }
            avgRtt = sum / rttSamples.size();

            double varSum = 0;
            for (long s : rttSamples) {
                varSum += Math.pow(s - avgRtt, 2);
            }
            jitter = Math.sqrt(varSum / rttSamples.size());
        } else if (rttSamples.size() == 1) {
            avgRtt = 0.5 * avgRtt + 0.5 * rttSamples.get(0);
        }

        double blendedLoss = observedRetxRate <= 0.0
                ? 0.0
                : Math.min(1.0, 0.25 * previous.getLossRate() + 0.75 * observedRetxRate);

        return new NetworkMetrics(avgRtt, jitter, blendedLoss, Math.max(1, rttSamples.size()));
    }

    @Override
    public void close() {
        delegate.close();
    }
}
