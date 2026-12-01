import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Simple Swing GUI wrapper for sending and receiving files over UDP
 * (localhost, LAN, or Tailscale) using AdaptiveTransferSender/Receiver.
 */
public class FileTransferUI extends JFrame {
    private final JTextArea logArea = new JTextArea(14, 70);
    private final JLabel statusLabel = new JLabel("Ready");

    // Send tab controls
    private final JTextField destHostField = new JTextField("127.0.0.1", 18);
    private final JTextField destPortField = new JTextField("9000", 6);
    private final JTextField sendFileField = new JTextField(28);
    private final JComboBox<String> protocolCombo = new JComboBox<>();
    private final JSpinner segmentKbSpinner = new JSpinner(new SpinnerNumberModel(32, 4, 512, 8));
    private final JButton sendButton = new JButton("Send File");

    // Receive tab controls
    private final JTextField listenPortField = new JTextField("9000", 6);
    private final JTextField outputDirField = new JTextField(Paths.get("received_files").toAbsolutePath().toString(), 28);
    private final JButton listenButton = new JButton("Start Listening");
    private final JButton stopListenButton = new JButton("Stop");

    private volatile NetworkTransmissionLayer activeReceiveLayer = null;
    private volatile boolean stopRequested = false;

    public FileTransferUI() {
        super("RDT Adaptive UDP File Transfer");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setMinimumSize(new Dimension(760, 580));

        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(new EmptyBorder(12, 12, 12, 12));

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Send File", buildSendPanel());
        tabs.addTab("Receive File", buildReceivePanel());

        root.add(tabs, BorderLayout.NORTH);
        root.add(buildLogPanel(), BorderLayout.CENTER);
        root.add(buildStatusBar(), BorderLayout.SOUTH);

        setContentPane(root);
        pack();
        setLocationRelativeTo(null);
    }

    private JPanel buildSendPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(new EmptyBorder(12, 12, 12, 12));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(5, 5, 5, 5);
        gbc.anchor = GridBagConstraints.WEST;

        // Row 0: Destination IP & Port
        gbc.gridx = 0; gbc.gridy = 0;
        panel.add(new JLabel("Destination IP / Host:"), gbc);

        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(destHostField, gbc);

        gbc.gridx = 2; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("Port:"), gbc);

        gbc.gridx = 3;
        panel.add(destPortField, gbc);

        // Row 1: File picker
        gbc.gridx = 0; gbc.gridy = 1;
        panel.add(new JLabel("File to Send:"), gbc);

        gbc.gridx = 1; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(sendFileField, gbc);

        JButton browseSendBtn = new JButton("Browse...");
        browseSendBtn.addActionListener(e -> chooseSendFile());
        gbc.gridx = 3; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(browseSendBtn, gbc);

        // Row 2: Protocol mode & segment size
        gbc.gridx = 0; gbc.gridy = 2;
        panel.add(new JLabel("Protocol Mode:"), gbc);

        protocolCombo.addItem("AUTO (Adaptive)");
        for (RdtProtocol p : RdtProtocol.values()) {
            protocolCombo.addItem(p.name());
        }
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL;
        panel.add(protocolCombo, gbc);

        gbc.gridx = 2; gbc.fill = GridBagConstraints.NONE;
        panel.add(new JLabel("Segment (KB):"), gbc);

        gbc.gridx = 3;
        panel.add(segmentKbSpinner, gbc);

        // Row 3: Send button
        sendButton.setFont(sendButton.getFont().deriveFont(Font.BOLD));
        sendButton.addActionListener(e -> startSend());
        gbc.gridx = 1; gbc.gridy = 3; gbc.gridwidth = 3; gbc.anchor = GridBagConstraints.EAST;
        panel.add(sendButton, gbc);

        return panel;
    }

    private JPanel buildReceivePanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(new EmptyBorder(12, 12, 12, 12));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(5, 5, 5, 5);
        gbc.anchor = GridBagConstraints.WEST;

        // Row 0: Local IPs
        gbc.gridx = 0; gbc.gridy = 0;
        panel.add(new JLabel("Your Local / Tailscale IPs:"), gbc);

        JTextField localIpsField = new JTextField(detectLocalIpv4s());
        localIpsField.setEditable(false);
        gbc.gridx = 1; gbc.gridwidth = 3; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(localIpsField, gbc);

        // Row 1: Listen Port
        gbc.gridx = 0; gbc.gridy = 1; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("Listen Port:"), gbc);

        gbc.gridx = 1;
        panel.add(listenPortField, gbc);

        // Row 2: Output Directory
        gbc.gridx = 0; gbc.gridy = 2;
        panel.add(new JLabel("Save Folder:"), gbc);

        gbc.gridx = 1; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(outputDirField, gbc);

        JButton browseDirBtn = new JButton("Browse...");
        browseDirBtn.addActionListener(e -> chooseOutputDir());
        gbc.gridx = 3; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(browseDirBtn, gbc);

        // Row 3: Start / Stop buttons
        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        listenButton.setFont(listenButton.getFont().deriveFont(Font.BOLD));
        stopListenButton.setEnabled(false);

        listenButton.addActionListener(e -> startListening());
        stopListenButton.addActionListener(e -> stopListening());

        btnRow.add(listenButton);
        btnRow.add(stopListenButton);

        gbc.gridx = 1; gbc.gridy = 3; gbc.gridwidth = 3; gbc.anchor = GridBagConstraints.EAST;
        panel.add(btnRow, gbc);

        return panel;
    }

    private JPanel buildLogPanel() {
        JPanel panel = new JPanel(new BorderLayout(4, 4));
        JPanel header = new JPanel(new BorderLayout());
        header.add(new JLabel("Live Transfer & Protocol Log:"), BorderLayout.WEST);

        JButton clearBtn = new JButton("Clear Log");
        clearBtn.addActionListener(e -> logArea.setText(""));
        header.add(clearBtn, BorderLayout.EAST);

        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        logArea.setLineWrap(true);
        logArea.setWrapStyleWord(true);

        panel.add(header, BorderLayout.NORTH);
        panel.add(new JScrollPane(logArea), BorderLayout.CENTER);
        return panel;
    }

    private JPanel buildStatusBar() {
        JPanel bar = new JPanel(new BorderLayout());
        bar.setBorder(new EmptyBorder(4, 2, 0, 2));
        bar.add(statusLabel, BorderLayout.WEST);
        return bar;
    }

    private void chooseSendFile() {
        JFileChooser chooser = new JFileChooser();
        if (!sendFileField.getText().isBlank()) {
            File current = new File(sendFileField.getText().trim());
            if (current.getParentFile() != null && current.getParentFile().exists()) {
                chooser.setCurrentDirectory(current.getParentFile());
            }
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            sendFileField.setText(chooser.getSelectedFile().getAbsolutePath());
        }
    }

    private void chooseOutputDir() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        File current = new File(outputDirField.getText().trim());
        if (current.exists()) {
            chooser.setCurrentDirectory(current);
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            outputDirField.setText(chooser.getSelectedFile().getAbsolutePath());
        }
    }

    private void startSend() {
        String host = destHostField.getText().trim();
        String portStr = destPortField.getText().trim();
        String fileStr = sendFileField.getText().trim();

        if (host.isEmpty() || portStr.isEmpty() || fileStr.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Please fill in Destination IP, Port, and File.", "Missing Input", JOptionPane.WARNING_MESSAGE);
            return;
        }

        int port;
        try {
            port = Integer.parseInt(portStr);
            if (port < 1 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(this, "Port must be between 1 and 65535.", "Invalid Port", JOptionPane.ERROR_MESSAGE);
            return;
        }

        Path filePath = Paths.get(fileStr);
        if (!Files.isRegularFile(filePath)) {
            JOptionPane.showMessageDialog(this, "Selected file does not exist:\n" + filePath, "File Not Found", JOptionPane.ERROR_MESSAGE);
            return;
        }

        String selected = (String) protocolCombo.getSelectedItem();
        RdtProtocol forced = (selected == null || selected.startsWith("AUTO")) ? null : RdtProtocol.valueOf(selected);
        int segmentBytes = ((Integer) segmentKbSpinner.getValue()) * 1024;

        sendButton.setEnabled(false);
        setStatus("Sending " + filePath.getFileName() + " to " + host + ":" + port + "...");
        appendLog(String.format("=== Starting Send: %s -> %s:%d (Mode: %s, Segment: %d KB) ===",
                filePath.getFileName(), host, port, forced == null ? "AUTO" : forced, segmentBytes / 1024));

        new Thread(() -> {
            try (NetworkTransmissionLayer layer = new NetworkTransmissionLayer(0, host, port)) {
                byte[] data = Files.readAllBytes(filePath);
                AdaptiveTransferSender sender = new AdaptiveTransferSender(
                        layer, segmentBytes, forced, true, this::appendLog);
                AdaptiveTransferSender.Report report = sender.send(filePath.getFileName().toString(), data);

                appendLog(String.format("Done! %d bytes in %d ms (%.2f KB/s) | SHA-256: %s",
                        report.totalBytes(), report.totalDurationMs(), report.overallThroughputKBps(), report.sha256Hex()));
                setStatus("Send complete (" + report.totalDurationMs() + " ms, " + String.format("%.1f KB/s", report.overallThroughputKBps()) + ")");
            } catch (Exception ex) {
                appendLog("[ERROR] Send failed: " + ex.getMessage());
                setStatus("Send failed: " + ex.getMessage());
            } finally {
                SwingUtilities.invokeLater(() -> sendButton.setEnabled(true));
            }
        }, "rdt-send-thread").start();
    }

    private void startListening() {
        int port;
        try {
            port = Integer.parseInt(listenPortField.getText().trim());
            if (port < 1 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(this, "Listen port must be between 1 and 65535.", "Invalid Port", JOptionPane.ERROR_MESSAGE);
            return;
        }

        Path outDir = Paths.get(outputDirField.getText().trim());
        try {
            Files.createDirectories(outDir);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Could not create save folder:\n" + ex.getMessage(), "Folder Error", JOptionPane.ERROR_MESSAGE);
            return;
        }

        stopRequested = false;
        listenButton.setEnabled(false);
        stopListenButton.setEnabled(true);
        setStatus("Listening on UDP port " + port + "...");
        appendLog("=== Listening on UDP port " + port + " (saving to " + outDir.toAbsolutePath() + ") ===");

        new Thread(() -> {
            try (NetworkTransmissionLayer layer = new NetworkTransmissionLayer(port)) {
                activeReceiveLayer = layer;
                AdaptiveTransferReceiver receiver = new AdaptiveTransferReceiver(layer, 100, true, this::appendLog);
                AdaptiveTransferReceiver.Result result = receiver.receive();

                Path safeName = Paths.get(result.fileName()).getFileName();
                Path outFile = outDir.resolve(safeName);
                Files.write(outFile, result.data());

                appendLog(String.format("Saved '%s' (%d bytes) from %s:%d | Protocols: %s | SHA-256: %s (%s)",
                        outFile.toAbsolutePath(), result.data().length,
                        layer.getDestinationAddress(), layer.getDestinationPort(),
                        result.segmentProtocols(),
                        result.integrityPassed() ? "PASS" : "FAIL",
                        result.actualSha256()));
                setStatus("Received " + safeName + " (" + (result.integrityPassed() ? "SHA-256 PASS" : "SHA-256 FAIL") + ")");
            } catch (Exception ex) {
                if (stopRequested) {
                    appendLog("Stopped listening on port " + port + ".");
                    setStatus("Stopped listening");
                } else {
                    appendLog("[ERROR] Receive failed: " + ex.getMessage());
                    setStatus("Receive error: " + ex.getMessage());
                }
            } finally {
                activeReceiveLayer = null;
                SwingUtilities.invokeLater(() -> {
                    listenButton.setEnabled(true);
                    stopListenButton.setEnabled(false);
                });
            }
        }, "rdt-recv-thread").start();
    }

    private void stopListening() {
        stopRequested = true;
        NetworkTransmissionLayer layer = activeReceiveLayer;
        if (layer != null) {
            layer.close();
        }
    }

    private void appendLog(String line) {
        SwingUtilities.invokeLater(() -> {
            logArea.append(line + "\n");
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }

    private void setStatus(String text) {
        SwingUtilities.invokeLater(() -> statusLabel.setText(text));
    }

    private static String detectLocalIpv4s() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        ips.add(addr.getHostAddress() + " (" + iface.getDisplayName() + ")");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return ips.isEmpty() ? "127.0.0.1" : String.join(", ", ips);
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {
            }
            new FileTransferUI().setVisible(true);
        });
    }
}
