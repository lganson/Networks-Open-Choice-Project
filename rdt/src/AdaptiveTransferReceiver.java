import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Adaptive file/data transfer receiver that responds to network probes,
 * accepts dynamic per-segment protocol switches from AdaptiveTransferSender,
 * reassembles the file, and verifies SHA-256 integrity.
 */
public class AdaptiveTransferReceiver {

    public record Result(
            String fileName,
            byte[] data,
            String expectedSha256,
            String actualSha256,
            boolean integrityPassed,
            List<RdtProtocol> segmentProtocols
    ) {}

    private final ControlAwareLayer controlLayer;
    private final long segmentLingerMs;
    private final boolean verbose;
    private final Consumer<String> logger;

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

    private void log(String msg) {
        if (verbose) {
            logger.accept(msg);
        }
    }

    public Result receive() throws Exception {
        String fileName = "received_file";
        String expectedSha256 = "";
        ByteArrayOutputStream assembled = new ByteArrayOutputStream();
        List<RdtProtocol> protocolsUsed = new ArrayList<>();
        Set<Integer> handledCtrlSeqs = new HashSet<>();
        RdtProtocol lastProtocol = null;

        while (true) {
            controlLayer.setInSegment(false);
            Packet pkt = controlLayer.receive(0);
            if (pkt == null) {
                break;
            }
            if (!pkt.isValid()) {
                continue;
            }

            // Echo any live network probe immediately
            if (NetworkProber.isProbePacket(pkt)) {
                controlLayer.send(Packet.createAck(pkt.getSeqNum()));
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
            controlLayer.send(Packet.createAck(ctrlSeq));

            // Duplicate control SYN (e.g., previous ACK was dropped): already handled
            if (!handledCtrlSeqs.add(ctrlSeq)) {
                continue;
            }

            String cmd = new String(pkt.getPayload(), StandardCharsets.UTF_8);
            if (cmd.startsWith("FILE:")) {
                String[] parts = cmd.split(":", 4);
                fileName = parts[1];
                expectedSha256 = parts.length >= 4 ? parts[3] : "";
                log(String.format("[AdaptiveReceiver] Incoming transfer '%s' (%s bytes)",
                        fileName, parts.length >= 3 ? parts[2] : "?"));
            } else if (cmd.startsWith("SEG:")) {
                String[] parts = cmd.split(":", 4);
                int segIdx = Integer.parseInt(parts[1]);
                RdtProtocol protocol = RdtProtocol.valueOf(parts[2]);
                int windowSize = Integer.parseInt(parts[3]);
                lastProtocol = protocol;
                protocolsUsed.add(protocol);

                log(String.format("[AdaptiveReceiver] Segment %d using %s (win=%d)",
                        segIdx, protocol, windowSize));

                controlLayer.setActiveCtrlSeq(ctrlSeq);
                controlLayer.setInSegment(true);
                RdtReceiver receiver = RdtFactory.createReceiver(protocol, controlLayer, windowSize, segmentLingerMs);
                byte[] segmentBytes = receiver.receiveData();
                controlLayer.setInSegment(false);

                assembled.writeBytes(segmentBytes);
            } else if (cmd.startsWith("DONE:")) {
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

        byte[] data = assembled.toByteArray();
        String actualSha256 = sha256Hex(data);
        boolean ok = expectedSha256.isEmpty() || expectedSha256.equals(actualSha256);

        return new Result(fileName, data, expectedSha256, actualSha256, ok, protocolsUsed);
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
                        delegate.send(Packet.createAck(pkt.getSeqNum()));
                        continue;
                    }
                    if (pkt.getSeqNum() == activeCtrlSeq) {
                        delegate.send(Packet.createAck(activeCtrlSeq));
                        continue;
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
        public void close() {
            delegate.close();
        }
    }
}
