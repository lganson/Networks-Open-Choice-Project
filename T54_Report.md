# Adaptive Reliable Data Transfer (ARDT) Over UDP: Protocol Benchmarking and Live Switching Across Tailscale WANs

*An adaptive Java file transfer system and network-emulation testbed that dynamically switches between seven reliable data transfer (RDT) protocols over UDP based on live link telemetry and outperforms OS TCP by 5×–21× under packet loss.*

| Field | Details |
| :--- | :--- |
| **Team number** | `T54` |
| **Member 1** | Liam Anson, `[liam-anson@uiowa.edu]` *(confirm/update)* |
| **Member 2 (if any)** | Gabriel Jentel, `[gabriel-jentel@uiowa.edu]` *(confirm/update)* |
| **Submission date** | December 9, 2026 |
| **Used AI?** | Yes (Antigravity) |

---

## 1. Introduction and Course Concepts

### 1.1 Project idea
Our project implements an **Adaptive Reliable Data Transfer (ARDT)** file-transfer client and simulation testbed in Java over UDP. Instead of relying on a single fixed transport mechanism, the system splits files into segments, measures live link RTT, jitter, and loss via an in-band probe and zero-overhead passive telemetry, and dynamically selects the best RDT protocol per segment (`Stop-and-Wait`, `Go-Back-N`, `Selective Repeat`, `Hybrid XOR FEC + SR`, `NACK-Based`, `Reliable Blast UDP`, or `TCP-Like Reno`). We evaluate all protocols and our adaptive selector (`AUTO`) against kernel `OS_TCP` across both an in-memory discrete-event channel simulator and real cross-OS Tailscale VPN transfers (Linux ↔ Windows) with OS-level impairment (`tc netem` and `clumsy.exe`).

### 1.2 Why we chose it
We wanted to see how textbook transport-layer reliability mechanisms behave outside of diagrams when exposed to real WireGuard/Tailscale MTU limits, Wi-Fi jitter, and packet loss. Specifically, we wanted to learn why standard TCP collapses under moderate-to-high packet loss and whether an adaptive UDP-based protocol selector could match or exceed OS TCP without sacrificing 100% byte-for-byte integrity.

### 1.3 Course concepts

| Course concept | Textbook section | How our project uses it |
| :--- | :--- | :--- |
| **UDP (Connectionless Transport)** | 3.3 | `NetworkTransmissionLayer` sends and receives all data, probe, and control packets over `DatagramSocket` with a `1200 B` payload cap to avoid Tailscale/WireGuard fragmentation. |
| **Principles of Reliable Data Transfer (RDT)** | 3.4 | Implements Stop-and-Wait (`rdt3.0`), Go-Back-N (`GbnSender`/`GbnReceiver`), and Selective Repeat (`SrSender`/`SrReceiver` with SACK bitmasks and 4-SACK fast retransmit). |
| **Error Detection (Checksums / Integrity)** | 3.3 / 3.4.1 | Every `Packet` carries a CRC32 checksum verified on receipt, and `AdaptiveTransferSender`/`Receiver` verify end-to-end file integrity with `SHA-256`. |
| **RTT Estimation & Adaptive RTO** | 3.5.3 | `NetworkProber` and `PassiveTelemetryLayer` measure RTT and jitter (`mean + 4*jitter`, floored at `60 ms`) to set segment RTOs without manual tuning. |
| **Pipelining, Windowing & BDP Scaling** | 3.4.2–3.4.4 | `ProtocolSelector` scales window sizes (`64–512` packets) to fill the bandwidth-delay product on high-RTT links, preventing window stalls. |
| **TCP Congestion Control (AIMD / Reno)** | 3.5–3.7 | `TcpLikeSender` implements Slow Start, Congestion Avoidance, and 3-dup-ACK fast retransmit, and `TcpBaselineTransfer` benchmarks kernel `OS_TCP` side-by-side. |

---

## 2. Design and Implementation

### 2.1 How it works
1. **Control & Probe Handshake:** `AdaptiveTransferSender` sends a combined `FILE:<name>:<bytes>:<sha256>` `SYN` (`seq = -1000`) alongside probe packets (`seq = -10001..-10010`) so `NetworkProber` measures initial RTT, jitter, and loss in 1 RTT.
2. **Per-Segment Protocol Selection:** For each file segment (`256 KB`–`2 MB` depending on file size), `ProtocolSelector` chooses the protocol and BDP-scaled window size from live `NetworkMetrics` (e.g., `Selective Repeat` on balanced clean links, `NACK-Based` on high-RTT clean links, `Hybrid FEC + SR` on moderate loss/jitter, and `RBUDP` on heavy loss `>= 12%`).
3. **Segment Transfer & Passive Telemetry:** `RdtFactory` instantiates the chosen sender/receiver pair over `PassiveTelemetryLayer`, which observes RTT, jitter, and retransmission rate on normal `DATA`/`ACK` traffic with zero extra probe packets.
4. **Streaming Assembly & Verification:** `AdaptiveTransferReceiver` writes verified segments directly to disk in constant memory, resets cleanly if a new `FILE:` arrives after an aborted session, and checks the final `SHA-256` digest upon receiving `DONE:`.

```mermaid
flowchart LR
    S["AdaptiveTransferSender (CLI / Swing UI / Test Runner)"] -->|"1. Combined FILE + Probe SYN (-1000, -10001..)"| N["Network / Simulated Channel (tc netem / clumsy / Tailscale)"]
    N -->|"2. Probe & Control ACKs"| S
    S -->|"3. SEG:i:PROTO:WIN + DATA"| N
    N -->|"4. SACK / NACK / Missing-List"| S
    N --> R["AdaptiveTransferReceiver (serve loop, UDP+TCP :9000)"]
    R -->|"5. Stream to disk + SHA-256 verify"| D[("received_files/")]
```
**Figure 1:** *End-to-end architecture of the Adaptive Reliable Data Transfer (ARDT) sender, channel/impairment layer, and continuous receiver.*

### 2.2 Tools and technologies

| Tool, language, or platform | What we used it for |
| :--- | :--- |
| **Java 17+ (`DatagramSocket`, `ServerSocket`, Swing)** | Core RDT protocols, adaptive sender/receiver, CLI (`FileTransferClient`), and GUI (`FileTransferUI`). |
| **Tailscale (WireGuard mesh VPN)** | Real WAN/Wi-Fi transport between our Linux laptop and Windows desktop across NATs. |
| **Linux `tc netem` & Windows `clumsy.exe`** | OS-level delay, jitter, loss, duplication, and corruption applied to both UDP RDT and `OS_TCP`. |
| **Python 3 (`analyze_logs.py`)** | Automated parsing of `summary.csv`, `segments.csv`, and run logs into Markdown/CSV paper tables. |
| **Wireshark** | Packet-level inspection of UDP bursts, Tailscale MTU sizing, and TCP stalls *(add captures if collected)*. |

### 2.3 Key design decision

| Decision | Options considered | Why we chose it |
| :--- | :--- | :--- |
| **Per-segment protocol switching over UDP behind a shared `TransmissionLayer` interface** | (1) Single fixed UDP protocol (e.g., only SR); (2) Raw OS TCP tuning; (3) Per-segment adaptive switching over UDP | No single RDT protocol wins in every regime: `NACK-Based` and `SR` excel on clean/high-RTT links, `Hybrid FEC + SR` minimizes retransmissions under moderate loss, and `RBUDP` dominates at `15%` loss. Switching per segment behind `TransmissionLayer` lets the same protocol code run in both deterministic simulation and real Tailscale UDP, and automatically adapts as link conditions change. |

### 2.4 How to run it
1. **Compile:**
   ```bash
   mkdir -p bin && javac -d bin $(find rdt/src -name "*.java")
   ```
   *(On Windows PowerShell: `javac -d bin (Get-ChildItem -Path rdt\src -Recurse -Filter *.java).FullName`)*
2. **Start continuous receiver (UDP RDT + OS TCP on port 9000):**
   ```bash
   java -cp bin app.FileTransferClient serve 9000 ./received_files
   ```
3. **Run automated Tailscale experiment suite (excluding GBN timeouts under loss):**
   ```powershell
   .\run_tailscale_suite.ps1 <receiver-tailscale-ip> --size-mb 16 --trials 3 --skip-mode GO_BACK_N
   ```
4. **Analyze logs for the report:**
   ```bash
   python analyze_logs.py <suite_dir> --brief --export-dir paper_tables
   ```

---

## 3. Network Evidence

*(Note: Insert Wireshark screenshots in Figures 2–4 if you capture the targeted subset, or pair these summary tables with terminal/log screenshots from `suite_console.log` and `FileTransferUI`.)*

### 3.1 Evidence 1: Protocol & OS TCP Comparison — Linux → Windows (`tailscale_suite_20261207_174129`, 8 MB, `tc netem`)

*[Insert screenshot of `analyze_logs.py` output / Wireshark throughput graph for Linux → Windows]*  
**Figure 2:** *Median throughput (`KB/s`) and completion rates across 5 Tailscale conditions (`8 MB` payload, 3 trials).*

| Condition | `OS_TCP` (OK) | `AUTO` (OK) | Best RDT (OK) | `AUTO` vs `OS_TCP` | Best RDT vs `OS_TCP` |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `clean` | 21,903.74 (3/3) | 5,234.50 (3/3) | `NACK_BASED`: 8,350.66 (3/3) | 0.24× | 0.38× |
| `wan_latency_60ms` | 854.94 (3/3) | 670.54 (3/3) | `HYBRID_FEC_SR`: 992.49 (3/3) | 0.78× | **1.16×** |
| `mild_loss_3pct` | 193.67 (3/3) | 1,011.98 (3/3) | `RBUDP`: 1,167.45 (3/3) | **5.23×** | **6.03×** |
| `moderate_loss_8pct` | 64.61 (3/3) | 567.98 (3/3) | `NACK_BASED`: 585.94 (3/3) | **8.79×** | **9.07×** |
| `harsh_loss_15pct` | 27.94 (2/4) | 379.03 (3/3) | `HYBRID_FEC_SR`: 454.61 (3/3) | **13.57×** | **16.27×** |

| Field | Explanation |
| :--- | :--- |
| **What it shows** | On a clean link, kernel `OS_TCP` leads (`21.9 MB/s`). Once `3%–15%` packet loss is applied via `tc netem`, `OS_TCP` collapses via AIMD/CUBIC backoff (and times out on 2/4 runs at `15%`), while `AUTO` achieves **5.23×–13.57×** higher throughput with 100% completion and `HYBRID_FEC_SR` reaches **16.27×** at `15%` loss. Meanwhile, `TCP_LIKE` mirrors `OS_TCP`'s collapse (`35.39 KB/s` at `15%`), confirming the gain comes from protocol design rather than UDP itself. |
| **Course concept** | TCP congestion control / AIMD throughput collapse under random loss (3.7), Selective Repeat, FEC, and RBUDP recovery (3.4). |
| **Limits** | `GO_BACK_N` was capped at a `600 s` timeout (`0/5` under latency/loss) because full-window retransmissions made 8 MB transfers take hours; `3` trials per configuration. |

### 3.2 Evidence 2: Cross-OS Symmetry & Optimization Ablation — Windows → Linux (`tailscale_suite_20261209_131853`, 16 MB, `clumsy.exe`)

*[Insert screenshot of `analyze_logs.py` Part A/B output for Windows → Linux]*  
**Figure 3:** *Reverse-direction Tailscale sweep (`16 MB` payload, 5 trials, `--skip-mode GO_BACK_N`) achieving 259/272 (95.2%) completion.*

| Condition | `OS_TCP` (OK) | `AUTO` (OK) | Best RDT (OK) | `AUTO` vs `OS_TCP` | Best RDT vs `OS_TCP` |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `clean` | 33,851.24 (5/5) | 25,362.23 (5/5) | `NACK_BASED`: 43,229.55 (5/5) | 0.75× | **1.28×** |
| `wan_latency_60ms` | 492.59 (5/5) | 1,152.59 (5/5) | `NACK_BASED`: 2,927.81 (5/5) | **2.34×** | **5.94×** |
| `mild_loss_3pct` | 116.68 (5/5) | 658.47 (5/5) | `NACK_BASED`: 1,453.51 (5/5) | **5.64×** | **12.46×** |
| `moderate_loss_8pct` | 58.33 (5/5) | 372.14 (5/5) | `NACK_BASED`: 1,074.01 (5/5) | **6.38×** | **18.41×** |
| `harsh_loss_15pct` | 38.38 (5/7) | 384.78 (5/5) | `NACK_BASED`: 839.69 (5/5) | **10.03×** | **21.88×** |

| Field | Explanation |
| :--- | :--- |
| **What it shows** | With `16 MB` (`2 MB` segments) and a faster Windows sender, `NACK_BASED` beat `OS_TCP` even on `clean` (**1.28×**) and reached **21.88×** at `15%` loss (where `OS_TCP` timed out `2/7` times and `TCP_LIKE` failed `0/10`). In Part B ablation (`moderate_loss_8pct`, `all_on` = `479.37 KB/s`), disabling large windows (`-87.4%`), all optimizations (`-59.6%`), `1200 B` MTU (`-34.5%`), SACK batching (`-31.4%`), combined probe (`-30.3%`), RBUDP sub-batching (`-30.3%`), or SR AIMD/fast-retx (`-26.0%`) all degraded throughput substantially. |
| **Course concept** | Bandwidth-Delay Product window scaling (3.4 / 3.5), MTU fragmentation avoidance (3.3), and SACK/NACK efficiency. |
| **Limits** | Windows `clumsy.exe` applied delay/loss differently than Linux `tc netem` (producing ~`152.8 ms` RTT at `60 ms` vs. `73.5 ms` on Linux), which shifted `AUTO` toward `HYBRID_FEC_SR` (`59.4%` at `8%` loss) instead of `RBUDP`. |

### 3.3 Evidence 3: Live Mid-Transfer Protocol Switching (`308.22 MB` Diagnostic Run & `AUTO` Telemetry)

```text
[AdaptiveSender] Combined FILE+Probe: NetworkMetrics[rtt=77.3ms, jitter=0.5ms, loss=0.0%, rto=161ms] | Segment size: 32.00 MB
[AdaptiveSender] Seg 0 (32.00 MB): Selected NACK-Based (win=512, rto=161ms) [high RTT (77.3ms) & clean link -> NACK-Based avoids ACK-window stalls]
[AdaptiveSender] Seg 1 (32.00 MB): SWITCH NACK-Based -> Hybrid FEC + SR | NetworkMetrics[rtt=80.7ms, jitter=0.5ms, loss=6.5%, rto=166ms]
[AdaptiveSender] Seg 2 (32.00 MB): SWITCH Hybrid FEC + SR -> Selective Repeat | NetworkMetrics[rtt=8.5ms, jitter=9.9ms, loss=0.0%, rto=88ms]
[AdaptiveSender] Seg 7 (32.00 MB): SWITCH Selective Repeat -> Go-Back-N | NetworkMetrics[rtt=10.7ms, jitter=10.6ms, loss=0.0%, rto=95ms]
[AdaptiveSender] Seg 8 (32.00 MB): SWITCH Go-Back-N -> Selective Repeat | NetworkMetrics[rtt=20.6ms, jitter=26.5ms, loss=0.0%, rto=174ms]
Comparison: RDT took 0.59x TCP time (168.9% of TCP throughput) | 22,229.83 KB/s vs 13,162.86 KB/s
```
**Figure 4:** *Live `AUTO` protocol switching during a `308.22 MB` Tailscale transfer (`PROGRESS_LOG.md`), beating `OS_TCP` by `1.69×`.*

| Field | Explanation |
| :--- | :--- |
| **What it shows** | As live RTT, jitter, and loss fluctuated mid-transfer, `AUTO` switched dynamically (`NACK-Based` → `Hybrid FEC + SR` → `Selective Repeat` → `Go-Back-N` → `Selective Repeat`) without dropping a byte (`SHA-256` PASS). Across the full `20261209_131853` suite, `AUTO` similarly shifted from `68.5%` `Selective Repeat` / `27.0%` `NACK-Based` on `clean` to `59.4%` `Hybrid FEC + SR` at `8%` loss and `97.5%` `RBUDP` at `15%` loss. |
| **Course concept** | Dynamic protocol adaptation from passive RTT/jitter/loss estimation (3.4–3.5). |
| **Limits** | Segment-level switching only adapts at segment boundaries (`256 KB`–`32 MB`), not mid-segment. |

### 3.4 Evidence 4: Bidirectional Wireshark Capture (`Wireshark capture.pcapng` / `tailscale_suite_20261209_204118`, 8 MB)

*[Insert Wireshark I/O Graph or `tshark` conversation screenshot from `Wireshark capture.pcapng`]*  
**Figure 5:** *Bidirectional Wireshark capture (`87,581` frames, `77.1 MB`) covering all 8 transfers (`clean` and `moderate_loss_8pct` for `OS_TCP`, `AUTO`, `HYBRID_FEC_SR`, and `RBUDP`).*

| Conversation (Src Port → `:9000`) | Condition / Mode | Fwd Frames (`->`) | Rev Frames / ACKs (`<-`) | Wire Duration | Log Throughput |
|---|---|---:|---:|---:|---:|
| `TCP 55964` | `clean` / `OS_TCP` | 6,790 (8,664 kB) | 246 (9,889 B) | 0.71 s | 11,457.34 KB/s |
| `UDP 56286` | `clean` / `AUTO` | 7,076 (8,729 kB) | 532 (25 kB) | 0.83 s | 9,787.34 KB/s |
| `UDP 54526` | `clean` / `HYBRID_FEC_SR` | 8,979 (11 MB) | 7,219 (346 kB) | 1.37 s | 5,962.15 KB/s |
| `UDP 54529` | `clean` / `RBUDP` | 7,108 (8,730 kB) | **100** (4,800 B) | 0.85 s | 9,683.22 KB/s |
| `TCP 55966` | `moderate_loss_8pct` / `OS_TCP` | 6,909 (8,822 kB) | 4,295 (199 kB) | **238.39 s** | **34.23 KB/s** |
| `UDP 56075` | `moderate_loss_8pct` / `AUTO` | 8,278 (10 MB) | 6,175 (296 kB) | 48.86 s | 167.40 KB/s (4.89×) |
| `UDP 56245` | `moderate_loss_8pct` / `HYBRID_FEC_SR` | 8,705 (10 MB) | 7,687 (368 kB) | **29.11 s** | **280.75 KB/s (8.20×)** |
| `UDP 61481` | `moderate_loss_8pct` / `RBUDP` | 7,292 (8,847 kB) | **190** (12 kB) | 32.71 s | 250.05 KB/s (7.30×) |

| Field | Explanation |
| :--- | :--- |
| **What it shows** | (1) **Zero IP fragmentation:** Across all `87,581` frames (`69,341` UDP, `18,240` TCP), `0` packets were fragmented; UDP stayed `<= 1248 B` inside Tailscale's `1280 B` MTU. (2) **TCP dup-ACK & RTO collapse under `8%` loss:** `TCP 55966` triggered `1,737` `tcp.analysis.duplicate_ack` frames, `60` fast retransmissions, and `1,085` total retransmissions, stretching the 8 MB transfer to `238.39 s`. (3) **Reverse-channel ACK efficiency:** `RBUDP` needed only `100` reverse frames (`4.8 KB`) on `clean` and `190` (`12 KB`) at `8%` loss, and `AUTO` on `clean` (`96.9%` SACK-batched `SR`) needed only `532` (`25 KB`). By contrast, `HYBRID_FEC_SR` sent `7,219`–`7,687` reverse ACKs (`346–368 KB`) because `FecSrReceiver` does not yet batch SACKs—an actionable optimization for future work. |
| **Course concept** | IP fragmentation / MTU (4.3 / 3.3), TCP dup-ACKs, fast retransmit & RTO collapse (3.5 / 3.7), and SACK batching vs. blast missing-list feedback (3.4). |
| **Limits** | Single-trial (`--trials 1`) subset of `clean` and `moderate_loss_8pct` captured on the Windows Tailscale interface. |

---

## 4. What Broke and How We Fixed It

| Field | Details |
| :--- | :--- |
| **The problem** | During unattended multi-run Tailscale suites, whenever a single run failed (e.g., `GO_BACK_N` hitting the 600s timeout or `legacy_baseline` hitting SR max retries), **all subsequent UDP transfers failed with `IllegalStateException: Max retries exceeded for packet seq=-1000`**. In `tailscale_suite_20261207_132641`, 31 of 56 failures were cascading `seq=-1000` errors. |
| **The cause** | Two bugs on the continuous `serve` receiver: (1) `NetworkTransmissionLayer.readLoop()` only set `destinationAddress`/`destinationPort` when `destinationAddress == null`, and `FileTransferClient.runServerLoop()` only called `layer.resetPeer()` *after* `receiveToDirectory()` returned. When a sender crashed mid-transfer, `receiveToDirectory()` never returned, so `ACK(-1000)` for the *next* client (on a new ephemeral UDP port) was sent to the **old dead port**. (2) If a transfer aborted before `SEG:0` (`protocolsUsed.isEmpty()`), `handledCtrlSeqs` retained `-1000` and ignored the next client's `FILE:` packet. |
| **The fix** | Tagged incoming datagrams in `NetworkTransmissionLayer` with their sender `(InetAddress, port)`, added `adoptLastPeer()` (switches destination to the new peer and purges stale queued packets from the dead peer) and `replyToLastSender()`, and updated `AdaptiveTransferReceiver` to adopt the new peer and reset state whenever a `FILE:` arrives from a different peer or with a different header (`UdpRecoveryTest` added to verify both cases). |
| **What we learned** | Stateless UDP servers handling multi-packet sessions cannot pin peer state to the first packet forever; session-boundary packets (`FILE:`) must explicitly re-bind the peer endpoint and flush stale in-flight datagrams so one failed transfer cannot poison future clients. |

| Before the fix (`tailscale_suite_20261207_132641`) | After the fix (`tailscale_suite_20261207_174129` & `20261209_131853`) |
| :--- | :--- |
| `127 / 183` OK (**69.4%**); **31** cascading `seq=-1000` failures in streaks of up to 7 UDP runs after timeouts/errors. | **0** `seq=-1000` cascading failures across both suites (`156/182` = **85.7%** Linux → Win; `259/272` = **95.2%** Win → Linux); immediate 1st-attempt recovery after every timeout/error. |

---

## 5. How We Worked

### 5.1 If we used AI

| AI tool | What we used it for |
| :--- | :--- |
| **Antigravity** | Scaffolding the 7 RDT protocols, `AdaptiveTransferSender`/`Receiver`, Swing UI tabs, `OsNetemController`, `analyze_logs.py`, and debugging Tailscale performance and `seq=-1000` recovery. |

| Question | Answer |
| :--- | :--- |
| **Where AI helped most** | Rapidly implementing all 7 protocol variants behind a clean `TransmissionLayer` interface, building the automated Tailscale experiment runner + Python log analyzer, and tracing the `NetworkTransmissionLayer` ephemeral-port pinning bug across logs. |
| **Where AI was wrong or unhelpful** | Early assumptions about Tailscale MTU (`1400 B` caused fragmentation), cumulative-ACK RTT poisoning in `TcpLikeSender`, overly aggressive GBN selection under Wi-Fi jitter, and the initial `bfa46cb` recovery fix that reset `AdaptiveTransferReceiver` state without re-binding `NetworkTransmissionLayer`'s destination port. We caught these via real Tailscale runs, assertions, and log analysis. |
| **What we would ask differently** | Provide exact `summary.csv` / `suite_console.log` failure traces and OS-emulation constraints (`sudo -E`, `clumsy.exe` admin elevation) upfront before designing fixes. |

---

## 6. Reflection

**6.1 What did you know about your topic at the start?**  
We knew the textbook mechanics of Stop-and-Wait, Go-Back-N, Selective Repeat, and TCP Reno congestion control from lectures, and had basic socket programming experience, but had not built or benchmarked multiple RDT protocols over real WAN/VPN links.

**6.2 What new concepts or skills did you learn, and what surprised you?**  
We learned how strongly real-world factors—Tailscale's `1280 B` WireGuard MTU, Wi-Fi jitter triggering Go-Back-N reordering storms, OS-level `tc netem` vs. `clumsy.exe` delay symmetry, and ephemeral-port binding on UDP servers—affect throughput. We were surprised by how severely `OS_TCP` collapses under `8%–15%` loss (`28–65 KB/s`) compared to `NACK-Based` and `Hybrid FEC + SR` (`455–1,074 KB/s`).

**6.3 What was the hardest challenge, and how did you work through it?**  
Diagnosing why unattended Tailscale suites lost `30%+` of runs to `seq=-1000` cascades even after adding mid-session `FILE:` recovery. Writing `analyze_logs.py` revealed multi-run failure streaks right after `GO_BACK_N` timeouts, which led us to trace `NetworkTransmissionLayer.readLoop()` pinning the dead client's UDP port.

**6.4 If you used AI: where did it help most, and where was it wrong or unhelpful?**  
Antigravity helped most with protocol/UI scaffolding, test automation, and root-causing the port-pinning bug from logs. It was unhelpful when fixes only addressed receiver state without checking socket-level peer addressing or OS permission quirks—which we caught through live Tailscale testing and `UdpRecoveryTest`.

**6.5 How did your understanding change during the project?**  
We moved from thinking of reliability as a textbook state machine to understanding the full systems stack: framing/MTU sizing, BDP windowing, passive telemetry overhead, and crash-safe session recovery are just as important as the ARQ algorithm itself.

**6.6 What would you do differently with more time, and what might you explore next?**  
We would add an explicit `ABORT` control packet on sender timeout, support sub-segment mid-stream protocol switching, and capture full Wireshark traces comparing `1200 B` vs. `1400 B` WireGuard fragmentation and `OS_TCP` vs. `HYBRID_FEC_SR` cwnd/pacing behavior.

---

## 7. Contribution Statement (pairs only)

| Member | Main contributions |
| :--- | :--- |
| **Liam Anson** | *(Confirm/adjust)* Core RDT & adaptive architecture, Tailscale testbed (`tc netem` / `clumsy.exe`), cross-OS experiments, log analysis & recovery debugging, report sections. |
| **Gabriel Jentel** | *(Confirm/adjust)* Protocol implementation/testing, UI & diagnostic tooling, process log & documentation, report sections. |

---

## References
1. J. F. Kurose and K. W. Ross, *Computer Networking: A Top-Down Approach*, 9th ed., Pearson.
2. Oracle Java SE Documentation, `java.net.DatagramSocket` and `java.net.ServerSocket`.
3. Tailscale Documentation, *MTU and WireGuard Packet Overhead*.
4. Linux `tc-netem(8)` manual page; `clumsy` (Windows WinDivert network condition tool).

---

## Report Appendix 1: Process Log

**Phase:** `Topic`, `Design`, `Coding`, `Debugging`, `Evidence`, `Report`, `Presentation`  
**Decision:** `Accept`, `Modify`, `Reject`, or `Investigate`

| # | Date | Phase | Resource | What we asked or looked for | What we got | Decision | What we did and why | Chat file |
|---|---|---|---|---|---|---|---|---|
| 1 | Nov 22 | Topic | Kurose & Ross (2.7, 3.2–3.5) | Course concepts for custom UDP RDT and pipelined recovery | Foundations for Stop-and-Wait, GBN, SR, and UDP sockets | n/a | Scoped project to compare RDT protocols in simulation and build an adaptive UDP client | None |
| 2 | Nov 30 | Design / Coding | Java `DatagramSocket` Docs & 3.3–3.4 | How to abstract real UDP and faulty simulation behind one interface | `TransmissionLayer` with `NetworkTransmissionLayer` & `SimulatedTransmissionLayer` | n/a | Built `TransmissionLayer`, `NetworkConditions`, `SimulationStats`, and `SimulationTest` | None |
| 3 | Dec 01 | Coding | Textbook 3.4–3.5 & Antigravity | Implementing all 7 RDT protocols and benchmark sweep | 7 protocols + `BenchmarkRunner` | Modify | Fixed `TcpLikeSender` RTT poisoning and `NackSender` FIN cap; verified `RdtProtocolTest` | `T54_Antigravity_2026-12-01_protocols-benchmarks.pdf` |
| 4 | Dec 01 | Evidence / Design | `benchmark_results.csv` & Antigravity | Which protocol wins under latency, moderate/harsh/asymmetric loss | 4-sweep empirical CSV results | Investigate | Used data to tune `ProtocolSelector` thresholds | `T54_Antigravity_2026-12-01_protocols-benchmarks.pdf` |
| 5 | Dec 01 | Coding | Antigravity | Adaptive client, CLI, Swing UI, and OS TCP baseline | `AdaptiveTransferSender`/`Receiver`, `FileTransferClient`, `FileTransferUI` | Modify | Added streaming disk I/O, `PassiveTelemetryLayer`, and `Diagnostic: RDT vs TCP` | `T54_Antigravity_2026-12-01_adaptive-ui.pdf` |
| 6 | Dec 02 | Debugging | Tailscale logs & Antigravity | Why UDP RDT lagged OS TCP over Tailscale | Identified 1280B MTU fragmentation, probe RTT, GBN jitter stalls | Modify | Set `1200 B` payload cap, combined `FILE`+probe, added SACK/AIMD and RBUDP sub-batching | `T54_Antigravity_2026-12-02_tailscale-tuning.pdf` |
| 7 | Dec 02 | Coding / Debugging | Antigravity & `tc netem` / `clumsy` docs | Injecting loss/delay into both UDP RDT and OS TCP | `FaultInjectingTransmissionLayer` + `OsNetemController` | Modify | Added Network Emulation tab; documented `sudo -E` and Admin PowerShell requirements | `T54_Antigravity_2026-12-02_os-emulation.pdf` |
| 8 | Dec 03 | Coding | Antigravity | Isolating each optimization's impact in experiments | `OptimizationConfig` + Optimizations UI tab | Accept | Wired 7 toggles through sender, selector, and protocols | `T54_Antigravity_2026-12-03_optimizations-ui.pdf` |
| 9 | Dec 03 | Design / Coding | Antigravity | Organizing 43 flat files in `rdt/src/` | 6 Java packages (`core`, `transport`, `protocols`, `adaptive`, `app`, `test`) | Accept | Reorganized with `git mv`, updated `README.md`, re-verified all tests | `T54_Antigravity_2026-12-03_package-refactor.pdf` |
| 10 | Dec 07 | Debugging | Tailscale suite logs & Antigravity | Why 31 runs failed with `seq=-1000` after GBN timeouts | Found `NetworkTransmissionLayer` pinned dead peer's UDP port & `handledCtrlSeqs` blocked pre-segment retries | Accept | Added `adoptLastPeer()`, `replyToLastSender()`, queue purging, and `UdpRecoveryTest` (`seq=-1000` cascades dropped to `0`) | *(Export this chat PDF)* |
| 11 | Dec 07 | Evidence | Antigravity | Automated cross-suite analysis and paper tables | `analyze_logs.py` with `--paper` and `--export-dir` | Accept | Generated Part A, Part B ablation, and segment-mix tables across all suites | *(Export this chat PDF)* |
| 12 | Dec 09 | Evidence | `analyze_logs.py` | Full PC → Laptop (`16 MB`, `5 trials`, `clumsy.exe`) vs Laptop → PC comparison | 259/272 OK (`95.2%`), `AUTO` up to `10.03×` and `NACK_BASED` up to `21.88×` over `OS_TCP` | n/a | Synthesized cross-OS results and Part B ablation into Sections 3–4 | *(Export this chat PDF)* |

---

## Report Appendix 2: AI Chats (if you used AI)

| # | File name | Tool | Date | Topic |
|---|---|---|---|---|
| 1 | `T54_Antigravity_2026-12-01_protocols-benchmarks.pdf` | Antigravity | Dec 01 | 7 RDT protocols & benchmark sweeps |
| 2 | `T54_Antigravity_2026-12-01_adaptive-ui.pdf` | Antigravity | Dec 01 | Adaptive client, Swing UI, and OS TCP diagnostic |
| 3 | `T54_Antigravity_2026-12-02_tailscale-tuning.pdf` | Antigravity | Dec 02 | Tailscale MTU, windowing, and telemetry tuning |
| 4 | `T54_Antigravity_2026-12-02_os-emulation.pdf` | Antigravity | Dec 02 | Linux `tc netem` & Windows `clumsy.exe` integration |
| 5 | `T54_Antigravity_2026-12-03_optimizations-ui.pdf` | Antigravity | Dec 03 | `OptimizationConfig` ablation toggles & UI |
| 6 | `T54_Antigravity_2026-12-03_package-refactor.pdf` | Antigravity | Dec 03 | 6-package `rdt/src/` refactor |
| 7 | `T54_Antigravity_2026-12-09_log-analysis-and-recovery.pdf` *(export this chat)* | Antigravity | Dec 07–09 | Log analyzer, `seq=-1000` peer-recovery fix, cross-OS analysis & report |
