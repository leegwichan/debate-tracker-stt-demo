"""
화자분리(Speaker Diarization) 평가 스크립트

pyannote.metrics를 활용하여 DER, JER을 측정하고
matplotlib 기반 시각화 대시보드를 생성합니다.

입력:
  - 정답 RTTM (build_groundtruth.py로 생성)
  - 벤더 출력 RTTM (스트리밍 등에서 생성된 가설)

산출물:
  1. 터미널: DER/JER + 상세 분석 (miss/false alarm/confusion)
  2. PNG 대시보드: 타임라인 비교, 오류 분해, 화자별 분석

사용 예:
    # 단일 벤더
    python evaluate_diarization.py \\
        --ref groundtruth/debate_voting_001.rttm \\
        --hyp vendor_a.rttm

    # 여러 벤더 비교
    python evaluate_diarization.py \\
        --ref groundtruth/debate_voting_001.rttm \\
        --hyp vendor_a.rttm vendor_b.rttm vendor_c.rttm vendor_d.rttm

    # collar 0.5초 적용 + 출력 디렉토리 지정
    python evaluate_diarization.py \\
        --ref groundtruth/debate_voting_001.rttm \\
        --hyp vendor_a.rttm \\
        --collar 0.5 \\
        --outdir ./results
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path
from typing import Any

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import matplotlib.patches as mpatches
from matplotlib.gridspec import GridSpec
import matplotlib.font_manager as fm

# macOS 한글 폰트 설정
_korean_font = None
for _candidate in [
    "/System/Library/Fonts/AppleSDGothicNeo.ttc",
    "/System/Library/Fonts/Supplemental/AppleGothic.ttf",
]:
    if Path(_candidate).exists():
        _korean_font = fm.FontProperties(fname=_candidate).get_name()
        break
if _korean_font:
    plt.rcParams["font.family"] = _korean_font
plt.rcParams["axes.unicode_minus"] = False

from pyannote.core import Annotation, Segment
from pyannote.database.util import load_rttm
from pyannote.metrics.diarization import (
    DiarizationErrorRate,
    JaccardErrorRate,
)


# ---------------------------------------------------------------------------
# 1. RTTM 로드
# ---------------------------------------------------------------------------


def load_single_rttm(path: Path) -> Annotation:
    """RTTM 파일에서 Annotation 하나를 로드한다."""
    annotations = load_rttm(str(path))
    if not annotations:
        print(f"[오류] RTTM 파일이 비어있습니다: {path}", file=sys.stderr)
        sys.exit(1)
    if len(annotations) > 1:
        print(
            f"[경고] RTTM에 여러 URI가 있습니다. 첫 번째만 사용합니다: {path}",
            file=sys.stderr,
        )
    uri = next(iter(annotations))
    return annotations[uri]


# ---------------------------------------------------------------------------
# 2. DER / JER 계산
# ---------------------------------------------------------------------------


def compute_metrics(
    ref: Annotation, hyp: Annotation, collar: float, skip_overlap: bool
) -> dict[str, Any]:
    """DER, JER 및 상세 컴포넌트를 계산한다."""
    der_metric = DiarizationErrorRate(collar=collar, skip_overlap=skip_overlap)
    jer_metric = JaccardErrorRate(collar=collar, skip_overlap=skip_overlap)

    der_detail = der_metric(ref, hyp, detailed=True)
    jer_value = jer_metric(ref, hyp)

    total = der_detail["total"]

    return {
        "der": der_detail["diarization error rate"],
        "jer": jer_value,
        "miss": der_detail["missed detection"],
        "false_alarm": der_detail["false alarm"],
        "confusion": der_detail["confusion"],
        "correct": der_detail["correct"],
        "total": total,
        "miss_pct": der_detail["missed detection"] / total if total else 0,
        "fa_pct": der_detail["false alarm"] / total if total else 0,
        "conf_pct": der_detail["confusion"] / total if total else 0,
    }


def compute_per_speaker(
    ref: Annotation, hyp: Annotation, collar: float, skip_overlap: bool
) -> dict[str, dict[str, float]]:
    """
    화자별 DER을 계산한다.

    각 화자의 정답 구간(UEM)에서 miss/confusion/fa를 측정한다.
    정답 타임라인을 UEM으로 사용하여 다른 화자 구간의 false alarm이
    과도하게 잡히는 문제를 방지한다.
    """
    results = {}
    for speaker in sorted(ref.labels()):
        ref_spk = ref.subset([speaker])
        uem = ref_spk.get_timeline().support()
        der_metric = DiarizationErrorRate(collar=collar, skip_overlap=skip_overlap)
        detail = der_metric(ref_spk, hyp, uem=uem, detailed=True)
        total = detail["total"]
        results[speaker] = {
            "der": detail["diarization error rate"],
            "total": total,
            "miss": detail["missed detection"],
            "false_alarm": detail["false alarm"],
            "confusion": detail["confusion"],
        }
    return results


# ---------------------------------------------------------------------------
# 3. 터미널 출력
# ---------------------------------------------------------------------------


def print_results(
    hyp_path: Path, metrics: dict[str, Any], per_speaker: dict[str, dict[str, float]]
) -> None:
    print(f"\n  벤더: {hyp_path}")
    print(f"  DER : {metrics['der']:.4f}  ({metrics['der'] * 100:.2f}%)")
    print(f"  JER : {metrics['jer']:.4f}  ({metrics['jer'] * 100:.2f}%)")
    print(f"  총 정답 시간: {metrics['total']:.2f}s")
    print(
        f"  Miss: {metrics['miss']:.2f}s ({metrics['miss_pct'] * 100:.1f}%)  "
        f"FA: {metrics['false_alarm']:.2f}s ({metrics['fa_pct'] * 100:.1f}%)  "
        f"Confusion: {metrics['confusion']:.2f}s ({metrics['conf_pct'] * 100:.1f}%)"
    )
    print()
    print("  [화자별 DER]")
    for spk, s in per_speaker.items():
        print(
            f"    {spk:16s}  DER={s['der'] * 100:6.2f}%  "
            f"({s['total']:.1f}s 중 miss={s['miss']:.1f}s  "
            f"fa={s['false_alarm']:.1f}s  conf={s['confusion']:.1f}s)"
        )


# ---------------------------------------------------------------------------
# 4. 시각화 대시보드
# ---------------------------------------------------------------------------

# 화자별 색상 팔레트
COLORS = [
    "#4C72B0", "#DD8452", "#55A868", "#C44E52", "#8172B3",
    "#937860", "#DA8BC3", "#8C8C8C", "#CCB974", "#64B5CD",
]


def _speaker_color_map(labels: list[str]) -> dict[str, str]:
    return {spk: COLORS[i % len(COLORS)] for i, spk in enumerate(sorted(labels))}


def _draw_timeline(
    ax: plt.Axes,
    annotation: Annotation,
    color_map: dict[str, str],
    y_center: float,
    bar_height: float,
) -> None:
    """Annotation의 세그먼트를 가로 바로 그린다."""
    for seg, _, label in annotation.itertracks(yield_label=True):
        ax.barh(
            y_center,
            seg.duration,
            left=seg.start,
            height=bar_height,
            color=color_map.get(label, "#AAAAAA"),
            edgecolor="white",
            linewidth=0.3,
        )


def generate_dashboard(
    ref: Annotation,
    hyp_entries: list[tuple[Path, Annotation, dict[str, Any], dict[str, dict[str, float]]]],
    collar: float,
    out_path: Path,
) -> None:
    """PNG 대시보드를 생성한다."""
    n_hyps = len(hyp_entries)

    # 전체 화자 라벨 수집 (ref + 모든 hyp)
    all_labels = set(ref.labels())
    for _, hyp_ann, _, _ in hyp_entries:
        all_labels.update(hyp_ann.labels())
    color_map = _speaker_color_map(sorted(all_labels))

    # 레이아웃: 타임라인(위) + 오류 분해 바(아래왼) + 화자별 DER(아래오른)
    fig_height = 3 + 1.2 * n_hyps + 4
    fig = plt.figure(figsize=(16, fig_height), facecolor="white")
    gs = GridSpec(2, 2, figure=fig, height_ratios=[3 + 1.2 * n_hyps, 4], hspace=0.35, wspace=0.3)

    # ── 패널 1: 타임라인 비교 ──
    ax_timeline = fig.add_subplot(gs[0, :])

    # 정답 타임라인 (맨 위)
    y_positions = []
    y_labels = []

    y = n_hyps  # 정답이 가장 위
    _draw_timeline(ax_timeline, ref, color_map, y, 0.6)
    y_positions.append(y)
    y_labels.append("REF (정답)")

    for i, (hyp_path, hyp_ann, _, _) in enumerate(hyp_entries):
        y = n_hyps - 1 - i
        _draw_timeline(ax_timeline, hyp_ann, color_map, y, 0.6)
        y_positions.append(y)
        y_labels.append(hyp_path.stem)

    ax_timeline.set_yticks(y_positions)
    ax_timeline.set_yticklabels(y_labels, fontsize=10)
    ax_timeline.set_xlabel("시간 (초)", fontsize=10)
    ax_timeline.set_title(
        f"화자분리 타임라인 비교  (collar={collar}s)", fontsize=13, fontweight="bold"
    )
    ax_timeline.set_xlim(0, ref.get_timeline().extent().end * 1.02)

    # 범례
    legend_patches = [
        mpatches.Patch(color=color_map[spk], label=spk) for spk in sorted(color_map)
    ]
    ax_timeline.legend(
        handles=legend_patches, loc="upper right", fontsize=8, ncol=min(len(color_map), 5)
    )

    # ── 패널 2: DER 오류 분해 (stacked bar) ──
    ax_err = fig.add_subplot(gs[1, 0])

    vendor_names = [e[0].stem for e in hyp_entries]
    miss_vals = [e[2]["miss_pct"] * 100 for e in hyp_entries]
    fa_vals = [e[2]["fa_pct"] * 100 for e in hyp_entries]
    conf_vals = [e[2]["conf_pct"] * 100 for e in hyp_entries]

    x_pos = range(len(vendor_names))
    bars_miss = ax_err.bar(x_pos, miss_vals, color="#E74C3C", label="Miss")
    bars_fa = ax_err.bar(x_pos, fa_vals, bottom=miss_vals, color="#F39C12", label="False Alarm")
    bars_conf = ax_err.bar(
        x_pos,
        conf_vals,
        bottom=[m + f for m, f in zip(miss_vals, fa_vals)],
        color="#3498DB",
        label="Confusion",
    )

    # DER 수치 표시
    for i, entry in enumerate(hyp_entries):
        der_val = entry[2]["der"] * 100
        total_h = miss_vals[i] + fa_vals[i] + conf_vals[i]
        ax_err.text(i, total_h + 0.5, f"DER\n{der_val:.1f}%", ha="center", fontsize=9, fontweight="bold")

    ax_err.set_xticks(x_pos)
    ax_err.set_xticklabels(vendor_names, fontsize=9, rotation=15)
    ax_err.set_ylabel("오류 비율 (%)")
    ax_err.set_title("DER 오류 분해", fontsize=12, fontweight="bold")
    ax_err.legend(fontsize=9)

    # ── 패널 3: 화자별 DER 비교 ──
    ax_spk = fig.add_subplot(gs[1, 1])

    ref_speakers = sorted(ref.labels())
    n_spk = len(ref_speakers)
    bar_w = 0.8 / max(n_hyps, 1)

    for vi, (hyp_path, _, _, per_spk) in enumerate(hyp_entries):
        spk_ders = [per_spk.get(s, {}).get("der", 0) * 100 for s in ref_speakers]
        offsets = [j - 0.4 + bar_w * (vi + 0.5) for j in range(n_spk)]
        ax_spk.bar(
            offsets, spk_ders, width=bar_w * 0.9, label=hyp_path.stem,
            color=COLORS[vi % len(COLORS)], edgecolor="white",
        )

    ax_spk.set_xticks(range(n_spk))
    ax_spk.set_xticklabels(ref_speakers, fontsize=9)
    ax_spk.set_ylabel("DER (%)")
    ax_spk.set_title("화자별 DER", fontsize=12, fontweight="bold")
    if n_hyps > 1:
        ax_spk.legend(fontsize=8)

    plt.savefig(out_path, dpi=150, bbox_inches="tight")
    plt.close(fig)
    print(f"\n[OK] 대시보드 저장 → {out_path}")


# ---------------------------------------------------------------------------
# 5. CLI
# ---------------------------------------------------------------------------


def main() -> int:
    parser = argparse.ArgumentParser(
        description="pyannote.metrics 기반 화자분리(DER/JER) 평가 + 시각화 대시보드"
    )
    parser.add_argument(
        "--ref", type=Path, required=True, help="정답 RTTM 파일 경로"
    )
    parser.add_argument(
        "--hyp", type=Path, nargs="+", required=True, help="벤더 RTTM 파일 경로 (여러 개 가능)"
    )
    parser.add_argument(
        "--collar",
        type=float,
        default=0.25,
        help="경계 허용 오차(초). 화자 전환 경계 ±collar는 오류로 잡지 않음 (기본 0.25s)",
    )
    parser.add_argument(
        "--skip-overlap",
        action="store_true",
        help="겹침 구간을 평가에서 제외",
    )
    parser.add_argument(
        "--outdir",
        type=Path,
        default=Path("./results"),
        help="대시보드 PNG 저장 디렉토리 (기본 ./results)",
    )
    parser.add_argument(
        "--no-dashboard",
        action="store_true",
        help="시각화 대시보드를 생성하지 않음",
    )
    args = parser.parse_args()

    # 정답 로드
    ref = load_single_rttm(args.ref)

    # 벤더별 평가
    hyp_entries: list[tuple[Path, Annotation, dict[str, Any], dict[str, dict[str, float]]]] = []

    for hyp_path in args.hyp:
        if not hyp_path.exists():
            print(f"[오류] 파일을 찾을 수 없습니다: {hyp_path}", file=sys.stderr)
            return 1
        hyp = load_single_rttm(hyp_path)
        metrics = compute_metrics(ref, hyp, args.collar, args.skip_overlap)
        per_speaker = compute_per_speaker(ref, hyp, args.collar, args.skip_overlap)
        hyp_entries.append((hyp_path, hyp, metrics, per_speaker))

    # 터미널 출력
    print("=" * 60)
    print(f"[화자분리 평가]  정답: {args.ref}  |  collar={args.collar}s")
    print("=" * 60)

    for hyp_path, _, metrics, per_speaker in hyp_entries:
        print_results(hyp_path, metrics, per_speaker)

    # 순위표
    if len(hyp_entries) > 1:
        print("-" * 60)
        print("[DER 순위]")
        ranked = sorted(hyp_entries, key=lambda x: x[2]["der"])
        for rank, (hp, _, m, _) in enumerate(ranked, 1):
            print(f"  {rank}. {hp.stem:30s}  DER={m['der'] * 100:.2f}%  JER={m['jer'] * 100:.2f}%")

        print()
        print("[JER 순위]")
        ranked_jer = sorted(hyp_entries, key=lambda x: x[2]["jer"])
        for rank, (hp, _, m, _) in enumerate(ranked_jer, 1):
            print(f"  {rank}. {hp.stem:30s}  JER={m['jer'] * 100:.2f}%  DER={m['der'] * 100:.2f}%")

    # 대시보드 생성
    if not args.no_dashboard:
        args.outdir.mkdir(parents=True, exist_ok=True)
        ref_stem = args.ref.stem.replace(".rttm", "")
        dashboard_path = args.outdir / f"{ref_stem}_diarization_dashboard.png"
        generate_dashboard(ref, hyp_entries, args.collar, dashboard_path)

    print()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
