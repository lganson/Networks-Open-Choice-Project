package transport;

import core.*;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.BufferUnderflowException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Real UDP implementation of TransmissionLayer using DatagramSocket.
 * Uses a dedicated background reader thread pushing packets into a BlockingQueue
 * to eliminate per-packet setSoTimeout syscalls and enable true 0ms pollNow().
 */
public class NetworkTransmissionLayer implements TransmissionLayer {
    private static final Packet POISON_PILL = Packet.createFin(-999_999);

    private record ReceivedDatagram(Packet packet, InetAddress address, int port) {}

    private final DatagramSocket socket;
    private final boolean listenerMode;
    private volatile InetAddress destinationAddress;
    private volatile int destinationPort;
    private volatile InetAddress lastDeliveredAddress;
    private volatile int lastDeliveredPort = -1;
    private final BlockingQueue<ReceivedDatagram> incomingQueue = new LinkedBlockingQueue<>();
    private final Thread readerThread;
    private volatile boolean closed = false;

    /**
     * Listener constructor: binds to localPort and learns peer address/port on first receive.
     */
    public NetworkTransmissionLayer(int localPort) throws IOException {
        this(new DatagramSocket(localPort), null, -1);
    }

    /**
     * Client constructor: binds to localPort (0 for ephemeral) and targets destinationHost:destinationPort.
     */
    public NetworkTransmissionLayer(int localPort, String destinationHost, int destinationPort) throws IOException {
        this(new DatagramSocket(localPort), InetAddress.getByName(destinationHost), destinationPort);
    }

    public NetworkTransmissionLayer(DatagramSocket socket, InetAddress destinationAddress, int destinationPort) {
        this.socket = socket;
        configureSocketBuffers(this.socket);
        this.listenerMode = (destinationAddress == null);
        this.destinationAddress = destinationAddress;
        this.destinationPort = destinationPort;
        this.readerThread = new Thread(this::readLoop, "udp-reader-" + socket.getLocalPort());
        this.readerThread.setDaemon(true);
        this.readerThread.start();
    }

    private static void configureSocketBuffers(DatagramSocket sock) {
        try {
            // Enlarge OS UDP buffers (4 MB) to prevent burst drops on high-speed transfers
            sock.setReceiveBufferSize(4 * 1024 * 1024);
            sock.setSendBufferSize(4 * 1024 * 1024);
        } catch (Exception ignored) {
        }
    }

    private void readLoop() {
        byte[] receiveBuffer = new byte[1500];
        DatagramPacket datagram = new DatagramPacket(receiveBuffer, receiveBuffer.length);
        while (!closed && !socket.isClosed()) {
            try {
                datagram.setLength(receiveBuffer.length);
                socket.receive(datagram);

                if (destinationAddress == null) {
                    destinationAddress = datagram.getAddress();
                    destinationPort = datagram.getPort();
                }

                Packet pkt = Packet.fromBytes(datagram.getData(), datagram.getLength());
                incomingQueue.offer(new ReceivedDatagram(pkt, datagram.getAddress(), datagram.getPort()));
            } catch (IllegalArgumentException | BufferUnderflowException e) {
                // Malformed/truncated datagram: ignore and continue reading
            } catch (IOException e) {
                if (!closed && !socket.isClosed()) {
                    // Transient socket error; exit only if closed
                    continue;
                }
                break;
            }
        }
        incomingQueue.offer(new ReceivedDatagram(POISON_PILL, null, -1));
    }

    @Override
    public void send(Packet packet) throws IOException {
        if (destinationAddress == null || destinationPort < 0) {
            throw new IllegalStateException("No peer address learned yet; receive a packet first.");
        }
        byte[] bytes = packet.toBytes();
        DatagramPacket datagram = new DatagramPacket(bytes, bytes.length, destinationAddress, destinationPort);
        socket.send(datagram);
    }

    @Override
    public Packet receive(long timeoutMs) throws InterruptedException {
        if (closed && incomingQueue.isEmpty()) {
            return null;
        }
        ReceivedDatagram item = (timeoutMs <= 0)
                ? incomingQueue.take()
                : incomingQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        if (item == null || item.packet() == POISON_PILL) {
            return null;
        }
        if (item.address() != null) {
            lastDeliveredAddress = item.address();
            lastDeliveredPort = item.port();
        }
        return item.packet();
    }

    @Override
    public Packet pollNow() {
        ReceivedDatagram item = incomingQueue.poll();
        if (item == null || item.packet() == POISON_PILL) {
            return null;
        }
        if (item.address() != null) {
            lastDeliveredAddress = item.address();
            lastDeliveredPort = item.port();
        }
        return item.packet();
    }

    @Override
    public void adoptLastPeer() {
        if (!listenerMode) {
            return;
        }
        InetAddress addr = lastDeliveredAddress;
        int port = lastDeliveredPort;
        if (addr == null || port < 0) {
            return;
        }
        boolean peerChanged = !addr.equals(destinationAddress) || port != destinationPort;
        this.destinationAddress = addr;
        this.destinationPort = port;
        if (peerChanged) {
            // Purge any stale packets from the previous dead peer so they cannot corrupt the new transfer
            incomingQueue.removeIf(item ->
                    item.packet() != POISON_PILL
                            && item.address() != null
                            && (!addr.equals(item.address()) || port != item.port()));
        }
    }

    @Override
    public boolean isLastPacketFromDifferentPeer() {
        if (!listenerMode || destinationAddress == null || lastDeliveredAddress == null || lastDeliveredPort < 0) {
            return false;
        }
        return !destinationAddress.equals(lastDeliveredAddress) || destinationPort != lastDeliveredPort;
    }

    @Override
    public void replyToLastSender(Packet packet) throws IOException {
        InetAddress addr = lastDeliveredAddress;
        int port = lastDeliveredPort;
        if (listenerMode && addr != null && port >= 0) {
            byte[] bytes = packet.toBytes();
            DatagramPacket datagram = new DatagramPacket(bytes, bytes.length, addr, port);
            socket.send(datagram);
            return;
        }
        send(packet);
    }

    public InetAddress getDestinationAddress() {
        return destinationAddress;
    }

    public int getDestinationPort() {
        return destinationPort;
    }

    public void resetPeer() {
        this.destinationAddress = null;
        this.destinationPort = -1;
        this.lastDeliveredAddress = null;
        this.lastDeliveredPort = -1;
        this.incomingQueue.clear();
    }

    @Override
    public void close() {
        closed = true;
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
        incomingQueue.offer(new ReceivedDatagram(POISON_PILL, null, -1));
    }
}
