<style>
@page {
  size: letter landscape;
  margin: 0.45in;
}
body {
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Arial, sans-serif;
  font-size: 10pt;
  line-height: 1.4;
  color: #1f2937;
}
h1 { font-size: 16pt; margin-bottom: 4px; color: #111827; }
h2 { font-size: 12pt; margin-top: 14px; margin-bottom: 6px; color: #1e3a8a; border-bottom: 1px solid #cbd5e1; padding-bottom: 2px; }
table {
  width: 100%;
  border-collapse: collapse;
  table-layout: fixed;
  font-size: 8.5pt;
  margin-top: 6px;
}
th, td {
  border: 1px solid #cbd5e1;
  padding: 5px 6px;
  vertical-align: top;
  overflow-wrap: anywhere;
  word-break: break-word;
}
th {
  background-color: #e2e8f0;
  color: #0f172a;
  font-weight: 600;
  text-align: left;
}
tr:nth-child(even) td { background-color: #f8fafc; }
tr { page-break-inside: avoid; }
thead { display: table-header-group; }
th:nth-child(1), td:nth-child(1) { width: 3%; text-align: center; }
th:nth-child(2), td:nth-child(2) { width: 6%; }
th:nth-child(3), td:nth-child(3) { width: 8%; }
th:nth-child(4), td:nth-child(4) { width: 11%; }
th:nth-child(5), td:nth-child(5) { width: 17%; }
th:nth-child(6), td:nth-child(6) { width: 17%; }
th:nth-child(7), td:nth-child(7) { width: 7%; }
th:nth-child(8), td:nth-child(8) { width: 19%; }
th:nth-child(9), td:nth-child(9) { width: 12%; font-size: 7.5pt; }
code {
  font-family: Consolas, "Courier New", monospace;
  font-size: 8pt;
  background: #f1f5f9;
  padding: 1px 3px;
  border-radius: 3px;
}
</style>

# Mid-Project Check-In & Process Log

**Project:** Adaptive Reliable File Transfer Simulation and Client over UDP  
**Course:** ECE:3540 Communication Networks
**Team:** `Team 54` \
**Members:** Liam Anson, Gabriel Jentel  
**AI tools used:** Antigravity

---

## Mid-Project Check-In Progress Summary

We have implemented the core simulation framework, seven reliable data transfer (RDT) protocols over UDP (`Stop-and-Wait`, `Go-Back-N`, `Selective Repeat`, `Hybrid FEC + SR`, `NACK-Based`, `Reliable Blast UDP`, and `TCP-Like Reno`), an automated CSV benchmark suite (`BenchmarkRunner`), a `ProtocolSelector` that switches protocols per segment mid-transfer based on live RTT/jitter/loss telemetry, and both CLI (`app.FileTransferClient`) and Swing GUI (`app.FileTransferUI`) applications. The GUI includes **Send File**, **Receive File**, **Network Emulation** (in-app UDP fault injection plus Linux `tc netem` and Windows `clumsy.exe` integration), and **Optimizations** (sender-controlled pre-transfer toggles locked mid-send) tabs, as well as a **Diagnostic: RDT vs TCP** comparison mode. All three automated test suites (`test.SimulationTest`, `test.RdtProtocolTest`, and `test.AdaptiveClientTest`) pass, and we have begun cross-network testing over Tailscale.


## ARDT Client Screenshots
![Send File UI.png](Mid%20Project%20Images%2FSend%20File%20UI.png)
![Receive File UI.png](Mid%20Project%20Images%2FReceive%20File%20UI.png)
![Network Emulation UI.png](Mid%20Project%20Images%2FNetwork%20Emulation%20UI.png)
![Optimizations UI.png](Mid%20Project%20Images%2FOptimizations%20UI.png)

## ARDT Logs (From beating windows TCP)
```
=== Listening on UDP & TCP port 9000 (saving to C:\Users\Liama\Downloads\Networks-Open-Choice-Project\received_files) ===
[AdaptiveReceiver] Incoming transfer 'Vizard Lifeguarding project analyses.zip' (308.22 MB)
[AdaptiveReceiver] Segment 0 using Reliable Blast UDP (win=256)
[RDT Complete] Saved 'C:\Users\Liama\Downloads\Networks-Open-Choice-Project\received_files\Vizard Lifeguarding project analyses.zip' (323193967 bytes) in 24685 ms (12785.87 KB/s) from /100.95.117.55:47204 | Segments: 10 | Protocols: [Reliable Blast UDP, Selective Repeat, Go-Back-N, Hybrid FEC + SR] | SHA-256: PASS (4cba04b00cae844f5f1cfa3a9b400464685bf9b552558aeb9ba57f2869315e09)
[TCP Baseline] Incoming 'Vizard Lifeguarding project analyses.zip' (308.22 MB) from 100.95.117.55:42418
[TCP Baseline] Saved 'C:\Users\Liama\Downloads\Networks-Open-Choice-Project\received_files\tcp_Vizard Lifeguarding project analyses.zip' (323193967 bytes) in 24727 ms (12764.15 KB/s) | SHA-256: PASS (4cba04b00cae844f5f1cfa3a9b400464685bf9b552558aeb9ba57f2869315e09)
[AdaptiveReceiver] Incoming transfer 'Vizard Lifeguarding project analyses.zip' (308.22 MB)
[AdaptiveReceiver] Segment 0 using Selective Repeat (win=512)
[RDT Complete] Saved 'C:\Users\Liama\Downloads\Networks-Open-Choice-Project\received_files\Vizard Lifeguarding project analyses.zip' (323193967 bytes) in 20839 ms (15145.60 KB/s) from /100.95.117.55:39063 | Segments: 10 | Protocols: [Selective Repeat, Go-Back-N] | SHA-256: PASS (4cba04b00cae844f5f1cfa3a9b400464685bf9b552558aeb9ba57f2869315e09)
[TCP Baseline] Incoming 'Vizard Lifeguarding project analyses.zip' (308.22 MB) from 100.95.117.55:48956
[TCP Baseline] Saved 'C:\Users\Liama\Downloads\Networks-Open-Choice-Project\received_files\tcp_Vizard Lifeguarding project analyses.zip' (323193967 bytes) in 17192 ms (18358.49 KB/s) | SHA-256: PASS (4cba04b00cae844f5f1cfa3a9b400464685bf9b552558aeb9ba57f2869315e09)
[AdaptiveReceiver] Incoming transfer 'rdt_diagnostic_log.txt' (5.3 KB)
[AdaptiveReceiver] Segment 0 using NACK-Based (win=512)
[RDT Complete] Saved 'C:\Users\Liama\Downloads\Networks-Open-Choice-Project\received_files\rdt_diagnostic_log.txt' (5473 bytes) in 130 ms (41.11 KB/s) from /100.95.117.55:42690 | Segments: 1 | Protocols: [NACK-Based] | SHA-256: PASS (c40b6deb050ad3c61b21f04b3f57d282f9319c6a7c71e628b5d2b23b5f3a65b8)
=== Starting Diagnostic RDT vs TCP Send: Vizard Lifeguarding project analyses.zip (308.22 MB) -> liam-a-laptop:9000 (Mode: AUTO, Segment: AUTO) ===
[AdaptiveSender] Combined FILE+Probe: NetworkMetrics[rtt=77.3ms, jitter=0.5ms, loss=0.0%, rto=161ms] | Segment size: 32.00 MB
[AdaptiveSender] Seg 0 (32.00 MB): Selected NACK-Based (win=512, rto=161ms) [high RTT (77.3ms) & clean link -> NACK-Based avoids ACK-window stalls]
[AdaptiveSender] Seg 1 (32.00 MB): SWITCH NACK-Based -> Hybrid FEC + SR | NetworkMetrics[rtt=80.7ms, jitter=0.5ms, loss=6.5%, rto=166ms] [moderate loss (6.5%) & RTT 80.7ms -> Hybrid FEC+SR recovers single drops in 0 RTT]
[AdaptiveSender] Seg 2 (32.00 MB): SWITCH Hybrid FEC + SR -> Selective Repeat | NetworkMetrics[rtt=8.5ms, jitter=9.9ms, loss=0.0%, rto=88ms] [balanced general-purpose link -> Selective Repeat (SACK)]
[AdaptiveSender] Seg 7 (32.00 MB): SWITCH Selective Repeat -> Go-Back-N | NetworkMetrics[rtt=10.7ms, jitter=10.6ms, loss=0.0%, rto=95ms] [low-jitter ordered link (rtt=10.7ms, loss=0.0%) -> Go-Back-N]
[AdaptiveSender] Seg 8 (32.00 MB): SWITCH Go-Back-N -> Selective Repeat | NetworkMetrics[rtt=20.6ms, jitter=26.5ms, loss=0.0%, rto=174ms] [elevated jitter (26.5ms) -> Selective Repeat (SACK) prevents GBN reordering collapse]
[RDT Complete] 323193967 bytes in 14198 ms (22229.83 KB/s) | SHA-256: 4cba04b00cae844f5f1cfa3a9b400464685bf9b552558aeb9ba57f2869315e09
[TCP Baseline] Connecting to liam-a-laptop:9000 to send 'Vizard Lifeguarding project analyses.zip' (308.22 MB)...

==================== DIAGNOSTIC COMPARISON (RDT vs OS TCP) ====================
File: Vizard Lifeguarding project analyses.zip | Size: 308.22 MB (323193967 bytes)
RDT Mode: AUTO               | Protocols Used: [NACK-Based, Hybrid FEC + SR, Selective Repeat, Go-Back-N]
-------------------------------------------------------------------------------
[UDP RDT]  Duration:   14198 ms | Throughput:  22229.83 KB/s | Segments: 10
Orig Pkts: 276396 | Retransmissions: 3170 (1.13%) | ErrTime: 71544 ms
SHA-256: 4cba04b00cae844f5f1cfa3a9b400464685bf9b552558aeb9ba57f2869315e09
[OS TCP]   Duration:   23978 ms | Throughput:  13162.86 KB/s | Integrity: PASS
SHA-256: 4cba04b00cae844f5f1cfa3a9b400464685bf9b552558aeb9ba57f2869315e09
-------------------------------------------------------------------------------
Comparison: RDT took 0.59x TCP time (168.9% of TCP throughput)
CSV: Vizard Lifeguarding project analyses.zip,323193967,AUTO,14198,22229.83,276396,3170,1.13,71544,23978,13162.86,true
===============================================================================
```

---

## Process Log

**Phase:** `Topic`, `Design`, `Coding`, `Debugging`, `Evidence`, `Report`, `Presentation`  
**Decision:** `Accept`, `Modify`, `Reject`, or `Investigate`  

| # | Date | Phase | Resource | What we asked or looked for | What we got | Decision | What we did and why | Chat file |
|---|---|---|---|---|---|---|---|---|
| 1 | Nov 22 | Topic | Kurose & Ross (2.7, 3.2–3.5) | Course concepts for custom UDP RDT, multiplexing, and congestion/pipelined recovery | Foundations for Stop-and-Wait, GBN, SR, and UDP socket programming | n/a | Scoped the project to compare RDT protocols in simulation and build an adaptive UDP file transfer client | None |
| 2 | Nov 30 | Design / Coding | Java `DatagramSocket` Docs & Textbook 3.3–3.4 | How to abstract real UDP sockets and an in-memory faulty channel behind one interface | `TransmissionLayer` interface design with `NetworkTransmissionLayer` and `SimulatedTransmissionLayer` | n/a | Built `TransmissionLayer`, `NetworkConditions`, `SimulationStats`, and `SimulationTest` to validate loss, delay, jitter, corruption, and duplication | None |
| 3 | Dec 01 | Coding | Textbook 3.4–3.5 & Antigravity | Implementing all 7 RDT protocols and an automated benchmark sweep | Implementations of Stop-and-Wait, GBN, SR, Hybrid XOR FEC+SR, NACK-Based, RBUDP, TCP-Like Reno, and `BenchmarkRunner` | Modify | Kept clean per-protocol `RdtSender`/`RdtReceiver` interfaces, fixed `TcpLikeSender` cumulative-ACK RTT poisoning and `NackSender` FIN retry cap, and verified all 7 in `RdtProtocolTest` | `T54_Antigravity_2026-12-01_protocols-benchmarks.pdf` |
| 4 | Dec 01 | Evidence / Design | `benchmark_results.csv` & Antigravity | Which protocol performs best under clean high-RTT, moderate loss, harsh loss, and asymmetric loss | 4-sweep empirical CSV results across latency, loss, jitter, and asymmetric paths | Investigate | Used the measured data to design `ProtocolSelector` thresholds (e.g., `NACK-Based` on clean high-RTT, `Hybrid FEC + SR` on moderate loss, `RBUDP` on high loss) | `T54_Antigravity_2026-12-01_protocols-benchmarks.pdf` |
| 5 | Dec 01 | Coding | Antigravity | Building the adaptive client, CLI, Swing UI, and OS TCP baseline comparison | `AdaptiveTransferSender`/`Receiver`, `FileTransferClient`, `FileTransferUI`, `TcpBaselineTransfer`, and `AdaptiveClientTest` | Modify | Added streaming disk I/O, `PassiveTelemetryLayer` for zero-overhead RTT/jitter tracking, and side-by-side `Diagnostic: RDT vs TCP` logging | `T54_Antigravity_2026-12-01_adaptive-ui.pdf` |
| 6 | Dec 02 | Debugging | Tailscale test logs & Antigravity | Why UDP RDT lagged behind OS TCP over Tailscale (reordering, fragmentation, slow startup) | Identified 1280B Tailscale WireGuard MTU fragmentation, 1-RTT probe overhead, GBN reordering storms, and small windows | Modify | Set payload cap to `1200 B`, combined `FILE` + probe into 1 RTT, raised SR windows/SACK batching + AIMD/fast-retransmit, sub-batched RBUDP to 512 packets, and restricted GBN to jitter `< 4 ms` | `T54_Antigravity_2026-12-02_tailscale-tuning.pdf` |
| 7 | Dec 02 | Coding / Debugging | Antigravity & Linux `tc netem` / Windows `clumsy` docs | How to inject packet loss/delay into both UDP RDT and OS TCP during live comparisons | `FaultInjectingTransmissionLayer` (in-app UDP) + `OsNetemController` (`tc netem` on Linux, `clumsy.exe` CLI on Windows) | Modify | Added a **Network Emulation** tab to `FileTransferUI`; discovered Windows `clumsy` requires an Administrator shell and Linux `sudo` hides `$HOME` files unless run with `sudo -E env HOME=$HOME` | `T54_Antigravity_2026-12-02_os-emulation.pdf` |
| 8 | Dec 03 | Coding | Antigravity | How to benchmark individual optimizations cleanly from the UI without mid-transfer state bugs | `OptimizationConfig` record wired through `AdaptiveTransferSender`, `ProtocolSelector`, `RdtFactory`, SR, and RBUDP | Accept | Added a sender-controlled **Optimizations** tab with 7 toggles and `Enable All`/`Disable All` presets, locked while a send is active | `T54_Antigravity_2026-12-03_optimizations-ui.pdf` |
| 9 | Dec 03 | Design / Coding | Antigravity | Organizing 43 flat files in `rdt/src/` for easier navigation and IDE support | Grouped into 6 Java packages (`core`, `transport`, `protocols`, `adaptive`, `app`, `test`) and updated `README.md` | Accept | Reorganized with `git mv`, recompiled cleanly into `bin/`, and re-verified `SimulationTest`, `AdaptiveClientTest`, and `RdtProtocolTest` | `T54_Antigravity_2026-12-03_package-refactor.pdf` |

---

## Draft Reflection (In Progress for Final Report)

1. **What did you know about your topic at the start?**  
   We knew the textbook concepts of Stop-and-Wait, Go-Back-N, Selective Repeat, and TCP congestion control, and had basic experience with sockets, but had not built or benchmarked multiple RDT protocols over real UDP across WAN/VPN links.
2. **What new concepts or skills did you learn, and what surprised you?**  
   We learned how much real-world network factors—such as Tailscale's 1280 B WireGuard MTU, Wi-Fi jitter triggering Go-Back-N reordering storms, and kernel level TCP pacing vs. user UDP burst drops affect protocol throughput compared to textbook models.
3. **What was the hardest challenge, and how did you work through it?**  
   Diagnosing why our adaptive UDP client initially lost to OS TCP on Tailscale and why in-app fault injection did not affect the OS TCP diagnostic baseline. We solved the first by profiling packet sizes, ACK batching, and RTT jitter thresholds, and the second by integrating OS-level `tc netem` (Linux) and `clumsy` (Windows) alongside our in-app UDP fault injector.
4. **If you used AI: where did it help most, and where was it wrong or unhelpful?**  
   AI helped most in rapidly scaffolding the 7 protocol variants, Swing UI tabs, and benchmark harness, as well as brainstorming optimization hypotheses. However, we had to validate everything with assertions, loopbacks, and real Tailscale runs—catching issues like cumulative-ACK RTT poisoning in `TcpLikeSender`, overly aggressive GBN selection under Wi-Fi jitter, and OS-permission caveats for `sudo` and `clumsy.exe`.
5. **How did your understanding change during the project?**  
   *(To be completed after final Tailscale/emulation experiments and Wireshark evidence collection.)*
6. **What would you do differently with more time, and what might you explore next?**  
   *TBD*
