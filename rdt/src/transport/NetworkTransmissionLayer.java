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

    private final DatagramSocket socket;
    private volatile InetAddress destinationAddress;
    private volatile int destinationPort;
    private final BlockingQueue<Packet> incomingQueue = new LinkedBlockingQueue<>();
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
                incomingQueue.offer(pkt);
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
        incomingQueue.offer(POISON_PILL);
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
        Packet pkt = (timeoutMs <= 0)
                ? incomingQueue.take()
                : incomingQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        if (pkt == POISON_PILL) {
            return null;
        }
        return pkt;
    }

    @Override
    public Packet pollNow() {
        Packet pkt = incomingQueue.poll();
        return pkt == POISON_PILL ? null : pkt;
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
        this.incomingQueue.clear();
    }

    @Override
    public void close() {
        closed = true;
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
        incomingQueue.offer(POISON_PILL);
    }
}
