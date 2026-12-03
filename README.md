Reliable File Transfer Simulation and Client–  Team: Liam Anson, Gabriel Jentel
1. Write a custom UDP socket that can selectively do stop-and-wait, go-back-n, and selective repeat
2. Profile each protocol in a software simulation (selectively dropping pieces of a file, adding transport delays, duplicate packets) and use that information to establish the strengths and weaknesses of each protocol.
3. Develop a small and simple file transfer client that switches between the protocols depending on the network conditions that are actively occurring. (This will likely be tested across something like tailscale so that we can test across networks without port forwarding)
We really aren’t trying to directly improve the protocols but rather use them in their best suited situations and do a little bit of work on our end to determine empirically when each protocol is best used. We’ll be working from information found in sections 2.6.1, 3.2, 3.3, and 3.5. (Socket programming, multiplexing/demultiplexing, UDP, principals of RDT)

To expound on our actual execution, we plan on writing all of this in Java.

We’ll skip sections piped to the socket to simulate dropped packets, duplicates will be similar but just piping the segment of a file to the socket twice, and we can use the scheduler functionality of the executor service in java to create artificial delays. One big advantage of doing this all on one machine (2 clients same machine) we can simulate all of this and know precisely when each packet is sent, received, delayed, dropped, etc. We can then collate the data we gather about each protocol’s performance (total file transfer time given delays, file integrity post transfer, time spent resending / handling error) and we can then use these metrics to find the strong and weak points of each protocol. We’ll collate and create visuals for our data as part of our project report. Finally, once we’ve collated that data we can determine based on measured metrics when each is best used and apply them on the fly based on network metrics we collect ‘live’ to a simple file transfer client.

---

## Project Structure (`rdt/src/`)
- `core/` — Packet format, protocol enum/interfaces, `RdtFactory`, `RdtUtils`, `OptimizationConfig`, and transfer stats
- `transport/` — `TransmissionLayer`, UDP socket layer, simulated/fault-injecting layers, and OS `tc netem` / Clumsy controller
- `protocols/` — Implementations of all 7 RDT protocols (`StopAndWait`, `Gbn`, `Sr`, `FecSr`, `Nack`, `Rbudp`, `TcpLike`)
- `adaptive/` — `AdaptiveTransferSender`/`Receiver`, `ProtocolSelector`, `NetworkProber`, passive telemetry, and TCP baseline
- `app/` — `FileTransferUI` (Swing GUI) and `FileTransferClient` (CLI)
- `test/` — `SimulationTest`, `RdtProtocolTest`, `AdaptiveClientTest`, and `BenchmarkRunner`

---

## How to Build & Run

### Prerequisites
- **Java 17+** (`javac` and `java` on your `PATH`)

### 1. Compile
From the repository root:

**Windows (PowerShell):**
```powershell
javac -d bin (Get-ChildItem -Path rdt\src -Recurse -Filter *.java).FullName
```

**Linux / macOS:**
```bash
mkdir -p bin && javac -d bin $(find rdt/src -name "*.java")
```

---

### 2. Run the GUI Client (`app.FileTransferUI`)
Launch the Swing UI on both the sending and receiving machines:
```bash
java -cp bin app.FileTransferUI
```

- **Receive File tab**: Shows your local / Tailscale IPv4 addresses, lets you pick a listen port (default `9000` for both UDP RDT and TCP diagnostic baseline) and save folder (`received_files/`), and stays listening until you click **Stop**.
- **Send File tab**: Enter the receiver's IP/hostname (e.g., Tailscale IP or MagicDNS name) and port, browse for a file, choose **AUTO (Adaptive)** or pin a specific protocol, and click **Send File** or **Diagnostic: RDT vs TCP** (runs RDT over UDP followed by regular OS TCP on the same port and prints a side-by-side comparison + CSV line).
- **Optimizations tab**: Toggle individual protocol/transport optimizations before starting a transfer (locked mid-send).
- **Network Emulation tab**:
  - **In-App UDP Fault Injection**: Works on any OS without admin privileges; injects loss, delay/jitter, duplication, and corruption live on the RDT UDP layer.
  - **Linux OS-level `tc netem` (affects both UDP RDT and OS TCP)**:
    ```bash
    sudo -E env HOME=$HOME java -cp bin app.FileTransferUI
    ```
    *(Or run `app.FileTransferUI` normally and apply `sudo tc qdisc replace dev tailscale0 root netem delay 50ms 15ms loss 5%` in a separate terminal; reset with `sudo tc qdisc del dev tailscale0 root`.)*
  - **Windows OS-level Clumsy (affects both UDP RDT and OS TCP)**:
    Run PowerShell as **Administrator**, download `clumsy.exe` from [github.com/jagt/clumsy/releases](https://github.com/jagt/clumsy/releases), and select it in the **Network Emulation** tab.

---

### 3. Run the CLI Client (`app.FileTransferClient`)
On the receiving machine:
```bash
java -cp bin app.FileTransferClient receive 9000 ./received_files
```

On the sending machine:
```bash
# Adaptive mode (AUTO)
java -cp bin app.FileTransferClient send <dest-ip-or-host> 9000 path/to/file.zip AUTO

# Or force a specific protocol:
# STOP_AND_WAIT | GO_BACK_N | SELECTIVE_REPEAT | HYBRID_FEC_SR | NACK_BASED | RBUDP | TCP_LIKE
java -cp bin app.FileTransferClient send <dest-ip-or-host> 9000 path/to/file.zip SELECTIVE_REPEAT
```

---

### 4. Run Simulation Tests & CSV Benchmarks
```bash
# Simulated transmission layer validation (delay distribution, loss, mid-stream degradation, corruption)
java -ea -cp bin test.SimulationTest

# All 7 RDT protocols across ideal, fixed-delay, jitter, harsh, and asymmetric channels
java -ea -cp bin test.RdtProtocolTest

# Adaptive mid-transfer switching, real UDP loopback, and OS TCP baseline tests
java -ea -cp bin test.AdaptiveClientTest

# Automated 4-sweep CSV benchmark (outputs benchmark_results.csv)
java -cp bin test.BenchmarkRunner benchmark_results.csv 3
```

