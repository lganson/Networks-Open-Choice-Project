import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;

public class NetworkTransmissionLayer implements TransmissionLayer {
    private final DatagramSocket socket;
    private final InetAddress destinationAddress;
    private final int destinationPort;
    private final byte[] receiveBuffer = new byte[Packet.MAX_PACKET_SIZE];

    public NetworkTransmissionLayer(int localPort, String destinationHost, int destinationPort) throws IOException {
        this.socket = new DatagramSocket(localPort);
        this.destinationAddress = InetAddress.getByName(destinationHost);
        this.destinationPort = destinationPort;
    }

    public NetworkTransmissionLayer(DatagramSocket socket, InetAddress destinationAddress, int destinationPort) {
        this.socket = socket;
        this.destinationAddress = destinationAddress;
        this.destinationPort = destinationPort;
    }

    @Override
    public void send(Packet packet) throws IOException {
        byte[] bytes = packet.toBytes();
        DatagramPacket datagram = new DatagramPacket(bytes, bytes.length, destinationAddress, destinationPort);
        socket.send(datagram);
    }

    @Override
    public Packet receive(long timeoutMs) throws IOException {
        try {
            socket.setSoTimeout((int) Math.min(timeoutMs, Integer.MAX_VALUE));
            DatagramPacket datagram = new DatagramPacket(receiveBuffer, receiveBuffer.length);
            socket.receive(datagram);
            return Packet.fromBytes(datagram.getData(), datagram.getLength());
        } catch (SocketTimeoutException e) {
            return null; // Return null on timeout, consistent with SimulatedTransmissionLayer
        }
    }

    @Override
    public void close() {
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
    }
}
