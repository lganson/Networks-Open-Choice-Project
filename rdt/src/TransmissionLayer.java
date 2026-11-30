import java.io.IOException;

public interface TransmissionLayer {

    void send(Packet packet) throws IOException;
    Packet receive() throws IOException; // blocking or queue-based
    void close();

}
