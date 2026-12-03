package core;

/**
 * Callback interface for reporting live file transfer progress on sender and receiver.
 */
@FunctionalInterface
public interface TransferProgressListener {
    /**
     * Called periodically and at segment boundaries with current transfer progress.
     *
     * @param bytesTransferred bytes confirmed/delivered so far
     * @param totalBytes       total expected transfer size in bytes (may be 0 for empty files)
     * @param activeProtocol   the protocol currently executing (or null during handshake/teardown)
     */
    void onProgress(long bytesTransferred, long totalBytes, RdtProtocol activeProtocol);
}
