package transport;

import core.*;

public interface TransmissionLayer extends AutoCloseable {
    /**
     * Sends a packet across the layer.
     * @param packet the packet to transmit.
     * @throws Exception if an I/O error occurs.
     */
    void send(Packet packet) throws Exception;

    /**
     * Receives the next packet, waiting up to timeoutMs milliseconds.
     * @param timeoutMs maximum time to wait in milliseconds (0 = wait indefinitely).
     * @return the received packet, or null if the timeout expired.
     * @throws Exception if an I/O or interruption error occurs.
     */
    Packet receive(long timeoutMs) throws Exception;

    /**
     * Non-blocking or minimal-wait poll for an already-arrived packet.
     */
    default Packet pollNow() throws Exception {
        return receive(1);
    }

    /**
     * Closes the transmission layer, stopping background schedulers or closing sockets.
     */
    void close();
}
