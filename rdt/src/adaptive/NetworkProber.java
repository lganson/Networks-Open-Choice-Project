package adaptive;

import core.*;
import transport.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Measures live RTT, jitter, and round-trip loss rate by sending lightweight
 * SYN probe packets and waiting for echoed ACK responses.
 */
public final class NetworkProber {
    public static final String PROBE_PREFIX = "PROBE:";
    private static final int PROBE_BASE_SEQ = -1_000_000;

    private NetworkProber() {}

    public static boolean isProbePacket(Packet pkt) {
        if (pkt == null || pkt.getType() != Packet.Type.SYN) {
            return false;
        }
        String payload = new String(pkt.getPayload(), StandardCharsets.UTF_8);
        return payload.startsWith(PROBE_PREFIX);
    }

    /**
     * Combines an initial control SYN (e.g., FILE metadata) with lightweight probe SYNs
     * in a single burst so connection setup and initial RTT/jitter/loss measurement
     * complete in 1 RTT without extra sleep delays.
     */
    public static NetworkMetrics probeWithControl(
            TransmissionLayer layer,
            int ctrlSeq,
            byte[] controlPayload,
            int extraProbes,
            long timeoutMs
    ) throws Exception {
        Map<Integer, Long> sentAt = new HashMap<>();
        List<Long> rttSamples = new ArrayList<>();

        Packet ctrlPkt = Packet.createSyn(ctrlSeq, controlPayload);
        sentAt.put(ctrlSeq, System.currentTimeMillis());
        layer.send(ctrlPkt);

        for (int i = 0; i < extraProbes; i++) {
            int pSeq = PROBE_BASE_SEQ - i;
            byte[] payload = (PROBE_PREFIX + i).getBytes(StandardCharsets.UTF_8);
            sentAt.put(pSeq, System.currentTimeMillis());
            layer.send(Packet.createSyn(pSeq, payload));
        }

        boolean ctrlAcked = false;
        int totalExpected = 1 + extraProbes;
        long deadline = System.currentTimeMillis() + timeoutMs;

        while (rttSamples.size() < totalExpected) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            Packet resp = layer.receive(remaining);
            if (resp == null) {
                break;
            }
            if (!resp.isValid() || resp.getType() != Packet.Type.ACK) {
                continue;
            }
            int ackNum = resp.getAckNum();
            if (ackNum == ctrlSeq) {
                ctrlAcked = true;
            }
            Long t0 = sentAt.remove(ackNum);
            if (t0 != null) {
                rttSamples.add(Math.max(1L, System.currentTimeMillis() - t0));
            }
        }

        // If the control packet's ACK was lost, retry it reliably before proceeding
        if (!ctrlAcked) {
            RdtUtils.sendReliablyStopAndWait(layer, ctrlPkt, Math.max(300, timeoutMs), RdtUtils.DEFAULT_MAX_CONTROL_RETRIES, new TransferStats());
        }

        double lossRate = 1.0 - ((double) rttSamples.size() / totalExpected);
        if (rttSamples.isEmpty()) {
            return new NetworkMetrics(100.0, 20.0, 1.0, 0);
        }

        double sum = 0;
        for (long rtt : rttSamples) {
            sum += rtt;
        }
        double avgRtt = sum / rttSamples.size();

        double varSum = 0;
        for (long rtt : rttSamples) {
            varSum += Math.pow(rtt - avgRtt, 2);
        }
        double jitter = Math.sqrt(varSum / rttSamples.size());

        return new NetworkMetrics(avgRtt, jitter, lossRate, rttSamples.size());
    }

    /**
     * Sends probeCount SYN probes and computes live NetworkMetrics.
     * Uses distinct negative sequence numbers per round so stale probes never collide.
     */
    public static NetworkMetrics probe(TransmissionLayer layer, int roundId, int probeCount, long perProbeTimeoutMs) throws Exception {
        int baseSeq = PROBE_BASE_SEQ - (roundId * 100);
        Map<Integer, Long> sentAt = new HashMap<>();
        List<Long> rttSamples = new ArrayList<>();

        for (int i = 0; i < probeCount; i++) {
            int seq = baseSeq - i;
            byte[] payload = (PROBE_PREFIX + i).getBytes(StandardCharsets.UTF_8);
            Packet probe = Packet.createSyn(seq, payload);
            sentAt.put(seq, System.currentTimeMillis());
            layer.send(probe);
            if (i < probeCount - 1) {
                Thread.sleep(3);
            }
        }

        long deadline = System.currentTimeMillis() + perProbeTimeoutMs;
        while (rttSamples.size() < probeCount) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            Packet resp = layer.receive(remaining);
            if (resp == null) {
                break;
            }
            if (!resp.isValid()) {
                continue;
            }
            if (resp.getType() == Packet.Type.ACK) {
                Long t0 = sentAt.remove(resp.getAckNum());
                if (t0 != null) {
                    rttSamples.add(Math.max(1L, System.currentTimeMillis() - t0));
                }
            }
        }

        double lossRate = 1.0 - ((double) rttSamples.size() / probeCount);
        if (rttSamples.isEmpty()) {
            // All probes lost; assume harsh network with conservative RTT estimate
            return new NetworkMetrics(100.0, 20.0, 1.0, 0);
        }

        double sum = 0;
        for (long rtt : rttSamples) {
            sum += rtt;
        }
        double avgRtt = sum / rttSamples.size();

        double varSum = 0;
        for (long rtt : rttSamples) {
            varSum += Math.pow(rtt - avgRtt, 2);
        }
        double jitter = Math.sqrt(varSum / rttSamples.size());

        return new NetworkMetrics(avgRtt, jitter, lossRate, rttSamples.size());
    }
}
