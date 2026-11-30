public interface RdtSender {
    public void sendData(byte[] data);
    public void finish();
    public TransferStats getStats();
}
