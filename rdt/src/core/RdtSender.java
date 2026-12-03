package core;

import transport.*;

public interface RdtSender {
    /**
     * Reliably transmits the given data over the underlying TransmissionLayer.
     * Implementations chunk data into Packet.MAX_PAYLOAD_SIZE segments and handle
     * acknowledgments, timeouts, and retransmissions according to their protocol.
     *
     * @param data the raw payload bytes to send.
     * @throws Exception if an unrecoverable transmission error occurs.
     */
    void sendData(byte[] data) throws Exception;

    /**
     * Signals the end of the transfer (e.g., via FIN handshake) and ensures
     * all in-flight data has been acknowledged before returning.
     *
     * @throws Exception if an unrecoverable transmission error occurs.
     */
    void finish() throws Exception;

    /**
     * Returns transfer metrics collected during sending.
     */
    TransferStats getStats();

    /**
     * Returns the RDT protocol implemented by this sender.
     */
    RdtProtocol getProtocol();
}
