package core;

public enum RdtProtocol {
    STOP_AND_WAIT("Stop-and-Wait"),
    GO_BACK_N("Go-Back-N"),
    SELECTIVE_REPEAT("Selective Repeat"),
    HYBRID_FEC_SR("Hybrid FEC + SR"),
    NACK_BASED("NACK-Based"),
    RBUDP("Reliable Blast UDP"),
    TCP_LIKE("TCP-Like (Reno)");

    private final String displayName;

    RdtProtocol(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    @Override
    public String toString() {
        return displayName;
    }
}
