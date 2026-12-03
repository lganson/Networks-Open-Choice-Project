package app;

import core.*;
import transport.*;
import adaptive.*;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Swing GUI wrapper for sending and receiving files over UDP (RDT) and TCP (baseline)
 * across localhost, LAN, or Tailscale, including a side-by-side Diagnostic Compare mode.
 */
public class FileTransferUI extends JFrame {
    private final JTextArea logArea = new JTextArea(15, 72);
    private final JLabel statusLabel = new JLabel("Ready");

    // Send tab controls
    private final JTextField destHostField = new JTextField("127.0.0.1", 18);
    private final JTextField destPortField = new JTextField("9000", 6);
    private final JTextField sendFileField = new JTextField(28);
    private final JComboBox<String> protocolCombo = new JComboBox<>();
    private final JComboBox<String> segmentSizeCombo = new JComboBox<>(new String[]{
            "AUTO (Scales with file)", "32 KB", "256 KB", "1 MB", "4 MB"
    });
    private final JButton sendButton = new JButton("Send File");
    private final JButton diagnosticButton = new JButton("Diagnostic: RDT vs TCP");
    private final JProgressBar sendProgressBar = new JProgressBar(0, 100);

    // Receive tab controls
    private final JTextField listenPortField = new JTextField("9000", 6);
    private final JTextField outputDirField = new JTextField(Paths.get("received_files").toAbsolutePath().toString(), 28);
    private final JButton listenButton = new JButton("Start Listening");
    private final JButton stopListenButton = new JButton("Stop");
    private final JProgressBar receiveProgressBar = new JProgressBar(0, 100);

    private volatile NetworkTransmissionLayer activeReceiveLayer = null;
    private volatile FaultInjectingTransmissionLayer activeSendFaultLayer = null;
    private volatile ServerSocket activeTcpServerSocket = null;
    private volatile boolean stopRequested = false;

    // Network Emulation tab controls
    private final JCheckBox rdtFaultEnabledBox = new JCheckBox("Enable In-App UDP Fault Injection (live mid-transfer)");
    private final JSpinner lossPctSpinner = new JSpinner(new SpinnerNumberModel(0.0, 0.0, 90.0, 1.0));
    private final JSpinner dupPctSpinner = new JSpinner(new SpinnerNumberModel(0.0, 0.0, 50.0, 1.0));
    private final JSpinner corruptPctSpinner = new JSpinner(new SpinnerNumberModel(0.0, 0.0, 50.0, 0.5));
    private final JSpinner minDelaySpinner = new JSpinner(new SpinnerNumberModel(0, 0, 2000, 5));
    private final JSpinner maxDelaySpinner = new JSpinner(new SpinnerNumberModel(0, 0, 2000, 5));
    private final JComboBox<String> netemIfaceCombo = new JComboBox<>();
    private final JButton applyNetemBtn = new JButton("Apply OS tc netem");
    private final JButton resetNetemBtn = new JButton("Reset OS tc");
    private final JTextField clumsyPathField = new JTextField(OsNetemController.findClumsyExe(), 22);
    private final JButton applyClumsyBtn = new JButton("Apply OS Clumsy");
    private final JButton stopClumsyBtn = new JButton("Stop Clumsy");
    private volatile String activeNetemIface = null;

    // Sender-controlled optimization toggles (locked while sending)
    private final JCheckBox optLargeWindowsBox = new JCheckBox("Large BDP-Scaled Windows (64-512 vs 8-16)", true);
    private final JCheckBox optTailscaleMtuBox = new JCheckBox("Tailscale MTU Payload Cap (1200 B vs 1400 B)", true);
    private final JCheckBox optCombinedProbeBox = new JCheckBox("Combined Startup Probe + File Metadata (1-RTT)", true);
    private final JCheckBox optPassiveTelemetryBox = new JCheckBox("Passive Telemetry (skip extra inter-segment probes)", true);
    private final JCheckBox optSrCongestionBox = new JCheckBox("SR Slow Start / AIMD + 4-SACK Fast Retransmit", true);
    private final JCheckBox optSrSackBatchingBox = new JCheckBox("SR SACK Ranges & ACK Batching", true);
    private final JCheckBox optRbudpSubBatchingBox = new JCheckBox("RBUDP 512-Packet Sub-Batching", true);
    private final JButton enableAllOptsBtn = new JButton("Enable All (Default)");
    private final JButton disableAllOptsBtn = new JButton("Disable All (Legacy Baseline)");
    private final JLabel optLockLabel = new JLabel("Adjust before starting a transfer (locked mid-send).");

    public FileTransferUI() {
        super("RDT Adaptive UDP File Transfer");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setMinimumSize(new Dimension(780, 620));

        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(new EmptyBorder(12, 12, 12, 12));

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Send File", buildSendPanel());
        tabs.addTab("Receive File", buildReceivePanel());
        tabs.addTab("Network Emulation", buildEmulationPanel());
        tabs.addTab("Optimizations", buildOptimizationsPanel());

        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                cleanupNetemOnExit();
            }
        });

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
        panel.add(new JLabel("Segment Size:"), gbc);

        gbc.gridx = 3;
        panel.add(segmentSizeCombo, gbc);

        // Row 3: Send & Diagnostic buttons
        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        sendButton.setFont(sendButton.getFont().deriveFont(Font.BOLD));
        sendButton.addActionListener(e -> startSend(false));
        diagnosticButton.setToolTipText("Sends the selected file over RDT (UDP) and then over regular OS TCP on the same port, logging full comparison metrics.");
        diagnosticButton.addActionListener(e -> startSend(true));

        btnRow.add(diagnosticButton);
        btnRow.add(sendButton);

        gbc.gridx = 1; gbc.gridy = 3; gbc.gridwidth = 3; gbc.anchor = GridBagConstraints.EAST;
        panel.add(btnRow, gbc);

        // Row 4: Send Progress Bar
        sendProgressBar.setStringPainted(true);
        sendProgressBar.setString("Idle");
        gbc.gridx = 0; gbc.gridy = 4; gbc.gridwidth = 4; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(sendProgressBar, gbc);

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
        panel.add(new JLabel("Listen Port (UDP + TCP):"), gbc);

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

        // Row 4: Receive Progress Bar
        receiveProgressBar.setStringPainted(true);
        receiveProgressBar.setString("Idle");
        gbc.gridx = 0; gbc.gridy = 4; gbc.gridwidth = 4; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(receiveProgressBar, gbc);

        return panel;
    }

    private JPanel buildLogPanel() {
        JPanel panel = new JPanel(new BorderLayout(4, 4));
        JPanel header = new JPanel(new BorderLayout());
        header.add(new JLabel("Live Transfer & Diagnostic Log:"), BorderLayout.WEST);

        JPanel logBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        JButton saveLogBtn = new JButton("Save Log...");
        saveLogBtn.addActionListener(e -> saveLogToFile());
        JButton clearBtn = new JButton("Clear Log");
        clearBtn.addActionListener(e -> logArea.setText(""));
        logBtns.add(saveLogBtn);
        logBtns.add(clearBtn);
        header.add(logBtns, BorderLayout.EAST);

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

    private void saveLogToFile() {
        JFileChooser chooser = new JFileChooser();
        chooser.setSelectedFile(new File("rdt_diagnostic_log.txt"));
        if (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            try {
                Files.writeString(chooser.getSelectedFile().toPath(), logArea.getText());
                setStatus("Log saved to " + chooser.getSelectedFile().getName());
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(this, "Failed to save log:\n" + ex.getMessage(), "Save Error", JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    private void startSend(boolean diagnosticCompareTcp) {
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
        int segmentBytes = parseSegmentSizeChoice((String) segmentSizeCombo.getSelectedItem());
        String modeLabel = forced == null ? "AUTO" : forced.name();
        OptimizationConfig optConfig = readOptimizationConfig();

        setSendButtonsEnabled(false);
        updateProgressBar(sendProgressBar, 0, "Probing network...");
        setStatus((diagnosticCompareTcp ? "[Diagnostic] " : "") + "Sending " + filePath.getFileName() + " to " + host + ":" + port + "...");
        appendLog(String.format("=== Starting %sSend: %s (%s) -> %s:%d (Mode: %s, Segment: %s) ===",
                diagnosticCompareTcp ? "Diagnostic RDT vs TCP " : "",
                filePath.getFileName(), RdtUtils.formatBytes(safeFileSize(filePath)),
                host, port, modeLabel,
                segmentBytes == 0 ? "AUTO" : RdtUtils.formatBytes(segmentBytes)));

        new Thread(() -> {
            try {
                // Phase 1: Custom UDP RDT transfer
                final long[] rdtStartMs = {0L};
                AdaptiveTransferSender.Report rdtReport;
                try (NetworkTransmissionLayer rawLayer = new NetworkTransmissionLayer(0, host, port);
                     FaultInjectingTransmissionLayer faultLayer = new FaultInjectingTransmissionLayer(
                             rawLayer, readConfiguredConditions(), rdtFaultEnabledBox.isSelected())) {
                    activeSendFaultLayer = faultLayer;
                    AdaptiveTransferSender sender = new AdaptiveTransferSender(
                            faultLayer, segmentBytes, forced, optConfig, true, this::appendLog);
                    sender.setProgressListener((done, total, protocol) -> {
                        if (rdtStartMs[0] == 0L) {
                            rdtStartMs[0] = System.currentTimeMillis();
                        }
                        int pct = total > 0 ? (int) Math.min(100, Math.round((done * 100.0) / total)) : 100;
                        String prefix = diagnosticCompareTcp ? "[1/2 RDT] " : "";
                        updateProgressBar(sendProgressBar, pct, prefix + RdtUtils.formatProgressSummary(done, total, rdtStartMs[0], protocol));
                    });
                    rdtReport = sender.sendFile(filePath);
                } finally {
                    activeSendFaultLayer = null;
                }

                appendLog(String.format("[RDT Complete] %d bytes in %d ms (%.2f KB/s) | SHA-256: %s",
                        rdtReport.totalBytes(), rdtReport.totalDurationMs(), rdtReport.overallThroughputKBps(), rdtReport.sha256Hex()));

                if (!diagnosticCompareTcp) {
                    updateProgressBar(sendProgressBar, 100, String.format("Complete: %s in %d ms (%.1f KB/s)",
                            RdtUtils.formatBytes(rdtReport.totalBytes()), rdtReport.totalDurationMs(), rdtReport.overallThroughputKBps()));
                    setStatus("Send complete (" + rdtReport.totalDurationMs() + " ms, " + String.format("%.1f KB/s", rdtReport.overallThroughputKBps()) + ")");
                    return;
                }

                // Brief pause before TCP baseline phase
                Thread.sleep(200);
                updateProgressBar(sendProgressBar, 0, "[2/2 TCP] Connecting...");
                setStatus("[Diagnostic 2/2] Sending over regular OS TCP to " + host + ":" + port + "...");

                // Phase 2: Regular OS TCP transfer
                long tcpStartMs = System.currentTimeMillis();
                TcpBaselineTransfer.Result tcpResult = TcpBaselineTransfer.sendFile(
                        host,
                        port,
                        filePath,
                        (done, total, ignored) -> {
                            int pct = total > 0 ? (int) Math.min(100, Math.round((done * 100.0) / total)) : 100;
                            updateProgressBar(sendProgressBar, pct, "[2/2 TCP] " + RdtUtils.formatProgressSummary(done, total, tcpStartMs, null) + " | OS TCP");
                        },
                        this::appendLog
                );

                logDiagnosticSummary(modeLabel, rdtReport, tcpResult);
                updateProgressBar(sendProgressBar, 100, String.format("Diagnostic Done | RDT: %d ms (%.1f KB/s) | TCP: %d ms (%.1f KB/s)",
                        rdtReport.totalDurationMs(), rdtReport.overallThroughputKBps(),
                        tcpResult.durationMs(), tcpResult.throughputKBps()));
                setStatus(String.format("Diagnostic complete — RDT: %d ms | TCP: %d ms",
                        rdtReport.totalDurationMs(), tcpResult.durationMs()));
            } catch (Exception ex) {
                updateProgressBar(sendProgressBar, 0, "Failed");
                appendLog("[ERROR] Send failed: " + ex.getMessage());
                setStatus("Send failed: " + ex.getMessage());
            } finally {
                SwingUtilities.invokeLater(() -> setSendButtonsEnabled(true));
            }
        }, "rdt-send-thread").start();
    }

    private void logDiagnosticSummary(String modeLabel, AdaptiveTransferSender.Report rdt, TcpBaselineTransfer.Result tcp) {
        long totalOrig = 0;
        long totalRetx = 0;
        long totalErrMs = 0;
        Set<String> protocolsUsed = new LinkedHashSet<>();
        for (var seg : rdt.segments()) {
            totalOrig += seg.stats().getOriginalPacketsSent();
            totalRetx += seg.stats().getRetransmissions();
            totalErrMs += seg.stats().getErrorHandlingTimeMs();
            protocolsUsed.add(seg.protocol().getDisplayName());
        }
        double retxPct = (totalOrig + totalRetx) > 0 ? (totalRetx * 100.0) / (totalOrig + totalRetx) : 0.0;
        double ratio = tcp.durationMs() > 0 ? (double) rdt.totalDurationMs() / tcp.durationMs() : 0.0;

        StringBuilder sb = new StringBuilder();
        sb.append("\n==================== DIAGNOSTIC COMPARISON (RDT vs OS TCP) ====================\n");
        sb.append(String.format(Locale.US, "File: %-30s | Size: %s (%d bytes)%n",
                rdt.fileName(), RdtUtils.formatBytes(rdt.totalBytes()), rdt.totalBytes()));
        sb.append(String.format(Locale.US, "RDT Mode: %-18s | Protocols Used: %s%n", modeLabel, protocolsUsed));
        sb.append("-------------------------------------------------------------------------------\n");
        sb.append(String.format(Locale.US, "  [UDP RDT]  Duration: %7d ms | Throughput: %9.2f KB/s | Segments: %d%n",
                rdt.totalDurationMs(), rdt.overallThroughputKBps(), rdt.segments().size()));
        sb.append(String.format(Locale.US, "             Orig Pkts: %6d | Retransmissions: %d (%.2f%%) | ErrTime: %d ms%n",
                totalOrig, totalRetx, retxPct, totalErrMs));
        sb.append(String.format(Locale.US, "             SHA-256: %s%n", rdt.sha256Hex()));
        sb.append(String.format(Locale.US, "  [OS TCP]   Duration: %7d ms | Throughput: %9.2f KB/s | Integrity: %s%n",
                tcp.durationMs(), tcp.throughputKBps(), tcp.integrityPassed() ? "PASS" : "FAIL"));
        sb.append(String.format(Locale.US, "             SHA-256: %s%n", tcp.sha256Hex()));
        sb.append("-------------------------------------------------------------------------------\n");
        sb.append(String.format(Locale.US, "  Comparison: RDT took %.2fx TCP time (%.1f%% of TCP throughput)%n",
                ratio, tcp.throughputKBps() > 0 ? (rdt.overallThroughputKBps() / tcp.throughputKBps()) * 100.0 : 0.0));
        sb.append(String.format(Locale.US, "  CSV: %s,%d,%s,%d,%.2f,%d,%d,%.2f,%d,%d,%.2f,%b%n",
                rdt.fileName(), rdt.totalBytes(), modeLabel,
                rdt.totalDurationMs(), rdt.overallThroughputKBps(),
                totalOrig, totalRetx, retxPct, totalErrMs,
                tcp.durationMs(), tcp.throughputKBps(), tcp.integrityPassed()));
        sb.append("===============================================================================");
        appendLog(sb.toString());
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
        updateProgressBar(receiveProgressBar, 0, "Listening (UDP + TCP) on port " + port + "...");
        setStatus("Listening on UDP & TCP port " + port + "...");
        appendLog("=== Listening on UDP & TCP port " + port + " (saving to " + outDir.toAbsolutePath() + ") ===");

        // Background TCP listener for Diagnostic RDT vs TCP comparison sends
        new Thread(() -> {
            try (ServerSocket serverSocket = new ServerSocket(port)) {
                activeTcpServerSocket = serverSocket;
                while (!stopRequested) {
                    Socket client = serverSocket.accept();
                    long[] tcpRecvStart = {0L};
                    try {
                        TcpBaselineTransfer.Result res = TcpBaselineTransfer.receiveSingle(
                                client,
                                outDir,
                                (done, total, ignored) -> {
                                    if (tcpRecvStart[0] == 0L) tcpRecvStart[0] = System.currentTimeMillis();
                                    int pct = total > 0 ? (int) Math.min(100, Math.round((done * 100.0) / total)) : 100;
                                    updateProgressBar(receiveProgressBar, pct, "[TCP] " + RdtUtils.formatProgressSummary(done, total, tcpRecvStart[0], null) + " | OS TCP");
                                },
                                this::appendLog
                        );
                        updateProgressBar(receiveProgressBar, 100, String.format("TCP Complete: %s (%s)",
                                RdtUtils.formatBytes(res.totalBytes()), res.integrityPassed() ? "SHA-256 PASS" : "SHA-256 FAIL"));
                        appendLog(String.format("[TCP Baseline] Saved '%s' (%d bytes) in %d ms (%.2f KB/s) | SHA-256: %s (%s)",
                                res.savedFile().toAbsolutePath(), res.totalBytes(), res.durationMs(), res.throughputKBps(),
                                res.integrityPassed() ? "PASS" : "FAIL", res.sha256Hex()));
                        setStatus("Received TCP " + res.fileName() + " (" + (res.integrityPassed() ? "PASS" : "FAIL") + ") — still listening");
                    } catch (Exception ex) {
                        if (!stopRequested) {
                            appendLog("[TCP ERROR] " + ex.getMessage());
                        }
                    }
                }
            } catch (Exception ex) {
                if (!stopRequested) {
                    appendLog("[TCP Listener Error] " + ex.getMessage());
                }
            } finally {
                activeTcpServerSocket = null;
            }
        }, "tcp-recv-thread").start();

        // Main UDP RDT listener loop (stays active across multiple transfers until Stop is clicked)
        new Thread(() -> {
            try (NetworkTransmissionLayer layer = new NetworkTransmissionLayer(port)) {
                activeReceiveLayer = layer;
                while (!stopRequested) {
                    layer.resetPeer();
                    final long[] transferStartMs = {0L};
                    AdaptiveTransferReceiver receiver = new AdaptiveTransferReceiver(layer, 40, true, this::appendLog);
                    receiver.setProgressListener((done, total, protocol) -> {
                        if (transferStartMs[0] == 0L) {
                            transferStartMs[0] = System.currentTimeMillis();
                        }
                        int pct = total > 0 ? (int) Math.min(100, Math.round((done * 100.0) / total)) : 0;
                        updateProgressBar(receiveProgressBar, pct, "[RDT] " + RdtUtils.formatProgressSummary(done, total, transferStartMs[0], protocol));
                    });
                    AdaptiveTransferReceiver.Result result = receiver.receiveToDirectory(outDir);

                    Path outFile = result.savedFile() != null ? result.savedFile() : outDir.resolve(result.fileName());
                    updateProgressBar(receiveProgressBar, 100, String.format("RDT Complete: %s in %d ms (%.1f KB/s | %s)",
                            RdtUtils.formatBytes(result.totalBytes()), result.durationMs(), result.throughputKBps(),
                            result.integrityPassed() ? "PASS" : "FAIL"));
                    appendLog(String.format("[RDT Complete] Saved '%s' (%d bytes) in %d ms (%.2f KB/s) from %s:%d | Segments: %d | Protocols: %s | SHA-256: %s (%s)",
                            outFile.toAbsolutePath(), result.totalBytes(), result.durationMs(), result.throughputKBps(),
                            layer.getDestinationAddress(), layer.getDestinationPort(),
                            result.segmentProtocols().size(),
                            new LinkedHashSet<>(result.segmentProtocols()),
                            result.integrityPassed() ? "PASS" : "FAIL",
                            result.actualSha256()));
                    setStatus(String.format("Received RDT %s in %d ms (%.1f KB/s, %s) — still listening",
                            outFile.getFileName(), result.durationMs(), result.throughputKBps(),
                            result.integrityPassed() ? "PASS" : "FAIL"));
                }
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
                stopRequested = true;
                closeQuietly(activeTcpServerSocket);
                SwingUtilities.invokeLater(() -> {
                    listenButton.setEnabled(true);
                    stopListenButton.setEnabled(false);
                });
            }
        }, "rdt-recv-thread").start();
    }

    private void stopListening() {
        stopRequested = true;
        closeQuietly(activeReceiveLayer);
        closeQuietly(activeTcpServerSocket);
    }

    private void setSendButtonsEnabled(boolean enabled) {
        sendButton.setEnabled(enabled);
        diagnosticButton.setEnabled(enabled);
        optLargeWindowsBox.setEnabled(enabled);
        optTailscaleMtuBox.setEnabled(enabled);
        optCombinedProbeBox.setEnabled(enabled);
        optPassiveTelemetryBox.setEnabled(enabled);
        optSrCongestionBox.setEnabled(enabled);
        optSrSackBatchingBox.setEnabled(enabled);
        optRbudpSubBatchingBox.setEnabled(enabled);
        enableAllOptsBtn.setEnabled(enabled);
        disableAllOptsBtn.setEnabled(enabled);
        optLockLabel.setText(enabled
                ? "Adjust before starting a transfer (locked mid-send)."
                : "Locked: transfer in progress (cannot change mid-send).");
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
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

    private void updateProgressBar(JProgressBar bar, int percent, String text) {
        SwingUtilities.invokeLater(() -> {
            bar.setValue(Math.max(0, Math.min(100, percent)));
            bar.setString(text);
        });
    }

    private static int parseSegmentSizeChoice(String choice) {
        if (choice == null || choice.startsWith("AUTO")) return AdaptiveTransferSender.AUTO_SEGMENT_BYTES;
        if (choice.equals("32 KB")) return 32 * 1024;
        if (choice.equals("256 KB")) return 256 * 1024;
        if (choice.equals("1 MB")) return 1024 * 1024;
        if (choice.equals("4 MB")) return 4 * 1024 * 1024;
        return AdaptiveTransferSender.AUTO_SEGMENT_BYTES;
    }

    private static long safeFileSize(Path path) {
        try {
            return Files.size(path);
        } catch (Exception e) {
            return 0;
        }
    }

    private JPanel buildEmulationPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(new EmptyBorder(10, 12, 10, 12));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 5, 4, 5);
        gbc.anchor = GridBagConstraints.WEST;

        // Row 0: Quick Presets
        JComboBox<String> presetCombo = new JComboBox<>(new String[]{
                "Preset: Clean (0% loss, 0ms)",
                "Preset: Tailscale Jittery (0% loss, 15-45ms)",
                "Preset: Moderate Loss (5% loss, 30-50ms)",
                "Preset: Harsh Loss + Corrupt (15% loss, 2% dup, 1% corrupt, 40-80ms)"
        });
        presetCombo.addActionListener(e -> applyPreset(presetCombo.getSelectedIndex()));
        gbc.gridx = 0; gbc.gridy = 0;
        panel.add(new JLabel("Quick Preset:"), gbc);
        gbc.gridx = 1; gbc.gridwidth = 3; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(presetCombo, gbc);

        // Row 1: Loss, Dup, Corrupt
        gbc.gridwidth = 1; gbc.weightx = 0; gbc.fill = GridBagConstraints.NONE;
        gbc.gridx = 0; gbc.gridy = 1;
        panel.add(new JLabel("Loss (%) / Dup (%) / Corrupt (%):"), gbc);
        JPanel ratesRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        ratesRow.add(lossPctSpinner);
        ratesRow.add(dupPctSpinner);
        ratesRow.add(corruptPctSpinner);
        gbc.gridx = 1; gbc.gridwidth = 3;
        panel.add(ratesRow, gbc);

        // Row 2: Min / Max Delay
        gbc.gridwidth = 1;
        gbc.gridx = 0; gbc.gridy = 2;
        panel.add(new JLabel("One-Way Delay Min / Max (ms):"), gbc);
        JPanel delayRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        delayRow.add(minDelaySpinner);
        delayRow.add(new JLabel("to"));
        delayRow.add(maxDelaySpinner);
        gbc.gridx = 1; gbc.gridwidth = 3;
        panel.add(delayRow, gbc);

        // Row 3: In-App RDT Fault Injection
        JButton applyLiveBtn = new JButton("Apply Live to RDT");
        applyLiveBtn.addActionListener(e -> updateLiveFaultLayer());
        rdtFaultEnabledBox.addActionListener(e -> updateLiveFaultLayer());
        gbc.gridx = 0; gbc.gridy = 3; gbc.gridwidth = 3;
        panel.add(rdtFaultEnabledBox, gbc);
        gbc.gridx = 3; gbc.gridwidth = 1; gbc.anchor = GridBagConstraints.EAST;
        panel.add(applyLiveBtn, gbc);

        // Row 4: OS-level network emulation (Linux tc netem OR Windows Clumsy)
        String osNote;
        if (OsNetemController.isLinux()) {
            populateNetworkInterfaces();
            boolean linuxRoot = OsNetemController.isRootOnLinux();
            applyNetemBtn.setEnabled(linuxRoot);
            resetNetemBtn.setEnabled(linuxRoot);
            applyNetemBtn.addActionListener(e -> applyOsNetem());
            resetNetemBtn.addActionListener(e -> resetOsNetem());

            JPanel netemRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
            netemRow.add(new JLabel("OS Interface:"));
            netemRow.add(netemIfaceCombo);
            netemRow.add(applyNetemBtn);
            netemRow.add(resetNetemBtn);
            gbc.gridx = 0; gbc.gridy = 4; gbc.gridwidth = 4; gbc.anchor = GridBagConstraints.WEST;
            panel.add(netemRow, gbc);

            osNote = linuxRoot
                    ? "Linux root detected: OS tc netem applies to BOTH UDP RDT and OS TCP."
                    : "Linux non-root: Run `sudo -E java -cp bin FileTransferUI` to enable OS tc netem (or use In-App RDT Fault Injection above).";
        } else if (OsNetemController.isWindows()) {
            boolean winAdmin = OsNetemController.isAdminOnWindows();
            applyClumsyBtn.setEnabled(winAdmin);
            stopClumsyBtn.setEnabled(winAdmin);
            applyClumsyBtn.addActionListener(e -> applyOsClumsy());
            stopClumsyBtn.addActionListener(e -> stopOsClumsy());

            JButton browseClumsyBtn = new JButton("Browse...");
            browseClumsyBtn.addActionListener(e -> chooseClumsyExe());

            JPanel clumsyRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
            clumsyRow.add(new JLabel("clumsy.exe:"));
            clumsyRow.add(clumsyPathField);
            clumsyRow.add(browseClumsyBtn);
            clumsyRow.add(applyClumsyBtn);
            clumsyRow.add(stopClumsyBtn);
            gbc.gridx = 0; gbc.gridy = 4; gbc.gridwidth = 4; gbc.anchor = GridBagConstraints.WEST;
            panel.add(clumsyRow, gbc);

            osNote = winAdmin
                    ? "Windows Admin detected: Clumsy applies to BOTH UDP RDT and OS TCP on the selected port."
                    : "Windows non-admin: Run terminal as Administrator and select clumsy.exe for OS TCP+UDP injection (or use In-App RDT Fault Injection above).";
        } else {
            osNote = "Use In-App RDT Fault Injection above to test RDT under simulated loss/delay/jitter.";
        }
        JLabel noteLabel = new JLabel(osNote);
        noteLabel.setFont(noteLabel.getFont().deriveFont(Font.ITALIC, 11f));
        gbc.gridx = 0; gbc.gridy = 5; gbc.gridwidth = 4;
        panel.add(noteLabel, gbc);

        return panel;
    }

    private void applyPreset(int idx) {
        switch (idx) {
            case 1 -> { lossPctSpinner.setValue(0.0); dupPctSpinner.setValue(0.0); corruptPctSpinner.setValue(0.0); minDelaySpinner.setValue(15); maxDelaySpinner.setValue(45); }
            case 2 -> { lossPctSpinner.setValue(5.0); dupPctSpinner.setValue(0.0); corruptPctSpinner.setValue(0.0); minDelaySpinner.setValue(30); maxDelaySpinner.setValue(50); }
            case 3 -> { lossPctSpinner.setValue(15.0); dupPctSpinner.setValue(2.0); corruptPctSpinner.setValue(1.0); minDelaySpinner.setValue(40); maxDelaySpinner.setValue(80); }
            default -> { lossPctSpinner.setValue(0.0); dupPctSpinner.setValue(0.0); corruptPctSpinner.setValue(0.0); minDelaySpinner.setValue(0); maxDelaySpinner.setValue(0); }
        }
        updateLiveFaultLayer();
    }

    private NetworkConditions readConfiguredConditions() {
        double loss = ((Number) lossPctSpinner.getValue()).doubleValue() / 100.0;
        double dup = ((Number) dupPctSpinner.getValue()).doubleValue() / 100.0;
        double corrupt = ((Number) corruptPctSpinner.getValue()).doubleValue() / 100.0;
        long minD = ((Number) minDelaySpinner.getValue()).longValue();
        long maxD = ((Number) maxDelaySpinner.getValue()).longValue();
        return new NetworkConditions(loss, dup, corrupt, minD, maxD);
    }

    private void updateLiveFaultLayer() {
        NetworkConditions cond = readConfiguredConditions();
        boolean enabled = rdtFaultEnabledBox.isSelected();
        FaultInjectingTransmissionLayer active = activeSendFaultLayer;
        if (active != null) {
            active.setConditions(cond);
            active.setEnabled(enabled);
        }
        if (enabled) {
            appendLog("[FaultInjector] Live RDT conditions set: " + cond);
        } else {
            appendLog("[FaultInjector] In-app RDT fault injection disabled.");
        }
    }

    private void applyOsNetem() {
        String iface = (String) netemIfaceCombo.getSelectedItem();
        NetworkConditions cond = readConfiguredConditions();
        try {
            OsNetemController.applyNetem(iface, cond);
            activeNetemIface = iface;
            appendLog("[OS tc netem] Applied to " + iface + ": " + cond);
            setStatus("OS tc netem active on " + iface);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Failed to apply tc netem:\n" + ex.getMessage(), "tc Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void resetOsNetem() {
        String iface = (String) netemIfaceCombo.getSelectedItem();
        try {
            OsNetemController.resetNetem(iface);
            activeNetemIface = null;
            appendLog("[OS tc netem] Reset qdisc on " + iface);
            setStatus("OS tc netem cleared on " + iface);
        } catch (Exception ex) {
            appendLog("[OS tc netem] Reset note (" + iface + "): " + ex.getMessage());
        }
    }

    private void cleanupNetemOnExit() {
        OsNetemController.stopClumsy();
        if (activeNetemIface != null && OsNetemController.isRootOnLinux()) {
            try {
                OsNetemController.resetNetem(activeNetemIface);
            } catch (Exception ignored) {
            }
        }
    }

    private void chooseClumsyExe() {
        JFileChooser chooser = new JFileChooser();
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            clumsyPathField.setText(chooser.getSelectedFile().getAbsolutePath());
        }
    }

    private void applyOsClumsy() {
        String exe = clumsyPathField.getText().trim();
        int port = 9000;
        try {
            port = Integer.parseInt(destPortField.getText().trim());
        } catch (Exception ignored) {
        }
        NetworkConditions cond = readConfiguredConditions();
        try {
            OsNetemController.applyClumsy(exe, port, cond);
            appendLog("[OS Clumsy] Launched on port " + port + ": " + cond);
            setStatus("Clumsy active on port " + port);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Failed to launch clumsy.exe:\n" + ex.getMessage(), "Clumsy Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void stopOsClumsy() {
        OsNetemController.stopClumsy();
        appendLog("[OS Clumsy] Stopped clumsy.exe.");
        setStatus("Clumsy stopped");
    }

    private void populateNetworkInterfaces() {
        List<String> names = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (iface.isUp()) {
                    names.add(iface.getName());
                }
            }
        } catch (Exception ignored) {
        }
        if (names.isEmpty()) {
            names.add("tailscale0");
        }
        names.sort((a, b) -> {
            if (a.startsWith("tailscale")) return -1;
            if (b.startsWith("tailscale")) return 1;
            return a.compareTo(b);
        });
        for (String n : names) {
            netemIfaceCombo.addItem(n);
        }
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

    private JPanel buildOptimizationsPanel() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBorder(new EmptyBorder(10, 10, 10, 10));

        JLabel header = new JLabel(
                "<html><b>Sender-Controlled RDT Optimizations</b><br>"
                + "Toggle individual optimizations on or off before starting a transfer to benchmark their impact.<br>"
                + "All controls are locked while a transfer is active so settings stay consistent for the entire send.</html>");
        panel.add(header, BorderLayout.NORTH);

        JPanel listPanel = new JPanel(new GridLayout(0, 1, 4, 6));
        listPanel.setBorder(BorderFactory.createTitledBorder("Protocol & Transport Optimizations"));

        optLargeWindowsBox.setToolTipText("Scale SR/GBN/RBUDP windows to BDP (64-512) instead of legacy 8-16.");
        optTailscaleMtuBox.setToolTipText("Cap UDP payload at 1200 B (1220 B packet) to avoid Tailscale WireGuard fragmentation; off uses 1400 B.");
        optCombinedProbeBox.setToolTipText("Piggyback FILE metadata onto the initial RTT/loss probe to save 1 RTT on startup.");
        optPassiveTelemetryBox.setToolTipText("Use live transfer RTT/loss telemetry between segments instead of running extra active probes.");
        optSrCongestionBox.setToolTipText("Enable Slow Start / AIMD congestion control and 4-SACK Fast Retransmit in Selective Repeat.");
        optSrSackBatchingBox.setToolTipText("Send SACK bitmasks and batch SR ACKs (every 16 packets / 4 ms) instead of 1-for-1 cumulative ACKs.");
        optRbudpSubBatchingBox.setToolTipText("Split large RBUDP segments into 512-packet sub-batches to bound bitmap size and recovery latency.");

        listPanel.add(optLargeWindowsBox);
        listPanel.add(optTailscaleMtuBox);
        listPanel.add(optCombinedProbeBox);
        listPanel.add(optPassiveTelemetryBox);
        listPanel.add(optSrCongestionBox);
        listPanel.add(optSrSackBatchingBox);
        listPanel.add(optRbudpSubBatchingBox);

        JPanel centerWrap = new JPanel(new BorderLayout(8, 8));
        centerWrap.add(listPanel, BorderLayout.NORTH);

        JPanel btnBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        enableAllOptsBtn.addActionListener(e -> setAllOptimizationBoxes(true));
        disableAllOptsBtn.addActionListener(e -> setAllOptimizationBoxes(false));
        btnBar.add(enableAllOptsBtn);
        btnBar.add(disableAllOptsBtn);
        btnBar.add(optLockLabel);
        centerWrap.add(btnBar, BorderLayout.CENTER);

        panel.add(centerWrap, BorderLayout.CENTER);
        return panel;
    }

    private void setAllOptimizationBoxes(boolean selected) {
        optLargeWindowsBox.setSelected(selected);
        optTailscaleMtuBox.setSelected(selected);
        optCombinedProbeBox.setSelected(selected);
        optPassiveTelemetryBox.setSelected(selected);
        optSrCongestionBox.setSelected(selected);
        optSrSackBatchingBox.setSelected(selected);
        optRbudpSubBatchingBox.setSelected(selected);
    }

    private OptimizationConfig readOptimizationConfig() {
        return new OptimizationConfig(
                optLargeWindowsBox.isSelected(),
                optTailscaleMtuBox.isSelected(),
                optCombinedProbeBox.isSelected(),
                optPassiveTelemetryBox.isSelected(),
                optSrCongestionBox.isSelected(),
                optSrSackBatchingBox.isSelected(),
                optRbudpSubBatchingBox.isSelected()
        );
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
