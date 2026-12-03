package test;

import core.*;
import transport.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class SimulationTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=================================================");
        System.out.println("     SIMULATED TRANSMISSION LAYER TEST SUITE     ");
        System.out.println("=================================================");

        testDelayDistribution(100, 50, 100);
        testSemiLossyChannel(250, 0.20); // 20% loss
        testDynamicDegradationOverTime();
        testCorruptionAndDuplication(150, 0.15, 0.10); // 15% corrupt, 10% dup

        System.out.println("\n=================================================");
        System.out.println("       ALL VALIDATION TESTS COMPLETED            ");
        System.out.println("=================================================");
    }

    /**
     * Test 1: Multi-sample delay validation.
     * Samples 100 packets over a 50-100ms delay channel and computes min, max, average, and std-dev.
     */
    private static void testDelayDistribution(int sampleCount, long minDelayMs, long maxDelayMs) throws Exception {
        System.out.printf("\n--- Test 1: Delay Distribution (%d packets, expected range: %d-%d ms) ---%n",
                sampleCount, minDelayMs, maxDelayMs);

        NetworkConditions delayedCond = NetworkConditions.delayed(minDelayMs, maxDelayMs);
        try (var pair = SimulatedTransmissionLayer.createConnectedPair(delayedCond, NetworkConditions.ideal())) {
            Map<Integer, Long> sendTimestamps = new ConcurrentHashMap<>();
            List<Long> latencies = new ArrayList<>();

            // Thread to receive packets and measure latency
            Thread receiverThread = new Thread(() -> {
                try {
                    while (latencies.size() < sampleCount) {
                        Packet p = pair.receiver.receive(1000);
                        if (p == null) break; // Timeout
                        long receiveTime = System.currentTimeMillis();
                        Long sendTime = sendTimestamps.get(p.getSeqNum());
                        if (sendTime != null) {
                            latencies.add(receiveTime - sendTime);
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
            receiverThread.start();

            // Sender sends sampleCount packets spaced slightly apart
            for (int i = 0; i < sampleCount; i++) {
                sendTimestamps.put(i, System.currentTimeMillis());
                pair.sender.send(Packet.createData(i, ("Sample-" + i).getBytes(), 0, ("Sample-" + i).length()));
                Thread.sleep(5); // small 5ms pacing between sends
            }

            receiverThread.join(maxDelayMs + 2000);

            // Compute statistics
            double sum = 0;
            long min = Long.MAX_VALUE;
            long max = Long.MIN_VALUE;
            for (long lat : latencies) {
                sum += lat;
                if (lat < min) min = lat;
                if (lat > max) max = lat;
            }
            double avg = sum / latencies.size();

            double varianceSum = 0;
            for (long lat : latencies) {
                varianceSum += Math.pow(lat - avg, 2);
            }
            double stdDev = Math.sqrt(varianceSum / latencies.size());

            System.out.printf("  Packets Received: %d / %d%n", latencies.size(), sampleCount);
            System.out.printf("  Min Latency:      %d ms%n", min);
            System.out.printf("  Max Latency:      %d ms%n", max);
            System.out.printf("  Average Latency:  %.2f ms (Expected around ~%.1f ms)%n", avg, (minDelayMs + maxDelayMs) / 2.0);
            System.out.printf("  Std Deviation:    %.2f ms%n", stdDev);

            assert latencies.size() == sampleCount : "All packets should be delivered on a delay-only channel";
            assert avg >= minDelayMs && avg <= maxDelayMs + 10 : "Average latency out of expected range";
            System.out.println("  [PASS] Delay distribution aligns with configured parameters.");
        }
    }

    /**
     * Test 2: Semi-lossy channel validation.
     * Sends packets across a channel with configured loss rate and checks statistical confidence.
     */
    private static void testSemiLossyChannel(int totalPackets, double lossRate) throws Exception {
        System.out.printf("\n--- Test 2: Semi-Lossy Channel (%d packets at %.1f%% target loss) ---%n",
                totalPackets, lossRate * 100);

        NetworkConditions lossyCond = NetworkConditions.lossy(lossRate);
        try (var pair = SimulatedTransmissionLayer.createConnectedPair(lossyCond, NetworkConditions.ideal())) {
            int receivedCount = 0;

            for (int i = 0; i < totalPackets; i++) {
                pair.sender.send(Packet.createData(i, ("Pkt-" + i).getBytes(), 0, ("Pkt-" + i).length()));
            }

            // Drain receiver queue
            while (true) {
                Packet p = pair.receiver.receive(100);
                if (p == null) break;
                receivedCount++;
            }

            long droppedCount = pair.sender.getStats().getPacketsDropped();
            double empiricalLossRate = (double) droppedCount / totalPackets;

            System.out.printf("  Total Sent:       %d%n", totalPackets);
            System.out.printf("  Delivered:        %d%n", receivedCount);
            System.out.printf("  Dropped:          %d%n", droppedCount);
            System.out.printf("  Observed Loss:    %.2f%% (Target: %.2f%%)%n", empiricalLossRate * 100, lossRate * 100);

            // Margin check (within 6% for 250 packets)
            double margin = 0.06;
            boolean withinRange = Math.abs(empiricalLossRate - lossRate) <= margin;
            System.out.printf("  Within Confidence Margin (±%.1f%%): %b%n", margin * 100, withinRange);
            assert withinRange : "Empirical loss rate too far from target";
            System.out.println("  [PASS] Semi-lossy channel matches target drop probability.");
        }
    }

    /**
     * Test 3: Connection degradation over time.
     * Simulates a connection that starts fast (Phase 1) and slows down/degrades mid-stream (Phase 2).
     */
    private static void testDynamicDegradationOverTime() throws Exception {
        System.out.println("\n--- Test 3: Dynamic Network Degradation Over Time ---");

        NetworkConditions phase1Good = new NetworkConditions(0.0, 0.0, 0.0, 10, 20); // 10-20ms, 0% loss
        NetworkConditions phase2Degraded = new NetworkConditions(0.20, 0.0, 0.0, 80, 150); // 80-150ms, 20% loss

        try (var pair = SimulatedTransmissionLayer.createConnectedPair(phase1Good, NetworkConditions.ideal())) {
            int packetsPerPhase = 40;
            Map<Integer, Long> sendTimestamps = new ConcurrentHashMap<>();
            List<Long> phase1Latencies = new ArrayList<>();
            List<Long> phase2Latencies = new ArrayList<>();
            int phase2Drops = 0;

            Thread receiverThread = new Thread(() -> {
                try {
                    while (true) {
                        Packet p = pair.receiver.receive(400);
                        if (p == null) break; // done
                        long receiveTime = System.currentTimeMillis();
                        int seq = p.getSeqNum();
                        Long sent = sendTimestamps.get(seq);
                        if (sent != null) {
                            long lat = receiveTime - sent;
                            if (seq < packetsPerPhase) {
                                phase1Latencies.add(lat);
                            } else {
                                phase2Latencies.add(lat);
                            }
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
            receiverThread.start();

            // Phase 1: High quality connection
            System.out.println("  [Phase 1] Sending 40 packets on Good Connection (10-20ms, 0% loss)...");
            for (int i = 0; i < packetsPerPhase; i++) {
                sendTimestamps.put(i, System.currentTimeMillis());
                pair.sender.send(Packet.createData(i, ("P1-" + i).getBytes(), 0, 4));
                Thread.sleep(10);
            }

            // Dynamically degrade the channel mid-stream
            Thread.sleep(100);
            System.out.println("  ==> [NETWORK DEGRADATION EVENT TRIGGERED] Setting channel to (80-150ms, 20% loss) <==");
            pair.sender.setConditions(phase2Degraded);

            // Phase 2: Degraded connection
            System.out.println("  [Phase 2] Sending 40 packets on Degraded Connection (80-150ms, 20% loss)...");
            for (int i = packetsPerPhase; i < packetsPerPhase * 2; i++) {
                sendTimestamps.put(i, System.currentTimeMillis());
                pair.sender.send(Packet.createData(i, ("P2-" + i).getBytes(), 0, 4));
                Thread.sleep(10);
            }

            receiverThread.join(2500);

            double p1Avg = phase1Latencies.stream().mapToLong(Long::valueOf).average().orElse(0);
            double p2Avg = phase2Latencies.stream().mapToLong(Long::valueOf).average().orElse(0);

            System.out.println("  --- Comparison Results ---");
            System.out.printf("  Phase 1 (Good):     Delivered = %d/%d, Avg Latency = %.2f ms%n",
                    phase1Latencies.size(), packetsPerPhase, p1Avg);
            System.out.printf("  Phase 2 (Degraded): Delivered = %d/%d, Avg Latency = %.2f ms%n",
                    phase2Latencies.size(), packetsPerPhase, p2Avg);

            assert p2Avg > p1Avg * 3 : "Phase 2 latency should be noticeably higher than Phase 1";
            assert phase2Latencies.size() < packetsPerPhase : "Phase 2 should exhibit dropped packets";
            System.out.println("  [PASS] Mid-stream degradation accurately reflected in delivery time and packet loss.");
        }
    }

    /**
     * Test 4: Corruption and Duplication statistical check.
     */
    private static void testCorruptionAndDuplication(int totalPackets, double corruptRate, double dupRate) throws Exception {
        System.out.printf("\n--- Test 4: Corruption & Duplication (%d packets, %.1f%% corrupt, %.1f%% dup) ---%n",
                totalPackets, corruptRate * 100, dupRate * 100);

        NetworkConditions cond = new NetworkConditions(0.0, dupRate, corruptRate, 0, 5);
        try (var pair = SimulatedTransmissionLayer.createConnectedPair(cond, NetworkConditions.ideal())) {
            for (int i = 0; i < totalPackets; i++) {
                pair.sender.send(Packet.createData(i, ("Data-" + i).getBytes(), 0, 6));
            }

            int receivedTotal = 0;
            int corruptCount = 0;

            while (true) {
                Packet p = pair.receiver.receive(100);
                if (p == null) break;
                receivedTotal++;
                if (!p.isValid()) {
                    corruptCount++;
                }
            }

            long statsCorrupt = pair.sender.getStats().getPacketsCorrupted();
            long statsDup = pair.sender.getStats().getPacketsDuplicated();

            System.out.printf("  Total Sent:          %d%n", totalPackets);
            System.out.printf("  Total Received:      %d (Expected > %d due to duplicates)%n", receivedTotal, totalPackets);
            System.out.printf("  Detected Corrupted:  %d (Sender recorded: %d)%n", corruptCount, statsCorrupt);
            System.out.printf("  Sender Duplicates:   %d%n", statsDup);

            assert corruptCount > 0 : "Should have detected corrupt packets";
            assert receivedTotal >= totalPackets : "Duplicates should increase total packets delivered";
            System.out.println("  [PASS] Corruption and duplication simulated and detected successfully.");
        }
    }
}
