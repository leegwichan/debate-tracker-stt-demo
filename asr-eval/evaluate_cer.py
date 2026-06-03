"""
음성인식(ASR) CER 평가 스크립트

build_groundtruth.py가 생성한 정답 파일(ref.txt / ref.syl.txt)과
벤더 출력(hypothesis)을 비교하여 CER을 측정합니다.

평가 모드:
  1. 문자 CER  — ref.txt + jiwer.cer()
  2. 음절 CER  — ref.syl.txt + jiwer.wer() (음절을 토큰 단위로 비교)

정규화 일관성:
  벤더 출력에도 build_groundtruth의 normalize_text / to_syllable_tokens를
  동일하게 적용하여 공정한 비교를 보장합니다.

사용 예:
    # 문자 CER (기본)
    python evaluate_cer.py \\
        --ref groundtruth/debate_voting_001.ref.txt \\
        --hyp vendor_a.txt

    # 음절 CER
    python evaluate_cer.py \\
        --ref groundtruth/debate_voting_001.ref.syl.txt \\
        --hyp vendor_a.txt \\
        --syllable

    # 여러 벤더 비교
    python evaluate_cer.py \\
        --ref groundtruth/debate_voting_001.ref.txt \\
        --hyp vendor_a.txt vendor_b.txt vendor_c.txt vendor_d.txt
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

import jiwer

from build_groundtruth import normalize_text, to_syllable_tokens


def load_reference(path: Path) -> str:
    """이미 정규화된 정답 텍스트를 로드한다."""
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        print(f"[오류] 정답 파일이 비어있습니다: {path}", file=sys.stderr)
        sys.exit(1)
    return text


def load_hypothesis(path: Path, syllable_mode: bool) -> str:
    """
    벤더 출력 텍스트를 로드하고, 정답과 동일한 정규화를 적용한다.

    - syllable_mode=False: normalize_text만 적용 (문자 CER용)
    - syllable_mode=True:  to_syllable_tokens 적용 (음절 CER용)
    """
    raw = path.read_text(encoding="utf-8").strip()
    if not raw:
        print(f"[경고] 벤더 출력 파일이 비어있습니다: {path}", file=sys.stderr)
        return ""
    return to_syllable_tokens(raw) if syllable_mode else normalize_text(raw)


def evaluate(reference: str, hypothesis: str, syllable_mode: bool) -> dict[str, float]:
    """
    CER을 계산하여 결과 딕셔너리를 반환한다.

    - 문자 모드: jiwer.cer() 사용 (문자 단위 편집거리)
    - 음절 모드: jiwer.wer() 사용 (음절 토큰 단위 편집거리 = 사실상 CER)
    """
    if syllable_mode:
        output = jiwer.process_words(reference, hypothesis)
        return {
            "error_rate": output.wer,
            "substitutions": output.substitutions,
            "deletions": output.deletions,
            "insertions": output.insertions,
            "hits": output.hits,
            "ref_tokens": output.substitutions + output.deletions + output.hits,
        }
    else:
        output = jiwer.process_characters(reference, hypothesis)
        return {
            "error_rate": output.cer,
            "substitutions": output.substitutions,
            "deletions": output.deletions,
            "insertions": output.insertions,
            "hits": output.hits,
            "ref_tokens": output.substitutions + output.deletions + output.hits,
        }


def print_result(
    hyp_path: Path, result: dict[str, float], syllable_mode: bool
) -> None:
    mode_label = "음절 CER (syllable)" if syllable_mode else "문자 CER (character)"
    unit = "음절" if syllable_mode else "문자"

    print(f"  파일: {hyp_path}")
    print(f"  모드: {mode_label}")
    print(f"  CER : {result['error_rate']:.4f}  ({result['error_rate'] * 100:.2f}%)")
    print(f"  정답 {unit} 수: {result['ref_tokens']}")
    print(
        f"  Hits: {result['hits']}  "
        f"Sub: {result['substitutions']}  "
        f"Del: {result['deletions']}  "
        f"Ins: {result['insertions']}"
    )


def main() -> int:
    parser = argparse.ArgumentParser(
        description="JiWER 기반 음성인식 CER 평가 스크립트"
    )
    parser.add_argument(
        "--ref",
        type=Path,
        required=True,
        help="정답 파일 경로 (ref.txt 또는 ref.syl.txt)",
    )
    parser.add_argument(
        "--hyp",
        type=Path,
        nargs="+",
        required=True,
        help="벤더 출력 파일 경로 (여러 개 가능)",
    )
    parser.add_argument(
        "--syllable",
        action="store_true",
        help="음절 단위 CER 평가 모드 (ref.syl.txt 사용 시 지정)",
    )
    args = parser.parse_args()

    reference = load_reference(args.ref)

    results: list[tuple[Path, dict[str, float]]] = []

    for hyp_path in args.hyp:
        if not hyp_path.exists():
            print(f"[오류] 파일을 찾을 수 없습니다: {hyp_path}", file=sys.stderr)
            return 1

        hypothesis = load_hypothesis(hyp_path, syllable_mode=args.syllable)
        result = evaluate(reference, hypothesis, syllable_mode=args.syllable)
        results.append((hyp_path, result))

    # 결과 출력
    print("=" * 60)
    mode_label = "음절 CER" if args.syllable else "문자 CER"
    print(f"[평가 결과] {mode_label}  |  정답: {args.ref}")
    print("=" * 60)

    for hyp_path, result in results:
        print()
        print_result(hyp_path, result, syllable_mode=args.syllable)

    # 여러 벤더 비교 시 순위표
    if len(results) > 1:
        print()
        print("-" * 60)
        print("[순위]")
        ranked = sorted(results, key=lambda x: x[1]["error_rate"])
        for rank, (hyp_path, result) in enumerate(ranked, 1):
            print(
                f"  {rank}. {hyp_path.name:30s}  "
                f"CER = {result['error_rate'] * 100:.2f}%"
            )

    print()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
