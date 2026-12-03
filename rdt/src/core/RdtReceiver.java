package core;

import transport.*;

public interface RdtReceiver {
    /**
     * Receives packets from the underlying TransmissionLayer until the sender
     * completes the transfer (FIN), reassembling and returning the full payload.
     * Implementations verify checksums, send ACKs, and handle duplicates or
     * out-of-order packets according to their protocol.
     *
     * @return the complete, in-order reassembled payload bytes.
     * @throws Exception if an unrecoverable transmission error occurs.
     */
    byte[] receiveData() throws Exception;

    /**
     * Returns transfer metrics collected during receiving.
     */
    TransferStats getStats();

    /**
     * Returns the RDT protocol implemented by this receiver.
     */
    RdtProtocol getProtocol();
}
