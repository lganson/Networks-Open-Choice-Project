import java.io.IOException;

public class SimulatedTransmissionLayer implements TransmissionLayer{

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
