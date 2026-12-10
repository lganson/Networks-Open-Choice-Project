#!/usr/bin/env python3
"""
Generate publication-quality PNG charts for the ECE:3540 Final Project Report
from Tailscale experiment logs (Linux->Windows and Windows->Linux) and
the bidirectional Wireshark capture.

Usage:
    python generate_paper_charts.py
"""

import csv
import os
import shutil
import statistics
import subprocess
from collections import Counter, defaultdict

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

ROOT = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.join(ROOT, "paper_charts")

LINUX_TO_WIN_DIR = os.path.join(
    ROOT, "received_files", "tailscale_suite_20261207_174129", "tailscale_suite_20261207_174129"
)
WIN_TO_LINUX_DIR = os.path.join(ROOT, "Logs", "tailscale_suite_20261209_131853")
PCAP_PATH = os.path.join(ROOT, "Wireshark capture.pcapng")

CONDITIONS = [
    ("clean", "Clean"),
    ("wan_latency_60ms", "60ms Delay"),
    ("mild_loss_3pct", "3% Loss"),
    ("moderate_loss_8pct", "8% Loss"),
    ("harsh_loss_15pct", "15% Loss"),
]

MODES = [
    ("OS_TCP", "OS TCP", "#334155"),
    ("AUTO", "AUTO (Adaptive)", "#2563eb"),
    ("NACK_BASED", "NACK-Based", "#16a34a"),
    ("HYBRID_FEC_SR", "Hybrid FEC+SR", "#9333ea"),
    ("RBUDP", "RBUDP", "#ea580c"),
    ("SELECTIVE_REPEAT", "Selective Repeat", "#0891b2"),
    ("TCP_LIKE", "TCP-Like (Reno)", "#dc2626"),
    ("GO_BACK_N", "Go-Back-N", "#94a3b8"),
]

PROFILES = [
    ("all_on", "All On (Baseline)"),
    ("no_sr_aimd_fastretx", "No SR AIMD/FastRetx"),
    ("no_rbudp_subbatch", "No RBUDP Sub-Batch"),
    ("no_sr_sack_batch", "No SR SACK Batch"),
    ("no_1200_mtu", "No 1200B MTU Cap"),
    ("no_combined_probe", "No Combined Probe"),
    ("no_passive_telem", "No Passive Telemetry"),
    ("legacy_baseline", "Legacy Baseline (All Off)"),
    ("no_large_win", "No Large Windows"),
]

plt.rcParams.update({
    "font.size": 10,
    "axes.titlesize": 12,
    "axes.titleweight": "bold",
    "axes.labelsize": 10,
    "axes.spines.top": False,
    "axes.spines.right": False,
    "figure.facecolor": "white",
    "axes.facecolor": "white",
})


def load_csv(path):
    with open(path, newline="", encoding="utf-8", errors="replace") as f:
        return list(csv.DictReader(f))


def is_ok(row):
    st = (row.get("sha256_or_status") or "").strip()
    return len(st) == 64


def sf(val, default=0.0):
    try:
        return float(val)
    except (TypeError, ValueError):
        return default


def find_tshark():
    p = shutil.which("tshark")
    if p:
        return p
    win_default = r"C:\Program Files\Wireshark\tshark.exe"
    return win_default if os.path.isfile(win_default) else None


def chart_throughput_cross_os(l2w_rows, w2l_rows):
    fig, axes = plt.subplots(1, 2, figsize=(15, 5.8), sharey=True)
    datasets = [
        (axes[0], l2w_rows, "Linux -> Windows (8 MB, tc netem)"),
        (axes[1], w2l_rows, "Windows -> Linux (16 MB, clumsy.exe)"),
    ]

    x = np.arange(len(CONDITIONS))
    n_modes = len(MODES)
    width = 0.82 / n_modes

    for ax, rows, title in datasets:
        grouped = defaultdict(list)
        totals = Counter()
        for r in rows:
            if r.get("part") != "protocols":
                continue
            key = (r.get("condition"), r.get("mode"))
            totals[key] += 1
            if is_ok(r):
                grouped[key].append(sf(r.get("throughput_kbps")))

        for idx, (mode, label, color) in enumerate(MODES):
            vals = []
            for cond, _ in CONDITIONS:
                v = grouped.get((cond, mode), [])
                vals.append(statistics.median(v) if v else 0.0)
            offset = (idx - (n_modes - 1) / 2.0) * width
            bars = ax.bar(x + offset, [max(v, 1.0) if v > 0 else 0.0 for v in vals],
                          width=width * 0.92, label=label, color=color, alpha=0.92)
            for b, v, (cond, _) in zip(bars, vals, CONDITIONS):
                tot = totals.get((cond, mode), 0)
                if tot > 0 and v == 0.0:
                    ax.text(b.get_x() + b.get_width() / 2, 12, "0/" + str(tot),
                            ha="center", va="bottom", fontsize=6.5, color="#dc2626", rotation=90)

        ax.set_yscale("log")
        ax.set_ylim(10, 80000)
        ax.set_xticks(x)
        ax.set_xticklabels([c[1] for c in CONDITIONS])
        ax.set_title(title)
        ax.grid(axis="y", linestyle="--", alpha=0.35)

    axes[0].set_ylabel("Median Throughput (KB/s, log scale)")
    handles, labels = axes[0].get_legend_handles_labels()
    fig.legend(handles, labels, loc="upper center", ncol=4, frameon=False, bbox_to_anchor=(0.5, 0.99))
    fig.suptitle("Protocol Throughput Across Network Conditions & OS Directions", y=1.04, fontsize=14, fontweight="bold")
    fig.tight_layout(rect=[0, 0, 1, 0.90])
    out = os.path.join(OUT_DIR, "01_throughput_by_condition_cross_os.png")
    fig.savefig(out, dpi=300, bbox_inches="tight")
    plt.close(fig)
    print("Saved:", out)


def chart_speedup_vs_os_tcp(l2w_rows, w2l_rows):
    def get_speedups(rows):
        grouped = defaultdict(list)
        for r in rows:
            if r.get("part") == "protocols" and is_ok(r):
                grouped[(r.get("condition"), r.get("mode"))].append(sf(r.get("throughput_kbps")))
        auto_sp, best_sp, best_names = [], [], []
        for cond, _ in CONDITIONS:
            tcp = statistics.median(grouped[(cond, "OS_TCP")])
            auto_m = statistics.median(grouped[(cond, "AUTO")])
            auto_sp.append(auto_m / tcp)
            best_m, best_name = 0.0, ""
            for mode, label, _ in MODES:
                if mode == "OS_TCP":
                    continue
                vals = grouped.get((cond, mode), [])
                if vals:
                    med = statistics.median(vals)
                    if med > best_m:
                        best_m = med
                        best_name = mode.replace("_", " ")
            best_sp.append(best_m / tcp)
            best_names.append(best_name)
        return auto_sp, best_sp, best_names

    l_auto, l_best, l_names = get_speedups(l2w_rows)
    w_auto, w_best, w_names = get_speedups(w2l_rows)

    x = np.arange(len(CONDITIONS))
    w = 0.20
    fig, ax = plt.subplots(figsize=(12, 5.2))
    b1 = ax.bar(x - 1.5 * w, l_auto, w, label="Linux->Win: AUTO", color="#60a5fa")
    b2 = ax.bar(x - 0.5 * w, l_best, w, label="Linux->Win: Best RDT", color="#1d4ed8")
    b3 = ax.bar(x + 0.5 * w, w_auto, w, label="Win->Linux: AUTO", color="#4ade80")
    b4 = ax.bar(x + 1.5 * w, w_best, w, label="Win->Linux: Best RDT", color="#15803d")

    ax.axhline(1.0, color="#dc2626", linestyle="--", linewidth=1.2, label="OS TCP Baseline (1.0x)")
    for bars in (b1, b2, b3, b4):
        for b in bars:
            h = b.get_height()
            ax.text(b.get_x() + b.get_width() / 2, h + 0.35, f"{h:.1f}x",
                    ha="center", va="bottom", fontsize=7.5, fontweight="bold")

    ax.set_xticks(x)
    ax.set_xticklabels([c[1] for c in CONDITIONS])
    ax.set_ylabel("Throughput Speedup vs. OS TCP (x)")
    ax.set_ylim(0, max(l_best + w_best) * 1.18)
    ax.set_title("RDT Speedup Over Kernel OS TCP Across Both Directions")
    ax.grid(axis="y", linestyle="--", alpha=0.35)
    ax.legend(ncol=3, frameon=False, loc="upper left")
    fig.tight_layout()
    out = os.path.join(OUT_DIR, "02_speedup_vs_os_tcp.png")
    fig.savefig(out, dpi=300, bbox_inches="tight")
    plt.close(fig)
    print("Saved:", out)


def chart_retx_and_duration(w2l_rows):
    conds = CONDITIONS[1:]  # non-clean conditions
    udp_modes = [m for m in MODES if m[0] not in ("OS_TCP", "GO_BACK_N")]

    grouped_retx = defaultdict(list)
    grouped_dur = defaultdict(list)
    for r in w2l_rows:
        if r.get("part") == "protocols" and is_ok(r):
            k = (r.get("condition"), r.get("mode"))
            grouped_retx[k].append(sf(r.get("retx_pct")))
            grouped_dur[k].append(sf(r.get("duration_ms")) / 1000.0)

    fig, axes = plt.subplots(1, 2, figsize=(14.5, 5.2))
    x = np.arange(len(conds))
    width = 0.80 / len(udp_modes)

    for idx, (mode, label, color) in enumerate(udp_modes):
        retx_vals = [statistics.median(grouped_retx.get((c[0], mode), [0.0])) for c in conds]
        dur_vals = [statistics.median(grouped_dur.get((c[0], mode), [0.0])) for c in conds]
        offset = (idx - (len(udp_modes) - 1) / 2.0) * width
        axes[0].bar(x + offset, retx_vals, width=width * 0.92, label=label, color=color, alpha=0.9)
        axes[1].bar(x + offset, dur_vals, width=width * 0.92, label=label, color=color, alpha=0.9)

    axes[0].set_title("Retransmission Overhead (%) — Win->Linux 16 MB")
    axes[0].set_ylabel("Median Retransmissions (% of Total Packets)")
    axes[0].set_xticks(x)
    axes[0].set_xticklabels([c[1] for c in conds])
    axes[0].grid(axis="y", linestyle="--", alpha=0.35)

    axes[1].set_title("Transfer Duration (s) — Win->Linux 16 MB")
    axes[1].set_ylabel("Median Duration (seconds, log scale)")
    axes[1].set_yscale("log")
    axes[1].set_xticks(x)
    axes[1].set_xticklabels([c[1] for c in conds])
    axes[1].grid(axis="y", linestyle="--", alpha=0.35)

    handles, labels = axes[0].get_legend_handles_labels()
    fig.legend(handles, labels, loc="upper center", ncol=6, frameon=False, bbox_to_anchor=(0.5, 0.99))
    fig.tight_layout(rect=[0, 0, 1, 0.90])
    out = os.path.join(OUT_DIR, "03_retransmissions_and_duration.png")
    fig.savefig(out, dpi=300, bbox_inches="tight")
    plt.close(fig)
    print("Saved:", out)


def chart_ablation(w2l_rows):
    grouped = defaultdict(list)
    for r in w2l_rows:
        if r.get("part") == "optimizations" and is_ok(r):
            grouped[(r.get("condition"), r.get("optimization_profile"))].append(sf(r.get("throughput_kbps")))

    fig, axes = plt.subplots(1, 2, figsize=(13.5, 5.2), sharey=True)
    for ax, (cond, title) in zip(axes, [("clean", "Clean Link"), ("moderate_loss_8pct", "8% Loss (Moderate)")]):
        base = statistics.median(grouped[(cond, "all_on")])
        deltas = []
        labels = []
        for prof, label in PROFILES[1:]:
            med = statistics.median(grouped[(cond, prof)])
            deltas.append(100.0 * (med - base) / base)
            labels.append(label)

        y = np.arange(len(labels))
        colors = ["#dc2626" if d < 0 else "#16a34a" for d in deltas]
        bars = ax.barh(y, deltas, color=colors, alpha=0.88)
        ax.axvline(0.0, color="#0f172a", linewidth=1.0)
        for b, d in zip(bars, deltas):
            xpos = d - 2.5 if d < 0 else d + 1.5
            ha = "right" if d < 0 else "left"
            ax.text(xpos, b.get_y() + b.get_height() / 2, f"{d:+.1f}%", va="center", ha=ha, fontsize=8.5, fontweight="bold")
        ax.set_yticks(y)
        ax.set_yticklabels(labels)
        ax.set_xlim(-105, 25)
        ax.set_xlabel("Throughput Change vs. All-On Baseline (%)")
        ax.set_title(f"{title} (all_on = {base:,.0f} KB/s)")
        ax.grid(axis="x", linestyle="--", alpha=0.35)

    fig.suptitle("Part B: Optimization Ablation Impact (AUTO Mode, Win->Linux 16 MB)", fontsize=13, fontweight="bold", y=1.02)
    fig.tight_layout()
    out = os.path.join(OUT_DIR, "04_ablation_study.png")
    fig.savefig(out, dpi=300, bbox_inches="tight")
    plt.close(fig)
    print("Saved:", out)


def chart_auto_protocol_mix(l2w_seg_path, w2l_seg_path):
    l2w_segs = load_csv(l2w_seg_path)
    w2l_segs = load_csv(w2l_seg_path)
    proto_order = [
        ("SELECTIVE_REPEAT", "Selective Repeat", "#0891b2"),
        ("NACK_BASED", "NACK-Based", "#16a34a"),
        ("HYBRID_FEC_SR", "Hybrid FEC+SR", "#9333ea"),
        ("RBUDP", "RBUDP", "#ea580c"),
        ("GO_BACK_N", "Go-Back-N", "#94a3b8"),
    ]

    fig, axes = plt.subplots(1, 2, figsize=(13.5, 4.8), sharey=True)
    for ax, segs, title in [
        (axes[0], l2w_segs, "Linux -> Windows (tc netem)"),
        (axes[1], w2l_segs, "Windows -> Linux (clumsy.exe)"),
    ]:
        counts = defaultdict(Counter)
        for s in segs:
            if s.get("mode") == "AUTO":
                counts[s.get("condition")][s.get("protocol")] += 1

        x = np.arange(len(CONDITIONS))
        bottom = np.zeros(len(CONDITIONS))
        for proto, label, color in proto_order:
            pcts = []
            for cond, _ in CONDITIONS:
                tot = sum(counts[cond].values())
                pcts.append(100.0 * counts[cond][proto] / tot if tot else 0.0)
            ax.bar(x, pcts, bottom=bottom, label=label, color=color, alpha=0.92, width=0.58)
            bottom += np.array(pcts)

        ax.set_xticks(x)
        ax.set_xticklabels([c[1] for c in CONDITIONS])
        ax.set_ylim(0, 100)
        ax.set_title(title)
        ax.grid(axis="y", linestyle="--", alpha=0.3)

    axes[0].set_ylabel("Segment Share (%)")
    handles, labels = axes[0].get_legend_handles_labels()
    fig.legend(handles, labels, loc="upper center", ncol=5, frameon=False, bbox_to_anchor=(0.5, 0.99))
    fig.suptitle("AUTO Mode Segment-Level Protocol Selection Across Conditions", fontsize=13, fontweight="bold", y=1.04)
    fig.tight_layout(rect=[0, 0, 1, 0.90])
    out = os.path.join(OUT_DIR, "05_auto_protocol_mix.png")
    fig.savefig(out, dpi=300, bbox_inches="tight")
    plt.close(fig)
    print("Saved:", out)


def chart_wireshark(tshark_bin):
    if not tshark_bin or not os.path.isfile(PCAP_PATH):
        print("Skipping Wireshark chart (tshark or pcapng missing).")
        return

    # Bidirectional frame counts from our capture (Wireshark capture.pcapng)
    conv_specs = [
        ("Clean\nOS TCP", 6790, 246),
        ("Clean\nAUTO", 7076, 532),
        ("Clean\nFEC+SR", 8979, 7219),
        ("Clean\nRBUDP", 7108, 100),
        ("8% Loss\nOS TCP", 6909, 4295),
        ("8% Loss\nAUTO", 8278, 6175),
        ("8% Loss\nFEC+SR", 8705, 7687),
        ("8% Loss\nRBUDP", 7292, 190),
    ]

    # Pull 1-second packet-rate time series for the four 8%-loss transfers using tshark
    # Ports in capture: TCP 55966 (OS_TCP), UDP 56075 (AUTO), UDP 56245 (FEC+SR), UDP 61481 (RBUDP)
    streams = [
        ("OS TCP (55966, 238.4s)", "tcp.port==55966", "#334155"),
        ("AUTO (56075, 48.9s)", "udp.port==56075", "#2563eb"),
        ("Hybrid FEC+SR (56245, 29.1s)", "udp.port==56245", "#9333ea"),
        ("RBUDP (61481, 32.7s)", "udp.port==61481", "#ea580c"),
    ]

    series = {}
    for label, filt, color in streams:
        cmd = [tshark_bin, "-r", PCAP_PATH, "-Y", filt, "-T", "fields", "-e", "frame.time_relative"]
        proc = subprocess.run(cmd, capture_output=True, text=True, check=True)
        times = [float(ln.strip()) for ln in proc.stdout.splitlines() if ln.strip()]
        if times:
            t0 = times[0]
            rel = [t - t0 for t in times]
            max_sec = int(max(rel)) + 1
            bins = np.bincount([int(t) for t in rel], minlength=max_sec)
            series[label] = (np.arange(len(bins)), bins, color)

    fig, axes = plt.subplots(1, 2, figsize=(14.5, 5.2))

    # Left panel: Forward vs Reverse frame counts
    x = np.arange(len(conv_specs))
    fwd = [c[1] for c in conv_specs]
    rev = [c[2] for c in conv_specs]
    w = 0.38
    axes[0].bar(x - w / 2, fwd, w, label="Forward Data Frames (->)", color="#3b82f6")
    b_rev = axes[0].bar(x + w / 2, rev, w, label="Reverse ACK/Feedback (<-)", color="#f59e0b")
    for b, rv in zip(b_rev, rev):
        axes[0].text(b.get_x() + b.get_width() / 2, rv + 140, str(rv), ha="center", va="bottom", fontsize=7.5, fontweight="bold")
    axes[0].set_xticks(x)
    axes[0].set_xticklabels([c[0] for c in conv_specs], fontsize=8.5)
    axes[0].set_ylabel("Packet Count (Frames)")
    axes[0].set_title("Bidirectional Frame Counts (Forward vs. Reverse ACKs)")
    axes[0].set_ylim(0, 10500)
    axes[0].grid(axis="y", linestyle="--", alpha=0.35)
    axes[0].legend(frameon=False, loc="upper left")

    # Right panel: 1s packet-rate time series under 8% loss
    for label, (ts, counts, color) in series.items():
        axes[1].plot(ts, counts, label=label, color=color, linewidth=1.6, alpha=0.9)
    axes[1].set_xlabel("Transfer Elapsed Time (seconds)")
    axes[1].set_ylabel("Packets / Second (Bidirectional)")
    axes[1].set_title("Wireshark Packet-Rate Trace Under 8% Loss (8 MB)")
    axes[1].set_xlim(0, 245)
    axes[1].grid(True, linestyle="--", alpha=0.35)
    axes[1].legend(frameon=False, loc="upper right", fontsize=8.5)

    fig.suptitle("Wireshark Packet-Level Analysis (Wireshark capture.pcapng)", fontsize=13, fontweight="bold", y=1.02)
    fig.tight_layout()
    out = os.path.join(OUT_DIR, "06_wireshark_bidirectional_analysis.png")
    fig.savefig(out, dpi=300, bbox_inches="tight")
    plt.close(fig)
    print("Saved:", out)


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    l2w_rows = load_csv(os.path.join(LINUX_TO_WIN_DIR, "summary.csv"))
    w2l_rows = load_csv(os.path.join(WIN_TO_LINUX_DIR, "summary.csv"))

    chart_throughput_cross_os(l2w_rows, w2l_rows)
    chart_speedup_vs_os_tcp(l2w_rows, w2l_rows)
    chart_retx_and_duration(w2l_rows)
    chart_ablation(w2l_rows)
    chart_auto_protocol_mix(
        os.path.join(LINUX_TO_WIN_DIR, "segments.csv"),
        os.path.join(WIN_TO_LINUX_DIR, "segments.csv"),
    )
    chart_wireshark(find_tshark())
    print("All charts generated in:", OUT_DIR)


if __name__ == "__main__":
    main()
