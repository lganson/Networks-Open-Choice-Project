# Real-Network Tailscale Testing Plan

This plan automates repeatable, unattended experiments over **Tailscale** using a **single fixed-size binary payload** (`16 MB` by default, configurable via `--size-mb`). All OS-level network impairment (`tc netem` on Linux or `clumsy.exe` on Windows) is controlled **only on the sending machine** so the receiving machine stays completely untouched throughout the entire run.

---

## 1. Machine Roles & Setup

### Receiver Machine (Untouched Between Runs)
Run either the GUI (`app.FileTransferUI` -> **Receive File** tab -> **Start Listening**) or the headless continuous server:
```bash
# Headless continuous dual-stack listener (UDP RDT + OS TCP on port 9000)
java -cp bin app.FileTransferClient serve 9000 ./received_files
```
- Stays listening across all transfers (`layer.resetPeer()` + TCP accept loop).
- Verifies SHA-256 integrity on every transfer automatically.

### Sender Machine (Root / Administrator)
Runs `test.TailscaleExperimentRunner` via the OS wrapper script:

- **Linux (recommended for `tc netem`):**
  ```bash
  chmod +x run_tailscale_suite.sh

  # 1) Quick 1-trial smoke test (~2-3 minutes)
  sudo -E env HOME=$HOME ./run_tailscale_suite.sh <receiver-tailscale-ip> --quick

  # 2) Full unattended suite (3 trials per config, ~20-40 minutes depending on WAN speed)
  sudo -E env HOME=$HOME ./run_tailscale_suite.sh <receiver-tailscale-ip> --size-mb 16 --trials 3
  ```
- **Windows (Administrator PowerShell + `clumsy.exe`):**
  ```powershell
  # Quick smoke test
  .\run_tailscale_suite.ps1 <receiver-tailscale-ip> --quick

  # Full unattended suite
  .\run_tailscale_suite.ps1 <receiver-tailscale-ip> --size-mb 16 --trials 3
  ```
- **Safety:** `OsNetemController` automatically removes `tc qdisc root` / stops `clumsy.exe` after each condition and inside a JVM shutdown hook even if you press `Ctrl+C`.

---

## 2. Test Payload
- Automatically generated once at `Logs/test_payload_<size>MB.bin` with a deterministic PRNG seed (`3540L`) so every transfer sends identical bytes (`16 MB` default = `16,777,216` bytes, or pass `--file <path>` to use your own fixed file).
- `16 MB` is large enough to trigger multi-segment adaptive switching and BDP window scaling, while finishing quickly enough to run 100+ unattended trials.

---

## 3. Experiment Matrix

### Part A — Protocol & OS TCP Comparison Across Real Tailscale Conditions
Runs **3 trials** per mode under each OS-enforced network condition (using `OptimizationConfig.defaults()`):

| Condition Name | OS Impairment Applied on Sender | What It Tests |
|---|---|---|
| `clean` | None (raw Tailscale) | Baseline Tailscale WireGuard MTU, real WAN/Wi-Fi jitter |
| `wan_latency_60ms` | `50–70 ms` one-way delay (`60ms ± 10ms`) | High-BDP window scaling & RTT-driven ACK stalls |
| `mild_loss_3pct` | `3%` loss, `20–30 ms` delay | Moderate random drops (Hybrid FEC+SR vs SR vs TCP) |
| `moderate_loss_8pct` | `8%` loss, `1%` dup, `30–50 ms` delay | Sustained loss recovery & adaptive switching |
| `harsh_loss_15pct` | `15%` loss, `2%` dup, `1%` corrupt, `30–60 ms` delay | Heavy loss where TCP Reno/CUBIC collapses vs RBUDP/FEC+SR |

**Modes tested per condition (8 modes × 5 conditions × 3 trials = 120 transfers):**
- `OS_TCP` (OS-kernel TCP baseline via `TcpBaselineTransfer`)
- `AUTO` (Adaptive RDT switching per segment)
- `SELECTIVE_REPEAT`, `HYBRID_FEC_SR`, `NACK_BASED`, `RBUDP`, `GO_BACK_N`, `TCP_LIKE`

*(Note: `STOP_AND_WAIT` is excluded from the 16 MB WAN sweep because 1-packet-per-RTT at 60 ms delay would take >40 minutes per trial; it is covered in `test.RdtProtocolTest` and `test.BenchmarkRunner`.)*

### Part B — Optimization Ablation Study (`AUTO` Mode)
Runs **3 trials** per optimization profile under both `clean` and `moderate_loss_8pct` (**9 profiles × 2 conditions × 3 trials = 54 transfers**) to isolate the exact contribution of each optimization:

| Profile | Description |
|---|---|
| `all_on` | All 7 optimizations enabled (`OptimizationConfig.defaults()`) |
| `legacy_baseline` | All 7 optimizations disabled (`OptimizationConfig.legacyBaseline()`) |
| `no_large_win` | Small legacy windows (`8–16`) instead of BDP-scaled (`64–512`) |
| `no_1200_mtu` | `1400 B` payload instead of `1200 B` Tailscale MTU cap |
| `no_combined_probe` | Separate startup probe + `FILE:` handshake (+1 RTT) |
| `no_passive_telem` | Active inter-segment probes instead of zero-overhead passive telemetry |
| `no_sr_aimd_fastretx` | Disables SR Slow Start/AIMD & 4-SACK Fast Retransmit |
| `no_sr_sack_batch` | Disables SR SACK bitmasks & ACK batching (1-for-1 ACKs) |
| `no_rbudp_subbatch` | Disables RBUDP 512-packet sub-batching |

*(You can run only one part at a time with `--part protocols` or `--part optimizations`.)*

---

## 4. Saved Logs & Data for Analysis

Every suite run creates a timestamped directory:
```text
Logs/tailscale_suite_<yyyyMMdd_HHmmss>/
├── summary.csv          # 1 row per transfer (duration, throughput, retx, protocols, SHA-256)
├── segments.csv         # 1 row per segment of every RDT run (RTT, jitter, loss, RTO, window, reason)
├── suite_console.log    # Full console output of the entire experiment run
└── runs/
    ├── A_001_clean_OS_TCP_t1.log
    ├── A_002_clean_AUTO_t1.log
    └── ...              # Complete per-transfer sender log for every run
```

This gives you both high-level transfer comparisons (`summary.csv`) and granular per-segment adaptation traces (`segments.csv` + `runs/*.log`) ready to plot for your final report and presentation.
