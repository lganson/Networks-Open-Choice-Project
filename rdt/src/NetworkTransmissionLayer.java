import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;

public class NetworkTransmissionLayer implements TransmissionLayer {
    @Override
    public void send(Packet packet) throws IOException {

    }

    @Override
    public Packet receive() throws IOException {
        return null;
    }

    @Override
    public void close() {

    }
}
