import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.BufferUnderflowException;

/**
 * Real UDP implementation of TransmissionLayer using DatagramSocket.
 * Supports both client mode (known destination host/port) and server/listener
 * mode (learns peer address and port from the first received datagram).
 */
public class NetworkTransmissionLayer implements TransmissionLayer {
    private final DatagramSocket socket;
    private volatile InetAddress destinationAddress;
    private volatile int destinationPort;
    private final byte[] receiveBuffer = new byte[Packet.MAX_PACKET_SIZE + 64];

    /**
     * Listener constructor: binds to localPort and learns peer address/port on first receive.
     */
    public NetworkTransmissionLayer(int localPort) throws IOException {
        this.socket = new DatagramSocket(localPort);
        configureSocketBuffers(this.socket);
        this.destinationAddress = null;
        this.destinationPort = -1;
    }

    /**
     * Client constructor: binds to localPort (0 for ephemeral) and targets destinationHost:destinationPort.
     */
    public NetworkTransmissionLayer(int localPort, String destinationHost, int destinationPort) throws IOException {
        this.socket = new DatagramSocket(localPort);
        configureSocketBuffers(this.socket);
        this.destinationAddress = InetAddress.getByName(destinationHost);
        this.destinationPort = destinationPort;
    }

    public NetworkTransmissionLayer(DatagramSocket socket, InetAddress destinationAddress, int destinationPort) {
        this.socket = socket;
        configureSocketBuffers(this.socket);
        this.destinationAddress = destinationAddress;
        this.destinationPort = destinationPort;
    }

    private static void configureSocketBuffers(DatagramSocket sock) {
        try {
            // Enlarge OS UDP buffers (4 MB) to prevent burst drops on high-speed transfers
            sock.setReceiveBufferSize(4 * 1024 * 1024);
            sock.setSendBufferSize(4 * 1024 * 1024);
        } catch (Exception ignored) {
        }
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
    public Packet receive(long timeoutMs) throws IOException {
        long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : 0;
        while (true) {
            int soTimeout = 0;
            if (timeoutMs > 0) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return null;
                }
                soTimeout = (int) Math.min(remaining, Integer.MAX_VALUE);
            }

            try {
                socket.setSoTimeout(soTimeout);
                DatagramPacket datagram = new DatagramPacket(receiveBuffer, receiveBuffer.length);
                socket.receive(datagram);

                if (destinationAddress == null) {
                    destinationAddress = datagram.getAddress();
                    destinationPort = datagram.getPort();
                }

                return Packet.fromBytes(datagram.getData(), datagram.getLength());
            } catch (SocketTimeoutException e) {
                return null;
            } catch (IllegalArgumentException | BufferUnderflowException e) {
                // Malformed/truncated UDP datagram: ignore and keep waiting up to remaining timeout
                if (timeoutMs > 0 && System.currentTimeMillis() >= deadline) {
                    return null;
                }
            }
        }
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
    }

    @Override
    public void close() {
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
    }
}
