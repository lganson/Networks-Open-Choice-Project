package core;

import transport.*;
import protocols.*;

/**
 * Shared factory for instantiating RDT senders and receivers by protocol.
 */
public final class RdtFactory {
    private RdtFactory() {}

    public static RdtSender createSender(RdtProtocol protocol, TransmissionLayer layer, int windowSize, long timeoutMs) {
        return createSender(protocol, layer, windowSize, timeoutMs, OptimizationConfig.defaults());
    }

    public static RdtSender createSender(
            RdtProtocol protocol,
            TransmissionLayer layer,
            int windowSize,
            long timeoutMs,
            OptimizationConfig config
    ) {
        OptimizationConfig cfg = config != null ? config : OptimizationConfig.defaults();
        return switch (protocol) {
            case STOP_AND_WAIT -> new StopAndWaitSender(layer, timeoutMs);
            case GO_BACK_N -> new GbnSender(layer, windowSize, timeoutMs);
            case SELECTIVE_REPEAT -> new SrSender(layer, windowSize, timeoutMs, 100, cfg.srCongestionAndFastRetx());
            case HYBRID_FEC_SR -> new FecSrSender(layer, windowSize, 4, timeoutMs);
            case NACK_BASED -> new NackSender(layer, timeoutMs);
            case RBUDP -> new RbudpSender(layer, timeoutMs, 0, 100, cfg.rbudpSubBatching());
            case TCP_LIKE -> new TcpLikeSender(layer, timeoutMs);
        };
    }

    public static RdtReceiver createReceiver(RdtProtocol protocol, TransmissionLayer layer, int windowSize) {
        return createReceiver(protocol, layer, windowSize, RdtUtils.DEFAULT_LINGER_MS, true);
    }

    public static RdtReceiver createReceiver(RdtProtocol protocol, TransmissionLayer layer, int windowSize, long lingerMs) {
        return createReceiver(protocol, layer, windowSize, lingerMs, true);
    }

    public static RdtReceiver createReceiver(RdtProtocol protocol, TransmissionLayer layer, int windowSize, long lingerMs, boolean enableSackBatching) {
        return switch (protocol) {
            case STOP_AND_WAIT -> new StopAndWaitReceiver(layer, lingerMs);
            case GO_BACK_N -> new GbnReceiver(layer, lingerMs);
            case SELECTIVE_REPEAT -> new SrReceiver(layer, windowSize, lingerMs, enableSackBatching);
            case HYBRID_FEC_SR -> new FecSrReceiver(layer, windowSize, lingerMs);
            case NACK_BASED -> new NackReceiver(layer, lingerMs);
            case RBUDP -> new RbudpReceiver(layer, lingerMs);
            case TCP_LIKE -> new TcpLikeReceiver(layer, Math.max(windowSize, 64), lingerMs);
        };
    }
}
