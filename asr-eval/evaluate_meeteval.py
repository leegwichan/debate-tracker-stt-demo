"""
MeetEval 기반 cpWER / cpCER 평가 스크립트

화자 귀속(speaker-attributed) 음성인식 정확도를 평가합니다.
cpWER/cpCER은 화자 매핑을 최적으로 찾은 뒤 어절/음절 단위 오류율을
측정하므로, 화자분리 + 음성인식을 동시에 반영하는 종합 지표입니다.

입력:
  - 정답 SegLST JSON  (build_groundtruth.py로 생성)
  - 벤더 출력 SegLST JSON (동일 스키마)

평가 모드:
  1. 어절 cpWER  — seglst.json 사용 (공백 단위 토큰)
  2. 음절 cpCER  — seglst.syl.json 사용 (음절 단위 토큰, 권장)

산출물:
  - 종합 지표 테이블 (cpWER/cpCER, Sub/Del/Ins, 화자 매칭 등)
  - 화자별 오류율 테이블
  - 벤더 비교 순위표 (여러 벤더 시)

사용 예:
    # 음절 cpCER (권장)
    python evaluate_meeteval.py \\
        --ref groundtruth/debate_voting_001.seglst.syl.json \\
        --hyp vendor_a.seglst.syl.json

    # 어절 cpWER
    python evaluate_meeteval.py \\
        --ref groundtruth/debate_voting_001.seglst.json \\
        --hyp vendor_a.seglst.json \\
        --mode word

    # 벤더 4사 비교
    python evaluate_meeteval.py \\
        --ref groundtruth/debate_voting_001.seglst.syl.json \\
        --hyp vendor_a.syl.json vendor_b.syl.json vendor_c.syl.json vendor_d.syl.json

벤더 SegLST 생성 시 정규화 일관성:
    from build_groundtruth import normalize_text, to_syllable_tokens
    # 어절 모드: normalize_text(vendor_text)
    # 음절 모드: to_syllable_tokens(vendor_text)
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any

import jiwer
from meeteval.io import SegLST
from meeteval.wer import cp_word_error_rate, CPErrorRate

from build_groundtruth import normalize_text, to_syllable_tokens


# ---------------------------------------------------------------------------
# 1. SegLST 로드 + 벤더 출력 정규화
# ---------------------------------------------------------------------------


def load_seglst(path: Path) -> SegLST:
    seglst = SegLST.load(str(path))
    if len(seglst) == 0:
        print(f"[오류] SegLST 파일이 비어있습니다: {path}", file=sys.stderr)
        sys.exit(1)
    return seglst


def normalize_hypothesis_seglst(
    raw_text_segments: list[dict[str, Any]], syllable_mode: bool
) -> list[dict[str, Any]]:
    """
    벤더 원본 텍스트를 정답과 동일한 정규화를 적용하여 SegLST로 변환한다.
    이미 정규화된 SegLST를 입력하는 경우 이 함수를 거칠 필요 없음.
    """
    out = []
    for seg in raw_text_segments:
        text = seg["words"]
        words = to_syllable_tokens(text) if syllable_mode else normalize_text(text)
        out.append({**seg, "words": words})
    return out


# ---------------------------------------------------------------------------
# 2. cpWER / cpCER 계산
# ---------------------------------------------------------------------------


def compute_cp_error_rate(ref: SegLST, hyp: SegLST) -> CPErrorRate:
    return cp_word_error_rate(ref, hyp)


def compute_per_speaker(
    ref: SegLST, hyp: SegLST, assignment: tuple[tuple[str, str | None], ...]
) -> list[dict[str, Any]]:
    """
    화자 매핑(assignment)을 기반으로 화자별 오류율을 계산한다.
    cpWER이 결정한 최적 매핑을 사용하므로 공정한 비교가 된다.
    """
    rows = []
    for ref_spk, hyp_spk in assignment:
        # 과탐 화자 (정답에 없는 화자) — 건너뜀
        if ref_spk is None:
            continue

        ref_segs = ref.filter(lambda s, rs=ref_spk: s["speaker"] == rs)
        ref_words = " ".join(s["words"] for s in ref_segs)
        ref_token_count = len(ref_words.split())
        ref_dur = sum(float(s["end_time"]) - float(s["start_time"]) for s in ref_segs)

        if hyp_spk is None:
            rows.append({
                "ref_speaker": ref_spk,
                "hyp_speaker": "(누락)",
                "error_rate": 1.0,
                "ref_tokens": ref_token_count,
                "substitutions": 0,
                "deletions": ref_token_count,
                "insertions": 0,
                "duration": ref_dur,
                "segments": len(ref_segs),
            })
            continue

        hyp_segs = hyp.filter(lambda s, hs=hyp_spk: s["speaker"] == hs)
        hyp_words = " ".join(s["words"] for s in hyp_segs)

        result = jiwer.process_words(ref_words, hyp_words)

        rows.append({
            "ref_speaker": ref_spk,
            "hyp_speaker": hyp_spk,
            "error_rate": result.wer,
            "ref_tokens": ref_token_count,
            "substitutions": result.substitutions,
            "deletions": result.deletions,
            "insertions": result.insertions,
            "duration": ref_dur,
            "segments": len(ref_segs),
        })
    return rows


# ---------------------------------------------------------------------------
# 3. 테이블 출력
# ---------------------------------------------------------------------------


def _fmt_pct(val: float) -> str:
    return f"{val * 100:.2f}%"


def _print_table(headers: list[str], rows: list[list[str]], col_aligns: list[str] | None = None) -> None:
    """간단한 ASCII 테이블 출력."""
    widths = [len(h) for h in headers]
    for row in rows:
        for i, cell in enumerate(row):
            widths[i] = max(widths[i], len(cell))

    if col_aligns is None:
        col_aligns = ["<"] * len(headers)

    sep = "+-" + "-+-".join("-" * w for w in widths) + "-+"

    def fmt_row(cells: list[str]) -> str:
        parts = []
        for cell, w, align in zip(cells, widths, col_aligns):
            if align == ">":
                parts.append(cell.rjust(w))
            else:
                parts.append(cell.ljust(w))
        return "| " + " | ".join(parts) + " |"

    print(sep)
    print(fmt_row(headers))
    print(sep)
    for row in rows:
        print(fmt_row(row))
    print(sep)


def print_summary_table(
    hyp_path: Path, cp: CPErrorRate, mode: str
) -> None:
    """종합 지표 테이블."""
    metric_name = "cpCER" if mode == "syllable" else "cpWER"
    unit = "음절" if mode == "syllable" else "어절"

    headers = ["지표", "값"]
    rows = [
        [f"{metric_name} (오류율)", _fmt_pct(cp.error_rate)],
        [f"정답 {unit} 수", str(cp.length)],
        ["총 오류 수", str(cp.errors)],
        ["Substitution", str(cp.substitutions)],
        ["Deletion", str(cp.deletions)],
        ["Insertion", str(cp.insertions)],
        ["정답 화자 수", str(cp.scored_speaker)],
        ["누락 화자 (missed)", str(cp.missed_speaker)],
        ["과탐 화자 (false alarm)", str(cp.falarm_speaker)],
    ]
    aligns = ["<", ">"]

    print(f"\n  [{hyp_path.name}] 종합 지표 ({metric_name})")
    _print_table(headers, rows, aligns)


def print_speaker_table(
    per_speaker: list[dict[str, Any]], mode: str
) -> None:
    """화자별 오류율 테이블."""
    metric_name = "cpCER" if mode == "syllable" else "cpWER"
    unit = "음절" if mode == "syllable" else "어절"

    headers = ["정답화자", "매칭화자", metric_name, f"{unit}수", "Sub", "Del", "Ins", "발화시간", "세그먼트"]
    aligns = ["<", "<", ">", ">", ">", ">", ">", ">", ">"]

    sorted_rows = sorted(per_speaker, key=lambda r: -r["duration"])
    rows = []
    for r in sorted_rows:
        rows.append([
            r["ref_speaker"],
            r["hyp_speaker"],
            _fmt_pct(r["error_rate"]),
            str(r["ref_tokens"]),
            str(r["substitutions"]),
            str(r["deletions"]),
            str(r["insertions"]),
            f"{r['duration']:.1f}s",
            str(r["segments"]),
        ])

    print(f"\n  화자별 {metric_name}")
    _print_table(headers, rows, aligns)


def print_ranking(
    results: list[tuple[Path, CPErrorRate]], mode: str
) -> None:
    """벤더 비교 순위표."""
    metric_name = "cpCER" if mode == "syllable" else "cpWER"

    headers = ["순위", "벤더", metric_name, "오류수", f"토큰수", "Sub", "Del", "Ins", "화자누락"]
    aligns = [">", "<", ">", ">", ">", ">", ">", ">", ">"]

    ranked = sorted(results, key=lambda x: x[1].error_rate)
    rows = []
    for rank, (hp, cp) in enumerate(ranked, 1):
        rows.append([
            str(rank),
            hp.stem,
            _fmt_pct(cp.error_rate),
            str(cp.errors),
            str(cp.length),
            str(cp.substitutions),
            str(cp.deletions),
            str(cp.insertions),
            str(cp.missed_speaker),
        ])

    print(f"\n  [벤더 비교 순위] {metric_name} 기준")
    _print_table(headers, rows, aligns)


def print_assignment_table(
    results: list[tuple[Path, CPErrorRate]]
) -> None:
    """화자 매핑(assignment) 비교 테이블."""
    all_ref_speakers: list[str] = []
    for _, cp in results:
        for ref_spk, _ in cp.assignment:
            if ref_spk is not None and ref_spk not in all_ref_speakers:
                all_ref_speakers.append(ref_spk)

    headers = ["정답화자"] + [hp.stem for hp, _ in results]
    aligns = ["<"] + ["<"] * len(results)

    rows = []
    for ref_spk in all_ref_speakers:
        row = [ref_spk]
        for _, cp in results:
            matched = None
            for r, h in cp.assignment:
                if r == ref_spk:
                    matched = h
                    break
            row.append(matched if matched else "(누락)")
        rows.append(row)

    print("\n  [화자 매핑 비교] 정답화자 → 벤더 매칭")
    _print_table(headers, rows, aligns)


# ---------------------------------------------------------------------------
# 4. CLI
# ---------------------------------------------------------------------------


def main() -> int:
    parser = argparse.ArgumentParser(
        description="MeetEval 기반 cpWER/cpCER 평가 (화자 귀속 음성인식 정확도)"
    )
    parser.add_argument(
        "--ref", type=Path, required=True,
        help="정답 SegLST JSON 경로 (seglst.json 또는 seglst.syl.json)",
    )
    parser.add_argument(
        "--hyp", type=Path, nargs="+", required=True,
        help="벤더 출력 SegLST JSON 경로 (여러 개 가능)",
    )
    parser.add_argument(
        "--mode",
        choices=["syllable", "word"],
        default="syllable",
        help="평가 단위: syllable(음절, cpCER) 또는 word(어절, cpWER). 기본 syllable",
    )
    args = parser.parse_args()

    ref = load_seglst(args.ref)
    metric_name = "cpCER" if args.mode == "syllable" else "cpWER"

    all_results: list[tuple[Path, CPErrorRate]] = []
    all_per_speaker: list[tuple[Path, list[dict[str, Any]]]] = []

    print("=" * 70)
    print(f"[MeetEval 평가]  {metric_name}  |  정답: {args.ref}")
    print("=" * 70)

    for hyp_path in args.hyp:
        if not hyp_path.exists():
            print(f"[오류] 파일을 찾을 수 없습니다: {hyp_path}", file=sys.stderr)
            return 1

        hyp = load_seglst(hyp_path)
        cp = compute_cp_error_rate(ref, hyp)
        per_speaker = compute_per_speaker(ref, hyp, cp.assignment)

        all_results.append((hyp_path, cp))
        all_per_speaker.append((hyp_path, per_speaker))

        print_summary_table(hyp_path, cp, args.mode)
        print_speaker_table(per_speaker, args.mode)

    # 벤더 비교
    if len(all_results) > 1:
        print_ranking(all_results, args.mode)
        print_assignment_table(all_results)

    print()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
