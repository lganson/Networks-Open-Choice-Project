#!/usr/bin/env python3
"""
Analyze Tailscale suite logs (summary.csv, segments.csv, suite_console.log, runs/*.log)
and generate paper-ready Part A (Protocol Comparison), Part B (Optimization Ablation),
and Adaptive Segment Telemetry tables and CSV exports.

Usage:
    python analyze_logs.py --all
    python analyze_logs.py <suite_dir> --paper
    python analyze_logs.py <suite_dir> --paper --export-dir paper_tables
"""

import argparse
import csv
import glob
import os
import re
import statistics
import sys
from collections import Counter, defaultdict

HEX64_RE = re.compile(r"^[0-9a-fA-F]{64}$")

CONDITION_ORDER = [
    "clean",
    "wan_latency_60ms",
    "mild_loss_3pct",
    "moderate_loss_8pct",
    "harsh_loss_15pct",
]

MODE_ORDER = [
    "OS_TCP",
    "AUTO",
    "HYBRID_FEC_SR",
    "RBUDP",
    "NACK_BASED",
    "SELECTIVE_REPEAT",
    "GO_BACK_N",
    "TCP_LIKE",
]

PROFILE_ORDER = [
    "all_on",
    "legacy_baseline",
    "no_large_win",
    "no_1200_mtu",
    "no_combined_probe",
    "no_passive_telem",
    "no_sr_aimd_fastretx",
    "no_sr_sack_batch",
    "no_rbudp_subbatch",
]


def is_sha256(val: str) -> bool:
    return bool(val and HEX64_RE.match(val.strip()))


def classify_status(row: dict, expected_hashes: dict) -> str:
    status = (row.get("sha256_or_status") or "").strip()
    fbytes = row.get("file_bytes", "")
    if is_sha256(status):
        exp = expected_hashes.get(fbytes)
        if exp and status.lower() != exp.lower():
            return "HASH_MISMATCH"
        return "OK"
    upper = status.upper()
    if "TIMEOUT" in upper:
        return "TIMEOUT"
    if not status:
        return "EMPTY_STATUS"
    return f"ERROR({status})"


def load_csv(path: str):
    if not os.path.isfile(path):
        return []
    with open(path, newline="", encoding="utf-8", errors="replace") as f:
        return list(csv.DictReader(f))


def scan_run_logs(suite_dir: str):
    runs_dir = os.path.join(suite_dir, "runs")
    findings = {}
    if not os.path.isdir(runs_dir):
        return findings
    for fname in sorted(os.listdir(runs_dir)):
        fpath = os.path.join(runs_dir, fname)
        if not os.path.isfile(fpath):
            continue
        with open(fpath, encoding="utf-8", errors="replace") as f:
            text = f.read()
        run_id = os.path.splitext(fname)[0]
        tags = []
        for pat, label in [
            (r"TIMEOUT|timed out|SocketTimeoutException", "timeout"),
            (r"Exception|Error|ERROR", "exception/error"),
            (r"abort|aborted|ABORT", "abort"),
            (r"mid-session|new FILE|resync|recover", "recovery"),
            (r"loss=100\.0%", "startup_100pct_loss"),
        ]:
            if re.search(pat, text, re.IGNORECASE):
                tags.append(label)
        err_lines = [
            ln.strip()
            for ln in text.splitlines()
            if re.search(r"error|exception|timeout|abort|fail|recover|mismatch|warn", ln, re.I)
        ]
        findings[run_id] = {
            "tags": tags,
            "err_lines": err_lines[:8],
            "size": len(text),
        }
    return findings


def scan_console_log(suite_dir: str):
    path = os.path.join(suite_dir, "suite_console.log")
    if not os.path.isfile(path):
        return []
    with open(path, encoding="utf-8", errors="replace") as f:
        lines = f.readlines()
    return [
        (i + 1, ln.rstrip())
        for i, ln in enumerate(lines)
        if re.search(r"error|timeout|fail|abort|kill|warn|skip|resume|mismatch", ln, re.I)
    ]


def compute_expected_hashes(rows):
    hash_votes = defaultdict(Counter)
    for r in rows:
        st = (r.get("sha256_or_status") or "").strip()
        if is_sha256(st):
            hash_votes[r.get("file_bytes", "")][st.lower()] += 1
    return {fb: cnt.most_common(1)[0][0] for fb, cnt in hash_votes.items() if cnt}, hash_votes


def safe_float(val, default=0.0):
    try:
        return float(val)
    except (TypeError, ValueError):
        return default


def safe_stats(vals):
    if not vals:
        return {"n": 0, "mean": 0.0, "median": 0.0, "std": 0.0, "min": 0.0, "max": 0.0}
    return {
        "n": len(vals),
        "mean": statistics.mean(vals),
        "median": statistics.median(vals),
        "std": statistics.stdev(vals) if len(vals) >= 2 else 0.0,
        "min": min(vals),
        "max": max(vals),
    }


def ordered_keys(keys, preferred):
    pref_map = {k: i for i, k in enumerate(preferred)}
    return sorted(keys, key=lambda k: (pref_map.get(k, 999), k))


def generate_paper_report(suite_dir: str, rows, segs, statuses, run_logs, export_dir: str = None):
    name = os.path.basename(os.path.normpath(suite_dir))
    lines = []
    lines.append(f"# Paper Analytics Report: {name}")
    lines.append("")

    # Identify runs that had startup handshake retry delay (seg 0 loss=100% or startup_100pct_loss tag)
    seg0_loss100 = set()
    for s in segs:
        if s.get("segment_idx") == "0" and safe_float(s.get("loss_pct")) >= 99.9:
            seg0_loss100.add(s.get("run_id"))
    for rid, info in run_logs.items():
        if "startup_100pct_loss" in info.get("tags", []):
            seg0_loss100.add(rid)

    # --- PART A: Protocol & OS TCP Comparison ---
    part_a_rows = [(r, st) for r, st in zip(rows, statuses) if r.get("part") == "protocols"]
    part_a_export = []
    if part_a_rows:
        lines.append("## Part A: Protocol & OS TCP Comparison (`part == protocols`)")
        lines.append("")
        grouped = defaultdict(list)
        for r, st in part_a_rows:
            grouped[(r.get("condition", "?"), r.get("mode", "?"))].append((r, st))

        conds = ordered_keys({c for c, _ in grouped}, CONDITION_ORDER)
        modes = ordered_keys({m for _, m in grouped}, MODE_ORDER)

        for cond in conds:
            lines.append(f"### Condition: `{cond}`")
            lines.append("")
            lines.append("| Mode | OK/Total | Median KB/s | Mean KB/s | StdDev | Clean-Start Median KB/s | Median Retx % | Median ErrTime % |")
            lines.append("|---|---:|---:|---:|---:|---:|---:|---:|")

            os_tcp_med = None
            auto_med = None
            best_rdt = (None, 0.0)

            for mode in modes:
                items = grouped.get((cond, mode), [])
                if not items:
                    continue
                ok_items = [r for r, st in items if st == "OK"]
                clean_ok = [r for r in ok_items if r["run_id"] not in seg0_loss100]
                tp_all = [safe_float(r.get("throughput_kbps")) for r in ok_items]
                tp_clean = [safe_float(r.get("throughput_kbps")) for r in clean_ok]
                retx = [safe_float(r.get("retx_pct")) for r in ok_items]
                err_pct = [
                    (100.0 * safe_float(r.get("err_time_ms")) / max(1.0, safe_float(r.get("duration_ms"))))
                    for r in ok_items
                ]

                st_all = safe_stats(tp_all)
                st_clean = safe_stats(tp_clean)
                med_retx = statistics.median(retx) if retx else 0.0
                med_err = statistics.median(err_pct) if err_pct else 0.0

                if mode == "OS_TCP" and st_all["n"] > 0:
                    os_tcp_med = st_all["median"]
                elif mode == "AUTO" and st_all["n"] > 0:
                    auto_med = st_all["median"]
                if mode != "OS_TCP" and st_all["n"] > 0 and st_all["median"] > best_rdt[1]:
                    best_rdt = (mode, st_all["median"])

                clean_str = f"{st_clean['median']:.2f} (n={st_clean['n']})" if st_clean["n"] else "-"
                lines.append(
                    f"| `{mode}` | {len(ok_items)}/{len(items)} | {st_all['median']:.2f} | {st_all['mean']:.2f} | "
                    f"{st_all['std']:.2f} | {clean_str} | {med_retx:.2f}% | {med_err:.1f}% |"
                )
                part_a_export.append({
                    "condition": cond,
                    "mode": mode,
                    "ok": len(ok_items),
                    "total": len(items),
                    "median_kbps": round(st_all["median"], 2),
                    "mean_kbps": round(st_all["mean"], 2),
                    "std_kbps": round(st_all["std"], 2),
                    "clean_start_median_kbps": round(st_clean["median"], 2),
                    "clean_start_n": st_clean["n"],
                    "median_retx_pct": round(med_retx, 2),
                    "median_err_time_pct": round(med_err, 2),
                })

            notes = []
            if os_tcp_med and auto_med:
                notes.append(f"AUTO vs OS_TCP = {auto_med / os_tcp_med:.2f}x")
            if os_tcp_med and best_rdt[0]:
                notes.append(f"Best RDT ({best_rdt[0]}) vs OS_TCP = {best_rdt[1] / os_tcp_med:.2f}x")
            if notes:
                lines.append("")
                lines.append(f"> **Speedup:** {', '.join(notes)}")
            lines.append("")

    # --- PART B: Optimization Ablation Study ---
    part_b_rows = [(r, st) for r, st in zip(rows, statuses) if r.get("part") == "optimizations"]
    part_b_export = []
    if part_b_rows:
        lines.append("## Part B: Optimization Ablation Study (`part == optimizations`, `AUTO`)")
        lines.append("")
        grouped = defaultdict(list)
        for r, st in part_b_rows:
            grouped[(r.get("condition", "?"), r.get("optimization_profile", "?"))].append((r, st))

        conds = ordered_keys({c for c, _ in grouped}, CONDITION_ORDER)
        profs = ordered_keys({p for _, p in grouped}, PROFILE_ORDER)

        for cond in conds:
            lines.append(f"### Condition: `{cond}`")
            lines.append("")
            lines.append("| Profile | OK/Total | Median KB/s | Clean-Start Median KB/s | Delta vs `all_on` (Clean) | Median Retx % |")
            lines.append("|---|---:|---:|---:|---:|---:|")

            all_on_clean_med = None
            all_on_items = grouped.get((cond, "all_on"), [])
            all_on_clean = [safe_float(r.get("throughput_kbps")) for r, st in all_on_items if st == "OK" and r["run_id"] not in seg0_loss100]
            if all_on_clean:
                all_on_clean_med = statistics.median(all_on_clean)

            for prof in profs:
                items = grouped.get((cond, prof), [])
                if not items:
                    continue
                ok_items = [r for r, st in items if st == "OK"]
                clean_ok = [r for r in ok_items if r["run_id"] not in seg0_loss100]
                tp_all = [safe_float(r.get("throughput_kbps")) for r in ok_items]
                tp_clean = [safe_float(r.get("throughput_kbps")) for r in clean_ok]
                retx = [safe_float(r.get("retx_pct")) for r in ok_items]

                st_all = safe_stats(tp_all)
                st_clean = safe_stats(tp_clean)
                med_retx = statistics.median(retx) if retx else 0.0

                delta_pct = None
                if all_on_clean_med and st_clean["n"] > 0 and prof != "all_on":
                    delta_pct = 100.0 * (st_clean["median"] - all_on_clean_med) / all_on_clean_med
                    delta_str = f"{delta_pct:+.1f}%"
                elif prof == "all_on":
                    delta_str = "baseline"
                else:
                    delta_str = "-"

                clean_str = f"{st_clean['median']:.2f} (n={st_clean['n']})" if st_clean["n"] else "-"
                lines.append(
                    f"| `{prof}` | {len(ok_items)}/{len(items)} | {st_all['median']:.2f} | {clean_str} | {delta_str} | {med_retx:.2f}% |"
                )
                part_b_export.append({
                    "condition": cond,
                    "profile": prof,
                    "ok": len(ok_items),
                    "total": len(items),
                    "median_kbps": round(st_all["median"], 2),
                    "clean_start_median_kbps": round(st_clean["median"], 2),
                    "clean_start_n": st_clean["n"],
                    "delta_vs_all_on_pct": round(delta_pct, 2) if delta_pct is not None else "",
                    "median_retx_pct": round(med_retx, 2),
                })
            lines.append("")

    # --- Segment-level AUTO protocol selection & telemetry ---
    auto_segs = [s for s in segs if s.get("mode") == "AUTO"]
    seg_export = []
    if auto_segs:
        lines.append("## Adaptive (`AUTO`) Segment-Level Protocol Selection & Telemetry")
        lines.append("")
        by_cond_proto = defaultdict(Counter)
        by_cond_metrics = defaultdict(lambda: {"rtt": [], "jitter": [], "loss": [], "win": [], "rto": []})
        switches_by_cond = defaultdict(list)

        by_run_segs = defaultdict(list)
        for s in auto_segs:
            cond = s.get("condition", "?")
            proto = s.get("protocol", "?")
            by_cond_proto[cond][proto] += 1
            by_cond_metrics[cond]["rtt"].append(safe_float(s.get("rtt_ms")))
            by_cond_metrics[cond]["jitter"].append(safe_float(s.get("jitter_ms")))
            by_cond_metrics[cond]["loss"].append(safe_float(s.get("loss_pct")))
            by_cond_metrics[cond]["win"].append(safe_float(s.get("window_size")))
            by_cond_metrics[cond]["rto"].append(safe_float(s.get("rto_ms")))
            by_run_segs[(cond, s.get("run_id", ""))].append(proto)

        for (cond, _rid), plist in by_run_segs.items():
            sw = sum(1 for a, b in zip(plist, plist[1:]) if a != b)
            switches_by_cond[cond].append(sw)

        lines.append("| Condition | Segments | Avg Switches/Run | Median RTT (ms) | Median Jitter (ms) | Median Loss % | Median Window | Protocol Mix |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|---|")
        for cond in ordered_keys(by_cond_proto.keys(), CONDITION_ORDER):
            cnt = by_cond_proto[cond]
            tot = sum(cnt.values())
            m = by_cond_metrics[cond]
            avg_sw = statistics.mean(switches_by_cond[cond]) if switches_by_cond[cond] else 0.0
            mix = ", ".join(f"{p}: {100.0 * n / tot:.1f}%" for p, n in cnt.most_common())
            lines.append(
                f"| `{cond}` | {tot} | {avg_sw:.2f} | {statistics.median(m['rtt']):.1f} | "
                f"{statistics.median(m['jitter']):.1f} | {statistics.median(m['loss']):.2f}% | "
                f"{statistics.median(m['win']):.0f} | {mix} |"
            )
            seg_export.append({
                "condition": cond,
                "segments": tot,
                "avg_switches_per_run": round(avg_sw, 2),
                "median_rtt_ms": round(statistics.median(m["rtt"]), 2),
                "median_jitter_ms": round(statistics.median(m["jitter"]), 2),
                "median_loss_pct": round(statistics.median(m["loss"]), 2),
                "median_window": round(statistics.median(m["win"]), 0),
                "protocol_mix": mix,
            })
        lines.append("")

    report_text = "\n".join(lines)
    print(report_text)

    if export_dir:
        os.makedirs(export_dir, exist_ok=True)
        with open(os.path.join(export_dir, f"{name}_paper_report.md"), "w", encoding="utf-8") as f:
            f.write(report_text)
        for fname, data in [
            (f"{name}_part_a_summary.csv", part_a_export),
            (f"{name}_part_b_ablation.csv", part_b_export),
            (f"{name}_auto_segments.csv", seg_export),
        ]:
            if data:
                out_path = os.path.join(export_dir, fname)
                with open(out_path, "w", newline="", encoding="utf-8") as f:
                    writer = csv.DictWriter(f, fieldnames=list(data[0].keys()))
                    writer.writeheader()
                    writer.writerows(data)
        print(f"Exported paper tables & CSVs to: {os.path.abspath(export_dir)}")


def analyze_suite(suite_dir: str, verbose_runs: bool = True, paper: bool = False, export_dir: str = None):
    name = os.path.basename(os.path.normpath(suite_dir))
    rows = load_csv(os.path.join(suite_dir, "summary.csv"))
    segs = load_csv(os.path.join(suite_dir, "segments.csv"))
    run_logs = scan_run_logs(suite_dir)
    console_hits = scan_console_log(suite_dir)

    print("=" * 90)
    print(f"SUITE: {name}  (rows={len(rows)}, segments={len(segs)}, run_logs={len(run_logs)})")
    print("=" * 90)

    if not rows:
        print("  No summary.csv rows found.\n")
        return {"name": name, "total": 0, "ok": 0, "failures": []}

    expected_hashes, hash_votes = compute_expected_hashes(rows)

    statuses = []
    failures = []
    for idx, r in enumerate(rows):
        cls = classify_status(r, expected_hashes)
        statuses.append(cls)
        if cls != "OK":
            failures.append((idx, r, cls))

    cnt = Counter(statuses)
    ok_count = cnt["OK"]
    total = len(rows)
    fail_count = total - ok_count
    print(f"  Summary: {ok_count}/{total} OK ({100.0 * ok_count / total:.1f}%), {fail_count} failed")
    for k, v in sorted(cnt.items()):
        if k != "OK":
            print(f"    - {k}: {v}")

    for fb, votes in hash_votes.items():
        if len(votes) > 1:
            print(f"  [!] Multiple SHA256 hashes seen for file_bytes={fb}: {dict(votes)}")

    if failures:
        print("\n  Failures & Post-Failure Recovery:")
        i = 0
        while i < len(rows):
            if statuses[i] == "OK":
                i += 1
                continue
            streak_start = i
            while i < len(rows) and statuses[i] != "OK":
                i += 1
            streak_end = i
            streak_len = streak_end - streak_start
            next_ok = rows[streak_end]["run_id"] if streak_end < len(rows) else "END_OF_SUITE"
            print(f"    Streak len={streak_len} (rows {streak_start+1}..{streak_end}) -> next OK: {next_ok}")
            if verbose_runs:
                for j in range(streak_start, streak_end):
                    r = rows[j]
                    rid = r["run_id"]
                    dur = r.get("duration_ms", "?")
                    cond = r.get("condition", "?")
                    mode = r.get("mode", "?")
                    st = r.get("sha256_or_status", "")
                    print(f"      [{j+1:3d}] {rid} | cond={cond} mode={mode} dur={dur}ms | {statuses[j]} ({st})")
                    if rid in run_logs and run_logs[rid]["err_lines"]:
                        for el in run_logs[rid]["err_lines"][:3]:
                            print(f"            log: {el[:140]}")

    by_cond = defaultdict(lambda: Counter())
    for idx, r in enumerate(rows):
        by_cond[r.get("condition", "?")][statuses[idx]] += 1

    print("\n  By Condition (OK / Total):")
    for cond, c in sorted(by_cond.items()):
        tot_c = sum(c.values())
        ok_c = c["OK"]
        extra = ", ".join(f"{k}:{v}" for k, v in c.items() if k != "OK")
        print(f"    - {cond:25s}: {ok_c:3d}/{tot_c:3d}" + (f"  [{extra}]" if extra else ""))

    if console_hits:
        print(f"\n  suite_console.log error/timeout/recovery lines ({len(console_hits)})")

    if paper:
        print()
        generate_paper_report(suite_dir, rows, segs, statuses, run_logs, export_dir=export_dir)

    print()
    return {
        "name": name,
        "total": total,
        "ok": ok_count,
        "fail": fail_count,
        "counts": dict(cnt),
    }


def main():
    parser = argparse.ArgumentParser(description="Analyze Tailscale suite logs.")
    parser.add_argument("dirs", nargs="*", help="Suite directories to analyze")
    parser.add_argument("--all", action="store_true", help="Analyze all suites in received_files/NetworksLogs")
    parser.add_argument("--brief", action="store_true", help="Omit per-run failure details")
    parser.add_argument("--paper", action="store_true", help="Print Part A, Part B, and Segment Telemetry tables for the paper")
    parser.add_argument("--export-dir", help="Directory to write Markdown report and aggregated CSVs (implies --paper)")
    args = parser.parse_args()

    if args.export_dir:
        args.paper = True

    dirs = list(args.dirs)
    if args.all or not dirs:
        base = os.path.join(os.path.dirname(os.path.abspath(__file__)), "received_files", "NetworksLogs")
        dirs = sorted(glob.glob(os.path.join(base, "tailscale_suite_*")))

    if not dirs:
        print("No suite directories found.", file=sys.stderr)
        sys.exit(1)

    summaries = []
    for d in dirs:
        if os.path.isdir(d):
            summaries.append(analyze_suite(d, verbose_runs=not args.brief, paper=args.paper, export_dir=args.export_dir))
        else:
            print(f"Skipping non-directory: {d}", file=sys.stderr)

    print("=" * 90)
    print("CROSS-SUITE SUMMARY")
    print("=" * 90)
    for s in summaries:
        pct = (100.0 * s["ok"] / s["total"]) if s["total"] else 0.0
        print(f"  {s['name']:35s} : {s['ok']:3d}/{s['total']:3d} OK ({pct:5.1f}%) | {s.get('counts', {})}")


if __name__ == "__main__":
    main()
