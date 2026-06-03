"""
벤더 전사 JSON → 평가용 포맷 변환 스크립트

test_set/ 내 벤더별 JSON 파일을 각 평가 스크립트가 요구하는 형식으로 변환합니다.

산출물 (벤더별):
  1. {vendor}.rttm           → evaluate_diarization.py용
  2. {vendor}.seglst.json    → evaluate_meeteval.py (어절)
  3. {vendor}.seglst.syl.json→ evaluate_meeteval.py (음절, cpCER)
  4. {vendor}.hyp.txt        → evaluate_cer.py (문자 CER)
  5. {vendor}.hyp.syl.txt    → evaluate_cer.py (음절 CER)

사용 예:
    python convert_vendor.py test_set/debate_public_initiative_001_azure.json --outdir ./vendor_hyp
    python convert_vendor.py test_set/*.json --outdir ./vendor_hyp --session-id debate_voting_001
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from build_groundtruth import normalize_text, to_syllable_tokens


def load_vendor_json(path: Path) -> dict:
    with path.open("r", encoding="utf-8") as f:
        return json.load(f)


def write_rttm(segments: list[dict], session_id: str, out_path: Path) -> None:
    lines = []
    for seg in segments:
        start = float(seg["start"])
        dur = float(seg["end"]) - start
        speaker = re.sub(r"\s+", "_", str(seg["speaker"]).strip())
        lines.append(
            f"SPEAKER {session_id} 1 {start:.2f} {dur:.2f} <NA> <NA> {speaker} <NA> <NA>"
        )
    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def write_seglst(segments: list[dict], session_id: str, out_path: Path, syllable_mode: bool) -> None:
    out = []
    for seg in segments:
        text = seg["text"]
        words = to_syllable_tokens(text) if syllable_mode else normalize_text(text)
        out.append({
            "session_id": session_id,
            "start_time": float(seg["start"]),
            "end_time": float(seg["end"]),
            "speaker": str(seg["speaker"]).strip(),
            "words": words,
        })
    with out_path.open("w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)


def write_hyp_text(segments: list[dict], out_path: Path, syllable_mode: bool) -> None:
    parts = []
    for seg in segments:
        text = seg["text"]
        parts.append(to_syllable_tokens(text) if syllable_mode else normalize_text(text))
    out_path.write_text(" ".join(parts) + "\n", encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description="벤더 전사 JSON → 평가용 포맷 변환")
    parser.add_argument("inputs", type=Path, nargs="+", help="벤더 JSON 파일 경로")
    parser.add_argument("--outdir", type=Path, default=Path("./vendor_hyp"), help="출력 디렉토리")
    parser.add_argument("--session-id", type=str, default=None,
                        help="session_id 오버라이드 (정답과 일치시키기 위해)")
    parser.add_argument("--zero-origin", action="store_true",
                        help="첫 세그먼트 start를 0.00으로 맞추고 전체 타임스탬프를 상대 조정")
    args = parser.parse_args()

    args.outdir.mkdir(parents=True, exist_ok=True)

    for inp in args.inputs:
        data = load_vendor_json(inp)
        segments = data["segments"]
        session_id = args.session_id or data.get("session_id", inp.stem)

        # 벤더명 추출: 공통 접두사(session_id + "_") 제거 후 나머지를 벤더명으로 사용
        # 예: debate_001_azure → azure, debate_001_azure_corrected → azure_corrected
        raw_sid = data.get("session_id", "")
        if raw_sid and inp.stem.startswith(raw_sid + "_"):
            vendor = inp.stem[len(raw_sid) + 1:]
        else:
            vendor = inp.stem.split("_")[-1]

        # --zero-origin: 첫 세그먼트의 start를 기준으로 전체 오프셋 조정
        if args.zero_origin and segments:
            offset = float(segments[0]["start"])
            if offset > 0:
                for seg in segments:
                    seg["start"] = float(seg["start"]) - offset
                    seg["end"] = float(seg["end"]) - offset
                print(f"\n[변환] {inp.name} → vendor={vendor}, session_id={session_id}")
                print(f"  [조정] 시작시간 오프셋 -{offset:.2f}s 적용 (zero-origin)")
            else:
                print(f"\n[변환] {inp.name} → vendor={vendor}, session_id={session_id}")
                print(f"  [조정] 시작시간 이미 0.00s (조정 불필요)")
        else:
            print(f"\n[변환] {inp.name} → vendor={vendor}, session_id={session_id}")

        # 1. RTTM
        rttm_path = args.outdir / f"{vendor}.rttm"
        write_rttm(segments, session_id, rttm_path)
        print(f"  [OK] RTTM           → {rttm_path}")

        # 2. SegLST (어절)
        seglst_path = args.outdir / f"{vendor}.seglst.json"
        write_seglst(segments, session_id, seglst_path, syllable_mode=False)
        print(f"  [OK] SegLST (word)  → {seglst_path}")

        # 3. SegLST (음절)
        seglst_syl_path = args.outdir / f"{vendor}.seglst.syl.json"
        write_seglst(segments, session_id, seglst_syl_path, syllable_mode=True)
        print(f"  [OK] SegLST (syl)   → {seglst_syl_path}")

        # 4. 평문 텍스트 (문자 CER)
        hyp_txt_path = args.outdir / f"{vendor}.hyp.txt"
        write_hyp_text(segments, hyp_txt_path, syllable_mode=False)
        print(f"  [OK] hyp text       → {hyp_txt_path}")

        # 5. 평문 텍스트 (음절 CER)
        hyp_syl_path = args.outdir / f"{vendor}.hyp.syl.txt"
        write_hyp_text(segments, hyp_syl_path, syllable_mode=True)
        print(f"  [OK] hyp syl text   → {hyp_syl_path}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
