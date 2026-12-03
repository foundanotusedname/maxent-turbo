#!/usr/bin/env python3
"""Generate publication-quality SoftwareX figures (300 DPI PNG + vector PDF) and summary tables."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np


def _load(path: Path) -> dict | None:
    return json.loads(path.read_text(encoding="utf-8")) if path.is_file() else None


def _setup_style() -> None:
    plt.rcParams.update({
        "font.family": "DejaVu Sans",
        "font.size": 9.5,
        "axes.titlesize": 10.5,
        "axes.labelsize": 9.5,
        "legend.fontsize": 8.5,
        "xtick.labelsize": 8.5,
        "ytick.labelsize": 8.5,
        "axes.spines.top": False,
        "axes.spines.right": False,
        "figure.dpi": 300,
    })


def plot_fig1_ablation_and_cross_impl(e2: dict | None, e1a: dict | None, out_dir: Path) -> None:
    if not e2 and not e1a:
        return
    cols = (1 if e2 else 0) + (1 if e1a else 0)
    fig, axes = plt.subplots(1, cols, figsize=(5.8 * cols, 4.2), constrained_layout=True)
    if cols == 1:
        axes = [axes]
    ax_i = 0

    if e2 and "e2_ablation" in e2:
        ax = axes[ax_i]; ax_i += 1
        steps = e2["e2_ablation"]["steps"]
        label_map = {
            "0a_official_344_mxe_to_asc": "Official 3.4.4\n(MXE->ASC)",
            "0b_official_344_mxe_to_mxe": "Official 3.4.4\n(MXE->MXE)",
            "1a_round1_mxe_to_asc": "R1 Buffered\n(MXE->ASC)",
            "1b_round1_mxe_to_mxe": "R1 Buffered\n(MXE->MXE)",
            "2a_backend_exact_asc": "ExactFmt\n(MXE->ASC)",
            "2b_shared_mask_exact_asc": "Shared Mask\n(MXE->ASC)",
            "3_matrix_geotiff_p1_f32": "Matrix p=1\n(GeoTIFF F32)",
            "4_matrix_geotiff_p8_f32": "Matrix p=8\n(GeoTIFF F32)",
            "5_matrix_geotiff_p8_binary_u8": "Matrix p=8\n(GeoTIFF U8)",
        }
        labels = [label_map.get(s["stage"], s["stage"]) for s in steps]
        meds = [s["wall_seconds"]["median"] for s in steps]
        iqrs = [s["wall_seconds"]["iqr"] / 2.0 for s in steps]
        colors = ["#8c8c8c" if s["stage"].startswith("0") else ("#4c78a8" if s["stage"].startswith(("1", "2")) else "#e45756") for s in steps]
        y = np.arange(len(labels))
        bars = ax.barh(y, meds, xerr=iqrs, color=colors, edgecolor="#222222", linewidth=0.6, capsize=3)
        ax.set_yticks(y)
        ax.set_yticklabels(labels)
        ax.invert_yaxis()
        ax.set_xlabel("Median Wall-Clock Time (s)")
        ax.set_title("(a) Stepwise Ablation Ladder (8400x8400, 12 layers)")
        for bar, val, err in zip(bars, meds, iqrs):
            ax.text(val + err + max(meds) * 0.02, bar.get_y() + bar.get_height() / 2.0, f"{val:.1f}s", va="center", fontsize=8)
        ax.set_xlim(0, max(m + e for m, e in zip(meds, iqrs)) * 1.18)
        ax.grid(axis="x", linestyle="--", alpha=0.35)

    if e1a and "e1a_projection" in e1a:
        ax = axes[ax_i]
        sp_list = e1a["e1a_projection"]["species_results"]
        sp = sp_list[0]
        engines = [
            ("Official\n3.4.4", sp["official_maxent_344"]["total_from_mxe_seconds"], sp["official_maxent_344"]["peak_rss_mib"], "#8c8c8c"),
        ]
        if sp["r_terra_predict"].get("status") != "skipped":
            engines.append(("R terra\n(1T)", sp["r_terra_predict"]["wall_seconds"]["median"], sp["r_terra_predict"]["peak_rss_mib"]["median"], "#f58518"))
        engines.append(("Py+GDAL\n(1T)", sp["python_rasterio_numpy"]["wall_seconds"]["median"], sp["python_rasterio_numpy"]["peak_rss_mib"]["median"], "#72b7b2"))
        if "python_rasterio_numpy_mt" in sp:
            pm = sp["python_rasterio_numpy_mt"]
            engines.append((f"Py+GDAL\n({pm.get('workers', 8)}T)", pm["wall_seconds"]["median"], pm["peak_rss_mib"]["median"], "#54a24b"))
        for k, td in sorted(sp["maxent_turbo"].items()):
            engines.append((f"Turbo\n({k[1:]}T)", td["wall_seconds"]["median"], td["peak_rss_mib"]["median"], "#e45756"))

        x = np.arange(len(engines))
        walls = [e[1] for e in engines]
        peaks = [e[2] for e in engines]
        cols_bar = [e[3] for e in engines]
        bars = ax.bar(x, walls, color=cols_bar, edgecolor="#222222", linewidth=0.6, width=0.58)
        ax.set_xticks(x)
        ax.set_xticklabels([e[0] for e in engines])
        ax.set_ylabel("Median Wall-Clock Time (s)")
        ax.set_title(f"(b) Cross-Engine Benchmark ({sp['species']}, 3 members)")
        for bar, w_val, p_val in zip(bars, walls, peaks):
            ax.text(bar.get_x() + bar.get_width() / 2.0, w_val + max(walls) * 0.02,
                    f"{w_val:.1f}s\n({p_val:.0f} MiB)", ha="center", va="bottom", fontsize=7.8)
        ax.set_ylim(0, max(walls) * 1.22)
        ax.grid(axis="y", linestyle="--", alpha=0.35)

    fig.savefig(out_dir / "fig1_ablation_and_cross_engine.png", dpi=300)
    fig.savefig(out_dir / "fig1_ablation_and_cross_engine.pdf")
    plt.close(fig)


def plot_fig2_scaling_and_stages(e3: dict | None, e4: dict | None, e5: dict | None, out_dir: Path) -> None:
    panels = [p for p in (e3, e4, e5) if p]
    if not panels:
        return
    fig, axes = plt.subplots(1, len(panels), figsize=(4.8 * len(panels), 4.0), constrained_layout=True)
    if len(panels) == 1:
        axes = [axes]
    ax_i = 0

    if e3 and "e3_species_scaling" in e3:
        ax = axes[ax_i]; ax_i += 1
        rows = e3["e3_species_scaling"]["scaling"]
        ns = [r["species_count"] for r in rows]
        g_med = [r["grouped"]["wall_seconds"]["median"] for r in rows]
        ax.plot(ns, g_med, marker="o", linewidth=2.0, color="#e45756", label="Shared-input grouped job")
        s_ns = [r["species_count"] for r in rows if "separate" in r]
        s_med = [r["separate"]["wall_seconds"]["median"] for r in rows if "separate" in r]
        if s_ns:
            ax.plot(s_ns, s_med, marker="s", linestyle="--", linewidth=1.8, color="#4c78a8", label="Separate per-species jobs")
        ax.set_xlabel("Number of Species (x3 replicate members)")
        ax.set_ylabel("Median Wall-Clock Time (s)")
        ax.set_title("(a) Shared-Scenario Species Scaling")
        ax.legend(frameon=False)
        ax.grid(True, linestyle="--", alpha=0.35)

    if e4 and "e4_strong_scaling" in e4:
        ax = axes[ax_i]; ax_i += 1
        wloads = e4["e4_strong_scaling"]["workloads"]
        # Pick largest workload for stage breakdown + speedup
        key = sorted(wloads.keys(), key=lambda k: int(k.split("_")[0]))[-1]
        rows = wloads[key]
        ps = [str(r["parallelism"]) for r in rows]
        x = np.arange(len(ps))
        st_read = [r["stage_median_seconds"]["read_decompress"] for r in rows]
        st_comp = [max(0.0, r["stage_median_seconds"]["compute_and_write"] - r["stage_median_seconds"]["read_decompress"] - r["stage_median_seconds"]["commit_fsync"]) for r in rows]
        st_comm = [r["stage_median_seconds"]["commit_fsync"] for r in rows]
        st_other = [r["stage_median_seconds"]["prepare"] + r["stage_median_seconds"]["artifact_verify"] for r in rows]
        ax.bar(x, st_read, label="Read + Decompress", color="#4c78a8")
        ax.bar(x, st_comp, bottom=st_read, label="Compute + Encode", color="#e45756")
        b2 = np.add(st_read, st_comp)
        ax.bar(x, st_comm, bottom=b2, label="Checkpoint fsync", color="#f58518")
        b3 = np.add(b2, st_comm)
        ax.bar(x, st_other, bottom=b3, label="Prepare + Verify", color="#72b7b2")
        ax.set_xticks(x)
        ax.set_xticklabels(ps)
        ax.set_xlabel("Parallelism (worker threads)")
        ax.set_ylabel("Median Stage Time (s)")
        ax.set_title(f"(b) Strong Scaling & Breakdown ({key.replace('_', ' ')})")
        ax.legend(frameon=False, fontsize=7.5)
        ax.grid(axis="y", linestyle="--", alpha=0.35)

    if e5 and "e5_complexity" in e5:
        ax = axes[ax_i]; ax_i += 1
        ms = sorted(e5["e5_complexity"]["models"], key=lambda m: m["non_zero_features"])
        nz = [m["non_zero_features"] for m in ms]
        for pkey, col, mk in (("p1", "#4c78a8", "s"), ("p8", "#e45756", "o")):
            if pkey in ms[0]["results"]:
                tp = [m["results"][pkey]["throughput_mpixels_per_sec"] for m in ms]
                ax.plot(nz, tp, marker=mk, linewidth=1.8, color=col, label=f"parallelism={pkey[1:]}")
        ax.set_xlabel("Non-Zero Model Features")
        ax.set_ylabel("Throughput (Mpixels/s)")
        ax.set_title("(c) Model Complexity Sensitivity")
        ax.legend(frameon=False)
        ax.grid(True, linestyle="--", alpha=0.35)

    fig.savefig(out_dir / "fig2_scaling_and_complexity.png", dpi=300)
    fig.savefig(out_dir / "fig2_scaling_and_complexity.pdf")
    plt.close(fig)


def plot_fig3_memory_and_faults(e6: dict | None, e9: dict | None, out_dir: Path) -> None:
    if not e6 and not e9:
        return
    cols = (1 if e6 else 0) + (1 if e9 else 0)
    fig, axes = plt.subplots(1, cols, figsize=(5.4 * cols, 3.8), constrained_layout=True)
    if cols == 1:
        axes = [axes]
    ax_i = 0

    if e6 and "e6_bounded_memory" in e6:
        ax = axes[ax_i]; ax_i += 1
        rows = [r for r in e6["e6_bounded_memory"]["budget_sweep"] if r["status"] == "completed"]
        budgets = [r["memory_budget_mib"] for r in rows]
        actual = [r["peak_concurrent_rss_mib"] for r in rows]
        planned = [r["peak_planned_mib"] for r in rows]
        x = np.arange(len(budgets))
        ax.bar(x - 0.18, planned, width=0.34, color="#72b7b2", label="Planned peak")
        ax.bar(x + 0.18, actual, width=0.34, color="#e45756", label="Observed peak RSS")
        ax.plot(x, budgets, color="#222222", linestyle="--", marker="_", markersize=14, linewidth=1.3, label="Budget cap")
        ax.set_xticks(x)
        ax.set_xticklabels([f"{b} MiB" for b in budgets])
        ax.set_ylabel("Memory (MiB)")
        ax.set_title("(a) Global 43200x21600 Bounded-Memory Sweep")
        ax.legend(frameon=False)
        ax.grid(axis="y", linestyle="--", alpha=0.35)

    if e9 and "e9_fault_injection" in e9:
        ax = axes[ax_i]
        trials = [t for t in e9["e9_fault_injection"]["trials"] if t.get("sha256_exact_match")]
        delays = [t["kill_delay_s"] for t in trials]
        reused = [t["reused_blocks"] for t in trials]
        ax.scatter(delays, reused, color="#4c78a8", edgecolor="#222222", s=38, alpha=0.85)
        ax.set_xlabel("Randomized Hard-Kill Delay (s)")
        ax.set_ylabel("Committed Blocks Reused on Resume")
        tot = e9["e9_fault_injection"]["trials_total"]
        ok = e9["e9_fault_injection"]["trials_exact_sha256_match"]
        ax.set_title(f"(b) Crash-Recovery Fault Injection ({ok}/{tot} SHA-256 Exact)")
        ax.grid(True, linestyle="--", alpha=0.35)

    fig.savefig(out_dir / "fig3_memory_and_fault_recovery.png", dpi=300)
    fig.savefig(out_dir / "fig3_memory_and_fault_recovery.pdf")
    plt.close(fig)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--results-dir", type=Path, required=True)
    parser.add_argument("--figures-dir", type=Path, required=True)
    args = parser.parse_args()

    _setup_style()
    args.figures_dir.mkdir(parents=True, exist_ok=True)
    e1 = _load(args.results_dir / "e1_cross_impl.json") or _load(args.results_dir / "e1a_projection.json")
    e2 = _load(args.results_dir / "e2.json")
    e3 = _load(args.results_dir / "e3.json")
    e4 = _load(args.results_dir / "e4.json")
    e5 = _load(args.results_dir / "e5.json")
    e6 = _load(args.results_dir / "e6.json")
    e9 = _load(args.results_dir / "e9.json") or _load(args.results_dir / "e9_fault_injection.json")

    plot_fig1_ablation_and_cross_impl(e2, e1, args.figures_dir)
    plot_fig2_scaling_and_stages(e3, e4, e5, args.figures_dir)
    plot_fig3_memory_and_faults(e6, e9, args.figures_dir)
    print(f"Generated figures in {args.figures_dir}")


if __name__ == "__main__":
    main()
