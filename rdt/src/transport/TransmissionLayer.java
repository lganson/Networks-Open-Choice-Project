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
     * Switches the active destination peer to the sender of the most recently delivered packet
     * and discards any stale queued packets from other peers (used when a listener recovers
     * from an aborted transfer and accepts a new client).
     */
    default void adoptLastPeer() {
    }

    /**
     * Returns true if the most recently delivered packet came from a different address/port
     * than the currently pinned peer.
     */
    default boolean isLastPacketFromDifferentPeer() {
        return false;
    }

    /**
     * Sends a packet directly to the sender of the most recently delivered packet,
     * falling back to {@link #send(Packet)} if peer tracking is not applicable.
     */
    default void replyToLastSender(Packet packet) throws Exception {
        send(packet);
    }

    /**
     * Closes the transmission layer, stopping background schedulers or closing sockets.
     */
    void close();
}
