package test;

import adaptive.*;
import core.*;
import transport.*;

import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies that AdaptiveTransferReceiver + NetworkTransmissionLayer in continuous listener
 * mode cleanly recovers when a sender aborts/times out mid-segment or between segments,
 * and a new sender connects from a different ephemeral UDP port.
 */
public class UdpRecoveryTest {

    public static void main(String[] args) throws Exception {
        testRecoverMidSegmentNewPeer();
        testRecoverBetweenFileAndSegSeparateProbe();
        System.out.println("ALL UDP RECOVERY TESTS PASSED");
    }

    private static int findFreeUdpPort() throws Exception {
        try (DatagramSocket s = new DatagramSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void testRecoverMidSegmentNewPeer() throws Exception {
        int port = findFreeUdpPort();
        Path outDir = Files.createTempDirectory("udp-rec-mid-");
        Path payloadFile = Files.createTempFile("udp-rec-payload-", ".bin");
        byte[] data = new byte[512 * 1024];
        new Random(42).nextBytes(data);
        Files.write(payloadFile, data);

        AtomicReference<AdaptiveTransferReceiver.Result> resultRef = new AtomicReference<>();
        AtomicReference<Throwable> errRef = new AtomicReference<>();
        CountDownLatch doneLatch = new CountDownLatch(1);

        try (NetworkTransmissionLayer serverLayer = new NetworkTransmissionLayer(port)) {
            Thread serverThread = new Thread(() -> {
                try {
                    AdaptiveTransferReceiver receiver = new AdaptiveTransferReceiver(serverLayer, 40, false);
                    resultRef.set(receiver.receiveToDirectory(outDir));
                } catch (Throwable t) {
                    errRef.set(t);
                } finally {
                    doneLatch.countDown();
                }
            }, "test-server-mid");
            serverThread.setDaemon(true);
            serverThread.start();

            // Client 1: send FILE + SEG:0 + a couple of DATA packets, then abruptly close socket
            try (NetworkTransmissionLayer c1 = new NetworkTransmissionLayer(0, "127.0.0.1", port)) {
                RdtUtils.sendReliablyStopAndWait(
                        c1,
                        Packet.createSyn(-1000, "FILE:aborted.bin:524288:deadbeef".getBytes(StandardCharsets.UTF_8)),
                        300, 10, new TransferStats());
                RdtUtils.sendReliablyStopAndWait(
                        c1,
                        Packet.createSyn(-1001, "SEG:0:SELECTIVE_REPEAT:64:true".getBytes(StandardCharsets.UTF_8)),
                        300, 10, new TransferStats());
                c1.send(Packet.createData(0, new byte[1200], 0, 1200));
                c1.send(Packet.createData(1, new byte[1200], 0, 1200));
                Thread.sleep(50);
            }

            // Client 2: brand-new ephemeral port, CombinedProbe=true
            try (NetworkTransmissionLayer c2 = new NetworkTransmissionLayer(0, "127.0.0.1", port)) {
                OptimizationConfig cfg = OptimizationConfig.defaults();
                AdaptiveTransferSender sender = new AdaptiveTransferSender(
                        c2, 128 * 1024, RdtProtocol.SELECTIVE_REPEAT, cfg, false, System.out::println);
                AdaptiveTransferSender.Report report = sender.sendFile(payloadFile);
                assert doneLatch.await(15, TimeUnit.SECONDS) : "Receiver did not complete in time";
                if (errRef.get() != null) {
                    throw new AssertionError("Receiver threw error", errRef.get());
                }
                AdaptiveTransferReceiver.Result res = resultRef.get();
                assert res != null : "Receiver result was null";
                assert res.integrityPassed() : "SHA-256 mismatch after mid-segment recovery";
                assert res.totalBytes() == data.length : "Byte count mismatch: " + res.totalBytes();
                assert report.sha256Hex().equals(res.actualSha256()) : "Sender/receiver SHA mismatch";
            }
        } finally {
            Files.deleteIfExists(payloadFile);
        }
        System.out.println("[PASS] testRecoverMidSegmentNewPeer");
    }

    private static void testRecoverBetweenFileAndSegSeparateProbe() throws Exception {
        int port = findFreeUdpPort();
        Path outDir = Files.createTempDirectory("udp-rec-file-");
        Path payloadFile = Files.createTempFile("udp-rec-payload2-", ".bin");
        byte[] data = new byte[256 * 1024];
        new Random(99).nextBytes(data);
        Files.write(payloadFile, data);

        AtomicReference<AdaptiveTransferReceiver.Result> resultRef = new AtomicReference<>();
        AtomicReference<Throwable> errRef = new AtomicReference<>();
        CountDownLatch doneLatch = new CountDownLatch(1);

        try (NetworkTransmissionLayer serverLayer = new NetworkTransmissionLayer(port)) {
            Thread serverThread = new Thread(() -> {
                try {
                    AdaptiveTransferReceiver receiver = new AdaptiveTransferReceiver(serverLayer, 40, false);
                    resultRef.set(receiver.receiveToDirectory(outDir));
                } catch (Throwable t) {
                    errRef.set(t);
                } finally {
                    doneLatch.countDown();
                }
            }, "test-server-file");
            serverThread.setDaemon(true);
            serverThread.start();

            // Client 1: send ONLY FILE: (same seq=-1000) and abort before SEG:0
            try (NetworkTransmissionLayer c1 = new NetworkTransmissionLayer(0, "127.0.0.1", port)) {
                RdtUtils.sendReliablyStopAndWait(
                        c1,
                        Packet.createSyn(-1000, ("FILE:" + payloadFile.getFileName() + ":" + data.length + ":00").getBytes(StandardCharsets.UTF_8)),
                        300, 10, new TransferStats());
                Thread.sleep(50);
            }

            // Client 2: new ephemeral port, CombinedProbe=false (sends PROBE before FILE:)
            try (NetworkTransmissionLayer c2 = new NetworkTransmissionLayer(0, "127.0.0.1", port)) {
                OptimizationConfig cfg = new OptimizationConfig(true, true, false, true, true, true, true);
                AdaptiveTransferSender sender = new AdaptiveTransferSender(
                        c2, 128 * 1024, null, cfg, false, System.out::println);
                AdaptiveTransferSender.Report report = sender.sendFile(payloadFile);
                assert doneLatch.await(15, TimeUnit.SECONDS) : "Receiver did not complete in time";
                if (errRef.get() != null) {
                    throw new AssertionError("Receiver threw error", errRef.get());
                }
                AdaptiveTransferReceiver.Result res = resultRef.get();
                assert res != null : "Receiver result was null";
                assert res.integrityPassed() : "SHA-256 mismatch after pre-segment recovery";
                assert res.totalBytes() == data.length : "Byte count mismatch: " + res.totalBytes();
                assert report.sha256Hex().equals(res.actualSha256()) : "Sender/receiver SHA mismatch";
            }
        } finally {
            Files.deleteIfExists(payloadFile);
        }
        System.out.println("[PASS] testRecoverBetweenFileAndSegSeparateProbe");
    }
}
