package adaptive;

import core.*;
import transport.*;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Adaptive file/data transfer receiver that responds to network probes,
 * switches RDT receivers dynamically per segment, streams received bytes
 * directly to disk when saving to a directory, and verifies SHA-256 integrity.
 */
public class AdaptiveTransferReceiver {

    public record Result(
            String fileName,
            byte[] data,
            long totalBytes,
            long durationMs,
            double throughputKBps,
            Path savedFile,
            String expectedSha256,
            String actualSha256,
            boolean integrityPassed,
            List<RdtProtocol> segmentProtocols
    ) {}

    private final ControlAwareLayer controlLayer;
    private final long segmentLingerMs;
    private final boolean verbose;
    private final Consumer<String> logger;
    private volatile TransferProgressListener progressListener;

    private volatile long completedSegmentBytes = 0;
    private volatile long expectedTotalBytes = 0;
    private volatile TransferStats activeSegmentStats = null;
    private volatile RdtProtocol activeProtocol = null;

    public AdaptiveTransferReceiver(TransmissionLayer layer) {
        this(layer, 60, true, System.out::println);
    }

    public AdaptiveTransferReceiver(TransmissionLayer layer, long segmentLingerMs, boolean verbose) {
        this(layer, segmentLingerMs, verbose, System.out::println);
    }

    public AdaptiveTransferReceiver(TransmissionLayer layer, long segmentLingerMs, boolean verbose, Consumer<String> logger) {
        this.controlLayer = new ControlAwareLayer(layer);
        this.segmentLingerMs = segmentLingerMs;
        this.verbose = verbose;
        this.logger = logger != null ? logger : System.out::println;
    }

    public void setProgressListener(TransferProgressListener progressListener) {
        this.progressListener = progressListener;
    }

    private void log(String msg) {
        if (verbose) {
            logger.accept(msg);
        }
    }

    private void emitProgress(long bytesDone, long total, RdtProtocol protocol) {
        TransferProgressListener listener = this.progressListener;
        if (listener != null) {
            listener.onProgress(bytesDone, total, protocol);
        }
    }

    /**
     * Receives transfer into memory (suitable for tests and small payloads).
     */
    public Result receive() throws Exception {
        return receiveInternal(null);
    }

    /**
     * Streams received segments directly to disk inside outputDir (constant memory for large files).
     */
    public Result receiveToDirectory(Path outputDir) throws Exception {
        Files.createDirectories(outputDir);
        return receiveInternal(outputDir);
    }

    private Result receiveInternal(Path outputDir) throws Exception {
        String fileName = "received_file";
        String expectedSha256 = "";
        Path savedFile = null;
        OutputStream fileOut = null;
        ByteArrayOutputStream memoryOut = (outputDir == null) ? new ByteArrayOutputStream() : null;
        MessageDigest shaDigest = MessageDigest.getInstance("SHA-256");

        List<RdtProtocol> protocolsUsed = new ArrayList<>();
        Set<Integer> handledCtrlSeqs = new HashSet<>();
        RdtProtocol lastProtocol = null;
        String activeFileCmd = null;
        long transferStartMs = 0L;

        completedSegmentBytes = 0;
        expectedTotalBytes = 0;
        activeSegmentStats = null;
        activeProtocol = null;

        ScheduledExecutorService progressTicker = null;
        if (progressListener != null) {
            progressTicker = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "receiver-progress-ticker");
                t.setDaemon(true);
                return t;
            });
            progressTicker.scheduleAtFixedRate(() -> {
                long total = expectedTotalBytes;
                if (total <= 0) {
                    return;
                }
                TransferStats st = activeSegmentStats;
                long inSeg = st != null ? st.getTotalBytesTransferred() : 0;
                long done = Math.min(total, completedSegmentBytes + inSeg);
                emitProgress(done, total, activeProtocol);
            }, 100, 100, TimeUnit.MILLISECONDS);
        }

        try {
            while (true) {
                controlLayer.setInSegment(false);
                Packet pkt = controlLayer.receive(0);
                if (pkt == null) {
                    break;
                }
                if (!pkt.isValid()) {
                    continue;
                }

                // Echo any live network probe immediately (replying to the probe's actual sender)
                if (NetworkProber.isProbePacket(pkt)) {
                    controlLayer.replyToLastSender(Packet.createAck(pkt.getSeqNum()));
                    continue;
                }

                // Ignore late FIN packets from an already-completed segment
                if (pkt.getType() == Packet.Type.FIN && pkt.getSeqNum() >= 0) {
                    int ackNum = (lastProtocol == RdtProtocol.TCP_LIKE) ? pkt.getSeqNum() + 1 : pkt.getSeqNum();
                    controlLayer.send(Packet.createAck(ackNum));
                    continue;
                }

                if (pkt.getType() != Packet.Type.SYN) {
                    continue;
                }

                int ctrlSeq = pkt.getSeqNum();
                String cmd = new String(pkt.getPayload(), StandardCharsets.UTF_8);
                boolean isFileCmd = cmd.startsWith("FILE:");
                boolean isNewTransferAfterAbort = isFileCmd && (
                        !protocolsUsed.isEmpty()
                        || (activeFileCmd != null && (!activeFileCmd.equals(cmd) || controlLayer.isLastPacketFromDifferentPeer()))
                );

                if (isFileCmd && (isNewTransferAfterAbort || activeFileCmd == null)) {
                    controlLayer.adoptLastPeer();
                }

                controlLayer.send(Packet.createAck(ctrlSeq));

                // Duplicate control SYN (e.g., previous ACK was dropped): already handled
                if (!isNewTransferAfterAbort && !handledCtrlSeqs.add(ctrlSeq)) {
                    continue;
                }

                if (isNewTransferAfterAbort) {
                    log("[AdaptiveReceiver] Previous transfer aborted between segments; resetting for new transfer.");
                    if (fileOut != null) {
                        try {
                            fileOut.close();
                        } catch (Exception ignored) {
                        }
                        fileOut = null;
                    }
                    if (memoryOut != null) {
                        memoryOut.reset();
                    }
                    shaDigest.reset();
                    handledCtrlSeqs.clear();
                    handledCtrlSeqs.add(ctrlSeq);
                    protocolsUsed.clear();
                    completedSegmentBytes = 0;
                    savedFile = null;
                    lastProtocol = null;
                    activeProtocol = null;
                    activeFileCmd = null;
                }

                if (isFileCmd) {
                    activeFileCmd = cmd;
                    transferStartMs = System.currentTimeMillis();
                    String[] parts = cmd.split(":", 4);
                    fileName = parts[1];
                    expectedTotalBytes = parts.length >= 3 ? Long.parseLong(parts[2]) : 0;
                    expectedSha256 = parts.length >= 4 ? parts[3] : "";
                    if (outputDir != null && fileOut == null) {
                        Path safeName = Paths.get(fileName).getFileName();
                        savedFile = outputDir.resolve(safeName);
                        fileOut = new BufferedOutputStream(Files.newOutputStream(savedFile), 256 * 1024);
                    }
                    log(String.format("[AdaptiveReceiver] Incoming transfer '%s' (%s)",
                            fileName, RdtUtils.formatBytes(expectedTotalBytes)));
                    emitProgress(0, expectedTotalBytes, null);
                } else if (cmd.startsWith("SEG:")) {
                    String[] parts = cmd.split(":", 5);
                    int segIdx = Integer.parseInt(parts[1]);
                    RdtProtocol protocol = RdtProtocol.valueOf(parts[2]);
                    int windowSize = Integer.parseInt(parts[3]);
                    boolean enableSackBatching = parts.length >= 5 ? Boolean.parseBoolean(parts[4]) : true;
                    lastProtocol = protocol;
                    protocolsUsed.add(protocol);

                    if (segIdx % 10 == 0 || expectedTotalBytes <= 1024 * 1024) {
                        log(String.format("[AdaptiveReceiver] Segment %d using %s (win=%d)",
                                segIdx, protocol, windowSize));
                    }

                    controlLayer.setActiveCtrlSeq(ctrlSeq);
                    controlLayer.setInSegment(true);
                    RdtReceiver receiver = RdtFactory.createReceiver(protocol, controlLayer, windowSize, segmentLingerMs, enableSackBatching);
                    activeProtocol = protocol;
                    activeSegmentStats = receiver.getStats();
                    byte[] segmentBytes;
                    try {
                        segmentBytes = receiver.receiveData();
                    } catch (NewTransferInterruptException abortEx) {
                        activeSegmentStats = null;
                        controlLayer.setInSegment(false);
                        log("[AdaptiveReceiver] Previous transfer aborted mid-segment; resetting for new transfer.");
                        if (fileOut != null) {
                            try {
                                fileOut.close();
                            } catch (Exception ignored) {
                            }
                            fileOut = null;
                        }
                        if (memoryOut != null) {
                            memoryOut.reset();
                        }
                        shaDigest.reset();
                        handledCtrlSeqs.clear();
                        protocolsUsed.clear();
                        completedSegmentBytes = 0;
                        expectedTotalBytes = 0;
                        expectedSha256 = "";
                        fileName = "received.bin";
                        savedFile = null;
                        lastProtocol = null;
                        activeProtocol = null;
                        activeFileCmd = null;
                        continue;
                    }
                    activeSegmentStats = null;
                    controlLayer.setInSegment(false);

                    shaDigest.update(segmentBytes);
                    if (fileOut != null) {
                        fileOut.write(segmentBytes);
                    } else if (memoryOut != null) {
                        memoryOut.writeBytes(segmentBytes);
                    }
                    completedSegmentBytes += segmentBytes.length;
                    emitProgress(completedSegmentBytes, Math.max(expectedTotalBytes, completedSegmentBytes), protocol);
                } else if (cmd.startsWith("DONE:")) {
                    emitProgress(completedSegmentBytes, Math.max(expectedTotalBytes, completedSegmentBytes), activeProtocol);
                    // Linger briefly in case the final DONE-ACK was dropped
                    long lingerEnd = System.currentTimeMillis() + Math.max(100, segmentLingerMs);
                    while (true) {
                        long rem = lingerEnd - System.currentTimeMillis();
                        if (rem <= 0) break;
                        Packet extra = controlLayer.receive(rem);
                        if (extra == null) break;
                        if (extra.isValid() && extra.getType() == Packet.Type.SYN) {
                            controlLayer.send(Packet.createAck(extra.getSeqNum()));
                        }
                    }
                    break;
                }
            }

            if (fileOut != null) {
                fileOut.flush();
            }

            byte[] data = (memoryOut != null) ? memoryOut.toByteArray() : new byte[0];
            String actualSha256 = digestToHex(shaDigest.digest());
            boolean ok = expectedSha256.isEmpty() || expectedSha256.equals(actualSha256);
            long durationMs = transferStartMs > 0 ? Math.max(1, System.currentTimeMillis() - transferStartMs) : 0;
            double throughputKBps = durationMs > 0 ? (completedSegmentBytes / 1024.0) / (durationMs / 1000.0) : 0.0;

            return new Result(fileName, data, completedSegmentBytes, durationMs, throughputKBps,
                    savedFile, expectedSha256, actualSha256, ok, protocolsUsed);
        } finally {
            activeSegmentStats = null;
            if (fileOut != null) {
                try {
                    fileOut.close();
                } catch (Exception ignored) {
                }
            }
            if (progressTicker != null) {
                progressTicker.shutdownNow();
            }
        }
    }

    private static String digestToHex(byte[] hash) {
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /**
     * TransmissionLayer wrapper used during a segment's RdtReceiver execution so that
     * duplicate control SYNs or live probes are answered automatically without stalling.
     */
    private static class ControlAwareLayer implements TransmissionLayer {
        private final TransmissionLayer delegate;
        private boolean inSegment = false;
        private int activeCtrlSeq = 0;
        private Packet deferredControlPacket = null;

        ControlAwareLayer(TransmissionLayer delegate) {
            this.delegate = delegate;
        }

        void setInSegment(boolean inSegment) {
            this.inSegment = inSegment;
        }

        void setActiveCtrlSeq(int activeCtrlSeq) {
            this.activeCtrlSeq = activeCtrlSeq;
        }

        @Override
        public void adoptLastPeer() {
            delegate.adoptLastPeer();
        }

        @Override
        public boolean isLastPacketFromDifferentPeer() {
            return delegate.isLastPacketFromDifferentPeer();
        }

        @Override
        public void replyToLastSender(Packet packet) throws Exception {
            delegate.replyToLastSender(packet);
        }

        @Override
        public void send(Packet packet) throws Exception {
            delegate.send(packet);
        }

        @Override
        public Packet receive(long timeoutMs) throws Exception {
            if (!inSegment) {
                if (deferredControlPacket != null) {
                    Packet p = deferredControlPacket;
                    deferredControlPacket = null;
                    return p;
                }
                return delegate.receive(timeoutMs);
            }

            long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : 0;
            while (true) {
                long wait = 0;
                if (timeoutMs > 0) {
                    wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) {
                        return null;
                    }
                }

                Packet pkt = delegate.receive(wait);
                if (pkt == null) {
                    return null;
                }

                if (pkt.isValid() && pkt.getType() == Packet.Type.SYN && pkt.getSeqNum() < 0) {
                    if (NetworkProber.isProbePacket(pkt)) {
                        delegate.replyToLastSender(Packet.createAck(pkt.getSeqNum()));
                        continue;
                    }
                    if (pkt.getSeqNum() == activeCtrlSeq) {
                        delegate.send(Packet.createAck(activeCtrlSeq));
                        continue;
                    }
                    String ctrlPayload = new String(pkt.getPayload(), StandardCharsets.UTF_8);
                    if (ctrlPayload.startsWith("FILE:")) {
                        delegate.adoptLastPeer();
                        deferredControlPacket = pkt;
                        throw new NewTransferInterruptException();
                    }
                    if (pkt.getSeqNum() < activeCtrlSeq) {
                        // Next control command arrived while receiver was finishing FIN linger
                        deferredControlPacket = pkt;
                        return null;
                    }
                }
                return pkt;
            }
        }

        @Override
        public Packet pollNow() throws Exception {
            return receive(1);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    private static final class NewTransferInterruptException extends RuntimeException {
    }
}
