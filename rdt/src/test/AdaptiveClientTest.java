package test;

import core.*;
import transport.*;
import adaptive.*;

import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * End-to-end test for AdaptiveTransferSender & AdaptiveTransferReceiver:
 * 1. Simulates shifting network conditions mid-transfer and verifies live protocol switching.
 * 2. Verifies real UDP loopback transfer via NetworkTransmissionLayer (same path used for Tailscale).
 */
public class AdaptiveClientTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=========================================================");
        System.out.println("       ADAPTIVE FILE TRANSFER CLIENT TEST SUITE          ");
        System.out.println("=========================================================");

        testSimulatedDynamicSwitching();
        testRealUdpLoopback();
        testTcpBaselineLoopback();

        System.out.println("\n=========================================================");
        System.out.println("         ALL ADAPTIVE CLIENT TESTS PASSED!               ");
        System.out.println("=========================================================");
    }

    private static void testSimulatedDynamicSwitching() throws Exception {
        System.out.println("\n--- Test 1: Dynamic Mid-Transfer Switching in Simulation ---");
        byte[] fileData = generatePayload(160 * 1024); // 5 segments of 32 KB

        // Start on a clean, low-latency link
        NetworkConditions phase1Clean = new NetworkConditions(0.0, 0.0, 0.0, 2, 2);
        try (var pair = SimulatedTransmissionLayer.createConnectedPair(phase1Clean, phase1Clean)) {
            ScheduledExecutorService conditionMutator = Executors.newSingleThreadScheduledExecutor();

            // Schedule mid-transfer network condition shifts
            conditionMutator.schedule(() -> {
                System.out.println("\n  >>> [EVENT] Degrading network to 7% loss, 25ms delay <<<");
                NetworkConditions moderateLoss = new NetworkConditions(0.07, 0.0, 0.0, 25, 25);
                pair.sender.setConditions(moderateLoss);
                pair.receiver.setConditions(moderateLoss);
            }, 80, TimeUnit.MILLISECONDS);

            conditionMutator.schedule(() -> {
                System.out.println("\n  >>> [EVENT] Degrading network to 20% loss, 20-40ms jitter <<<");
                NetworkConditions heavyLoss = new NetworkConditions(0.20, 0.02, 0.0, 20, 40);
                pair.sender.setConditions(heavyLoss);
                pair.receiver.setConditions(heavyLoss);
            }, 550, TimeUnit.MILLISECONDS);

            conditionMutator.schedule(() -> {
                System.out.println("\n  >>> [EVENT] Recovering network to clean 25ms ordered link <<<");
                NetworkConditions recovered = new NetworkConditions(0.0, 0.0, 0.0, 25, 25);
                pair.sender.setConditions(recovered);
                pair.receiver.setConditions(recovered);
            }, 1300, TimeUnit.MILLISECONDS);

            AdaptiveTransferSender sender = new AdaptiveTransferSender(pair.sender, 32 * 1024, null, true);
            AdaptiveTransferReceiver receiver = new AdaptiveTransferReceiver(pair.receiver, 60, true);

            AtomicReference<AdaptiveTransferReceiver.Result> resultRef = new AtomicReference<>();
            AtomicReference<Exception> errRef = new AtomicReference<>();
            Thread recvThread = new Thread(() -> {
                try {
                    resultRef.set(receiver.receive());
                } catch (Exception e) {
                    errRef.set(e);
                }
            });
            recvThread.start();

            AdaptiveTransferSender.Report report = sender.send("simulated_adaptive_test.bin", fileData);
            recvThread.join(15_000);
            conditionMutator.shutdownNow();

            if (errRef.get() != null) {
                throw errRef.get();
            }

            AdaptiveTransferReceiver.Result result = resultRef.get();
            assert result != null : "Receiver returned null";
            assert result.integrityPassed() : "SHA-256 check failed";
            assert Arrays.equals(fileData, result.data()) : "Byte payload mismatch";

            Set<RdtProtocol> distinctProtocols = new HashSet<>(result.segmentProtocols());
            System.out.println("\n  Protocols used across segments: " + result.segmentProtocols());
            System.out.printf("  Total time: %d ms | Overall throughput: %.2f KB/s | Integrity: PASS%n",
                    report.totalDurationMs(), report.overallThroughputKBps());

            assert distinctProtocols.size() >= 2 : "Expected adaptive client to switch protocols at least once, saw: " + distinctProtocols;
            System.out.println("  [PASS] Adaptive client switched protocols dynamically with 100% file integrity!");
        }
    }

    private static void testRealUdpLoopback() throws Exception {
        System.out.println("\n--- Test 2: Real UDP Loopback Transfer (NetworkTransmissionLayer) ---");
        byte[] fileData = generatePayload(96 * 1024); // 3 segments of 32 KB
        int serverPort = 19876;

        try (NetworkTransmissionLayer serverLayer = new NetworkTransmissionLayer(serverPort);
             NetworkTransmissionLayer clientLayer = new NetworkTransmissionLayer(0, "127.0.0.1", serverPort)) {

            AdaptiveTransferReceiver receiver = new AdaptiveTransferReceiver(serverLayer, 80, true);
            AdaptiveTransferSender sender = new AdaptiveTransferSender(clientLayer, 32 * 1024, null, true);

            long[] lastSenderProgress = {-1};
            long[] lastReceiverProgress = {-1};
            sender.setProgressListener((done, total, proto) -> lastSenderProgress[0] = done);
            receiver.setProgressListener((done, total, proto) -> lastReceiverProgress[0] = done);

            AtomicReference<AdaptiveTransferReceiver.Result> resultRef = new AtomicReference<>();
            AtomicReference<Exception> errRef = new AtomicReference<>();
            Thread serverThread = new Thread(() -> {
                try {
                    resultRef.set(receiver.receive());
                } catch (Exception e) {
                    errRef.set(e);
                }
            });
            serverThread.start();

            AdaptiveTransferSender.Report report = sender.send("udp_loopback_test.bin", fileData);
            serverThread.join(10_000);

            if (errRef.get() != null) {
                throw errRef.get();
            }

            AdaptiveTransferReceiver.Result result = resultRef.get();
            assert result != null : "UDP receiver returned null";
            assert result.integrityPassed() : "UDP SHA-256 check failed";
            assert Arrays.equals(fileData, result.data()) : "UDP payload mismatch";
            assert sha256Hex(fileData).equals(report.sha256Hex());
            assert lastSenderProgress[0] == fileData.length : "Sender progress did not reach 100%: " + lastSenderProgress[0];
            assert lastReceiverProgress[0] == fileData.length : "Receiver progress did not reach 100%: " + lastReceiverProgress[0];

            System.out.printf("  UDP Loopback Complete: %d bytes in %d ms (%.2f KB/s) | Protocols: %s | Integrity: PASS%n",
                    report.totalBytes(), report.totalDurationMs(), report.overallThroughputKBps(),
                    result.segmentProtocols());
            System.out.println("  [PASS] Real UDP transfer succeeded!");
        }
    }

    private static void testTcpBaselineLoopback() throws Exception {
        System.out.println("\n--- Test 3: OS TCP Baseline Loopback (TcpBaselineTransfer) ---");
        Path tempDir = Files.createTempDirectory("rdt_tcp_test");
        Path srcFile = tempDir.resolve("tcp_sample.bin");
        Path outDir = tempDir.resolve("out");
        byte[] data = generatePayload(128 * 1024);
        Files.write(srcFile, data);

        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            AtomicReference<TcpBaselineTransfer.Result> recvRef = new AtomicReference<>();
            AtomicReference<Exception> errRef = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try {
                    Socket sock = server.accept();
                    recvRef.set(TcpBaselineTransfer.receiveSingle(sock, outDir, null, null));
                } catch (Exception e) {
                    errRef.set(e);
                }
            });
            t.start();

            TcpBaselineTransfer.Result sendRes = TcpBaselineTransfer.sendFile("127.0.0.1", port, srcFile, null, null);
            t.join(5000);
            if (errRef.get() != null) {
                throw errRef.get();
            }

            TcpBaselineTransfer.Result recvRes = recvRef.get();
            assert recvRes != null && recvRes.integrityPassed() : "TCP receive integrity failed";
            assert sendRes.integrityPassed() : "TCP send ACK failed";
            assert Arrays.equals(data, Files.readAllBytes(recvRes.savedFile())) : "TCP file bytes mismatch";
            System.out.printf("  TCP Loopback Complete: %d bytes in %d ms (%.2f KB/s) | Integrity: PASS%n",
                    sendRes.totalBytes(), sendRes.durationMs(), sendRes.throughputKBps());
            System.out.println("  [PASS] TCP baseline transfer succeeded!");
        } finally {
            Files.walk(tempDir)
                    .sorted((a, b) -> b.compareTo(a))
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
        }
    }

    private static byte[] generatePayload(int size) {
        byte[] data = new byte[size];
        new Random(999).nextBytes(data);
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
}
