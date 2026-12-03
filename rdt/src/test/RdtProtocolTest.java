package test;

import core.*;
import transport.*;
import protocols.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

public class RdtProtocolTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=========================================================");
        System.out.println("          RDT PROTOCOL VERIFICATION & BENCHMARK          ");
        System.out.println("=========================================================");

        byte[] testData = generateTestPayload(50 * 1024); // 50 KB (~37 packets)
        String expectedHash = sha256Hex(testData);
        System.out.printf("Payload: %d bytes (%d packets max), SHA-256: %s%n",
                testData.length,
                (testData.length + Packet.MAX_PAYLOAD_SIZE - 1) / Packet.MAX_PAYLOAD_SIZE,
                expectedHash.substring(0, 16) + "...");

        // Scenario 1: Ideal channel
        runScenario("Scenario 1: Ideal Channel (0% loss, 0ms delay)",
                testData, expectedHash,
                NetworkConditions.ideal(), NetworkConditions.ideal(),
                8, 60);

        // Scenario 2a: Constant High Latency (30ms fixed one-way => ~60ms RTT, no reordering)
        runScenario("Scenario 2a: Constant High Latency (0% loss, 30ms fixed one-way delay)",
                testData, expectedHash,
                NetworkConditions.delayed(30, 30), NetworkConditions.delayed(30, 30),
                8, 120);

        // Scenario 2b: High Latency with Jitter (25-35ms one-way => packet reordering)
        runScenario("Scenario 2b: High Latency + Jitter (0% loss, 25-35ms one-way delay)",
                testData, expectedHash,
                NetworkConditions.delayed(25, 35), NetworkConditions.delayed(25, 35),
                8, 120);

        // Scenario 3a: Lossy + Corrupted + Duplicated + Delayed
        NetworkConditions harshForward = new NetworkConditions(0.10, 0.05, 0.05, 10, 25);
        NetworkConditions harshReverse = new NetworkConditions(0.10, 0.05, 0.05, 10, 25);
        runScenario("Scenario 3a: Harsh Symmetric Network (10% loss, 5% dup, 5% corrupt, 10-25ms)",
                testData, expectedHash,
                harshForward, harshReverse,
                8, 90);

        // Scenario 3b: Asymmetric Network (5% forward loss @30ms, 30% reverse ACK loss @80ms)
        NetworkConditions asymForward = new NetworkConditions(0.05, 0.0, 0.0, 30, 30);
        NetworkConditions asymReverse = new NetworkConditions(0.30, 0.0, 0.0, 80, 80);
        runScenario("Scenario 3b: Asymmetric / Bad Reverse Path (5% fwd @30ms, 30% rev loss @80ms)",
                testData, expectedHash,
                asymForward, asymReverse,
                8, 150);

        // Scenario 4: Edge cases (empty payload + multi-chunk sendData)
        testEdgeCases();

        System.out.println("\n=========================================================");
        System.out.println("          ALL RDT PROTOCOL TESTS PASSED!                 ");
        System.out.println("=========================================================");
    }

    private static void runScenario(
            String title,
            byte[] payload,
            String expectedHash,
            NetworkConditions forward,
            NetworkConditions reverse,
            int windowSize,
            long timeoutMs
    ) throws Exception {
        System.out.println("\n--- " + title + " ---");
        for (RdtProtocol protocol : RdtProtocol.values()) {
            TransferResult res = executeTransfer(protocol, payload, forward, reverse, windowSize, timeoutMs);
            boolean matches = expectedHash.equals(res.receivedHash) && Arrays.equals(payload, res.receivedData);
            assert matches : protocol + " integrity check failed!";

            System.out.printf("  %-18s | Time: %5d ms | Throughput: %7.2f KB/s | Orig: %3d | Retx: %3d | ErrTime: %4d ms | Integrity: PASS%n",
                    protocol.getDisplayName(),
                    res.senderStats.getDurationMs(),
                    res.senderStats.getThroughputKBps(),
                    res.senderStats.getOriginalPacketsSent(),
                    res.senderStats.getRetransmissions(),
                    res.senderStats.getErrorHandlingTimeMs());
        }
    }

    private static TransferResult executeTransfer(
            RdtProtocol protocol,
            byte[] payload,
            NetworkConditions forward,
            NetworkConditions reverse,
            int windowSize,
            long timeoutMs
    ) throws Exception {
        try (var pair = SimulatedTransmissionLayer.createConnectedPair(forward, reverse)) {
            RdtSender sender = createSender(protocol, pair.sender, windowSize, timeoutMs);
            RdtReceiver receiver = createReceiver(protocol, pair.receiver, windowSize);

            AtomicReference<byte[]> receivedRef = new AtomicReference<>();
            AtomicReference<Exception> receiverError = new AtomicReference<>();

            Thread receiverThread = new Thread(() -> {
                try {
                    receivedRef.set(receiver.receiveData());
                } catch (Exception e) {
                    receiverError.set(e);
                }
            });
            receiverThread.start();

            sender.sendData(payload);
            sender.finish();

            receiverThread.join(10000);
            if (receiverError.get() != null) {
                throw receiverError.get();
            }
            byte[] received = receivedRef.get();
            assert received != null : "Receiver returned null";
            return new TransferResult(received, sha256Hex(received), sender.getStats(), receiver.getStats());
        }
    }

    private static void testEdgeCases() throws Exception {
        System.out.println("\n--- Scenario 4: Edge Cases (Empty & Multi-Call Send) ---");
        NetworkConditions cond = NetworkConditions.realistic(0.05, 5, 15);
        for (RdtProtocol protocol : RdtProtocol.values()) {
            // Empty transfer
            TransferResult emptyRes = executeTransfer(protocol, new byte[0], cond, cond, 4, 60);
            assert emptyRes.receivedData.length == 0 : protocol + " empty transfer failed";

            // Multi-call sendData
            try (var pair = SimulatedTransmissionLayer.createConnectedPair(cond, cond)) {
                RdtSender sender = createSender(protocol, pair.sender, 4, 60);
                RdtReceiver receiver = createReceiver(protocol, pair.receiver, 4);

                AtomicReference<byte[]> receivedRef = new AtomicReference<>();
                Thread t = new Thread(() -> {
                    try {
                        receivedRef.set(receiver.receiveData());
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
                t.start();

                byte[] part1 = "First chunk of data. ".getBytes(StandardCharsets.UTF_8);
                byte[] part2 = "Second chunk of data!".getBytes(StandardCharsets.UTF_8);
                sender.sendData(part1);
                sender.sendData(part2);
                sender.finish();
                t.join(5000);

                String actual = new String(receivedRef.get(), StandardCharsets.UTF_8);
                assert "First chunk of data. Second chunk of data!".equals(actual) : protocol + " multi-chunk failed: " + actual;
            }
            System.out.printf("  %-18s | Empty + Multi-chunk: PASS%n", protocol.getDisplayName());
        }
    }

    private static RdtSender createSender(RdtProtocol protocol, TransmissionLayer layer, int windowSize, long timeoutMs) {
        return switch (protocol) {
            case STOP_AND_WAIT -> new StopAndWaitSender(layer, timeoutMs);
            case GO_BACK_N -> new GbnSender(layer, windowSize, timeoutMs);
            case SELECTIVE_REPEAT -> new SrSender(layer, windowSize, timeoutMs);
            case HYBRID_FEC_SR -> new FecSrSender(layer, windowSize, 4, timeoutMs);
            case NACK_BASED -> new NackSender(layer, timeoutMs);
            case RBUDP -> new RbudpSender(layer, timeoutMs);
            case TCP_LIKE -> new TcpLikeSender(layer, timeoutMs);
        };
    }

    private static RdtReceiver createReceiver(RdtProtocol protocol, TransmissionLayer layer, int windowSize) {
        return switch (protocol) {
            case STOP_AND_WAIT -> new StopAndWaitReceiver(layer);
            case GO_BACK_N -> new GbnReceiver(layer);
            case SELECTIVE_REPEAT -> new SrReceiver(layer, windowSize);
            case HYBRID_FEC_SR -> new FecSrReceiver(layer, windowSize);
            case NACK_BASED -> new NackReceiver(layer);
            case RBUDP -> new RbudpReceiver(layer);
            case TCP_LIKE -> new TcpLikeReceiver(layer);
        };
    }

    private static byte[] generateTestPayload(int size) {
        byte[] data = new byte[size];
        new Random(42).nextBytes(data);
        return data;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private record TransferResult(
            byte[] receivedData,
            String receivedHash,
            TransferStats senderStats,
            TransferStats receiverStats
    ) {}
}
