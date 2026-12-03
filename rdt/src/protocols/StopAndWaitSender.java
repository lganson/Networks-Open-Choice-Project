package protocols;

import core.*;
import transport.*;

import java.util.List;

/**
 * RDT 3.0 Stop-and-Wait Sender.
 * Sends one packet at a time and waits for its ACK before advancing.
 */
public class StopAndWaitSender implements RdtSender {
    private final TransmissionLayer layer;
    private final long timeoutMs;
    private final int maxRetries;
    private final TransferStats stats = new TransferStats();
    private int nextSeqNum = 0;

    public StopAndWaitSender(TransmissionLayer layer) {
        this(layer, 100, 100);
    }

    public StopAndWaitSender(TransmissionLayer layer, long timeoutMs) {
        this(layer, timeoutMs, 100);
    }

    public StopAndWaitSender(TransmissionLayer layer, long timeoutMs, int maxRetries) {
        this.layer = layer;
        this.timeoutMs = timeoutMs;
        this.maxRetries = maxRetries;
    }

    @Override
    public void sendData(byte[] data) throws Exception {
        if (stats.getStartTimeMs() == 0) {
            stats.start();
        }
        List<Packet> packets = RdtUtils.chunkData(data, nextSeqNum);
        for (Packet packet : packets) {
            RdtUtils.sendReliablyStopAndWait(layer, packet, timeoutMs, maxRetries, stats);
            stats.addBytesTransferred(packet.getPayload().length);
            nextSeqNum++;
        }
    }

    @Override
    public void finish() throws Exception {
        if (stats.getStartTimeMs() == 0) {
            stats.start();
        }
        Packet fin = Packet.createFin(nextSeqNum);
        RdtUtils.sendReliablyStopAndWait(layer, fin, timeoutMs, RdtUtils.DEFAULT_MAX_FIN_RETRIES, stats);
        nextSeqNum++;
        stats.finish();
    }

    @Override
    public TransferStats getStats() {
        return stats;
    }

    @Override
    public RdtProtocol getProtocol() {
        return RdtProtocol.STOP_AND_WAIT;
    }
}
