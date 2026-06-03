"""
마스터 JSON → RTTM / SegLST / JiWER 정답셋 변환 스크립트

마스터 JSON 스키마:
{
  "session_id": "debate_001",
  "audio_file": "debate_001.wav",
  "duration": 600.0,
  "segments": [
    {
      "start": 272.0,
      "end": 281.0,
      "speaker": "S1_moderator",
      "text": "추가로 저희는 이 논의를 시작하기 전에..."
    },
    ...
  ]
}

산출물:
1. {session_id}.rttm        → pyannote.metrics 평가용 (DER, JER 등)
2. {session_id}.seglst.json → MeetEval 평가용 (cpWER/cpCER)
3. {session_id}.ref.txt     → JiWER 평가용 (화자 무시한 텍스트, CER 계산)
4. {session_id}.ref.syl.txt → JiWER 음절 단위 CER용 (선택, 동일 전처리 일관성)

사용 예:
    python build_groundtruth.py master.json --outdir ./groundtruth
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import unicodedata
from pathlib import Path
from typing import Any


# ---------------------------------------------------------------------------
# 1. 텍스트 전처리 (한국어 음절 단위 평가용)
# ---------------------------------------------------------------------------

# 한글 음절 블록: 가(U+AC00) ~ 힣(U+D7A3)
HANGUL_SYLLABLE = re.compile(r"[\uAC00-\uD7A3]")

# 평가 시 일반적으로 무시하는 문장부호
PUNCT_PATTERN = re.compile(r"[\.,\?!\"'`~\-_:;()\[\]{}<>·…«»“”‘’\u3000]")


def normalize_text(text: str) -> str:
    """
    벤더 출력과 정답 모두에 동일하게 적용해야 하는 표준 정규화.

    - 유니코드 NFC 정규화 (자모 분리/결합 차이 흡수)
    - 문장부호 제거
    - 연속 공백 단일화
    - 양쪽 공백 제거
    """
    text = unicodedata.normalize("NFC", text)
    text = PUNCT_PATTERN.sub(" ", text)
    text = re.sub(r"\s+", " ", text)
    return text.strip()


def to_syllable_tokens(text: str) -> str:
    """
    한국어 음절 단위 CER 평가를 위한 토큰화.

    cpWER을 cpCER로 쓰려면 '음절 = 토큰'으로 만들어야 한다.
    공백을 제거한 후 한글 음절 사이에 공백을 삽입.
    한글이 아닌 토큰(영문 단어/숫자)은 그대로 토큰 단위로 둔다.

    예: "안녕하세요 ABC 123" → "안 녕 하 세 요 ABC 123"
    """
    text = normalize_text(text)
    tokens: list[str] = []
    buf: list[str] = []  # 비-한글 연속 문자(영문/숫자) 버퍼

    def flush_buf() -> None:
        if buf:
            tokens.append("".join(buf))
            buf.clear()

    for ch in text:
        if ch.isspace():
            flush_buf()
            continue
        if HANGUL_SYLLABLE.match(ch):
            flush_buf()
            tokens.append(ch)
        else:
            buf.append(ch)
    flush_buf()
    return " ".join(tokens)


# ---------------------------------------------------------------------------
# 2. 마스터 JSON 로드 + 검증
# ---------------------------------------------------------------------------


class MasterJsonError(ValueError):
    """마스터 JSON 검증 실패."""


def load_master(path: Path) -> dict[str, Any]:
    with path.open("r", encoding="utf-8") as f:
        data = json.load(f)
    validate_master(data)
    return data


def normalize_segments(data: dict[str, Any]) -> None:
    """
    세그먼트 필드명 정규화: start_time→start, end_time→end, words→text.
    두 가지 형식을 모두 지원한다.
    """
    for seg in data.get("segments", []):
        if "start_time" in seg and "start" not in seg:
            seg["start"] = seg.pop("start_time")
        if "end_time" in seg and "end" not in seg:
            seg["end"] = seg.pop("end_time")
        if "words" in seg and "text" not in seg:
            seg["text"] = seg.pop("words")


def validate_master(data: dict[str, Any]) -> None:
    required_top = {"session_id", "duration", "segments"}
    missing = required_top - data.keys()
    if missing:
        raise MasterJsonError(f"최상위 필드 누락: {missing}")

    if not isinstance(data["segments"], list) or not data["segments"]:
        raise MasterJsonError("segments는 비어있지 않은 리스트여야 합니다.")

    normalize_segments(data)

    duration = float(data["duration"])
    prev_start = -1.0

    for i, seg in enumerate(data["segments"]):
        required_seg = {"start", "end", "speaker", "text"}
        missing = required_seg - seg.keys()
        if missing:
            raise MasterJsonError(f"segment[{i}] 필드 누락: {missing}")

        start = float(seg["start"])
        end = float(seg["end"])

        if start < 0:
            raise MasterJsonError(f"segment[{i}] start<0: {start}")
        if end <= start:
            raise MasterJsonError(f"segment[{i}] end<=start: {start} → {end}")
        if end > duration + 1e-3:
            raise MasterJsonError(
                f"segment[{i}] end({end})가 duration({duration})을 초과합니다."
            )
        if start < prev_start - 1e-3:
            # 순서가 뒤집힌 경우 경고 수준에서 막음 (overlap은 허용, 순서 역전은 금지)
            raise MasterJsonError(
                f"segment[{i}] start({start})가 이전 start({prev_start})보다 작습니다. "
                "segments는 start 오름차순이어야 합니다."
            )
        if not str(seg["speaker"]).strip():
            raise MasterJsonError(f"segment[{i}] speaker가 비어있습니다.")

        prev_start = start


# ---------------------------------------------------------------------------
# 3. RTTM 작성 (pyannote.metrics용)
# ---------------------------------------------------------------------------


def write_rttm(data: dict[str, Any], out_path: Path) -> None:
    """
    RTTM 한 줄 포맷:
        SPEAKER <file-id> <ch> <start> <duration> <NA> <NA> <speaker> <NA> <NA>

    - file-id: 확장자 없는 session_id 권장
    - channel: 1 고정
    - 시간/지속시간: 초 단위, 소수점 둘째 자리까지 표기 (관례)
    """
    file_id = data["session_id"]
    lines: list[str] = []
    for seg in data["segments"]:
        start = float(seg["start"])
        dur = float(seg["end"]) - start
        # 화자 라벨에 공백이 있으면 RTTM 파싱이 깨지므로 '_'로 치환
        speaker = re.sub(r"\s+", "_", str(seg["speaker"]).strip())
        lines.append(
            f"SPEAKER {file_id} 1 {start:.2f} {dur:.2f} <NA> <NA> {speaker} <NA> <NA>"
        )
    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


# ---------------------------------------------------------------------------
# 4. SegLST 작성 (MeetEval용)
# ---------------------------------------------------------------------------


def build_seglst(data: dict[str, Any], syllable_mode: bool) -> list[dict[str, Any]]:
    """
    MeetEval SegLST(JSON) 포맷:
        [
          {
            "session_id": "...",
            "start_time": float,
            "end_time": float,
            "speaker": "...",
            "words": "공백으로 구분된 토큰들"
          },
          ...
        ]

    syllable_mode=True 이면 'words'를 음절 단위로 분리한 문자열로 넣는다.
    이 경우 MeetEval의 cpWER이 사실상 cpCER이 된다.
    """
    file_id = data["session_id"]
    out: list[dict[str, Any]] = []
    for seg in data["segments"]:
        text = seg["text"]
        words = to_syllable_tokens(text) if syllable_mode else normalize_text(text)
        out.append(
            {
                "session_id": file_id,
                "start_time": float(seg["start"]),
                "end_time": float(seg["end"]),
                "speaker": str(seg["speaker"]).strip(),
                "words": words,
            }
        )
    return out


def write_seglst(data: dict[str, Any], out_path: Path, syllable_mode: bool) -> None:
    seglst = build_seglst(data, syllable_mode=syllable_mode)
    with out_path.open("w", encoding="utf-8") as f:
        json.dump(seglst, f, ensure_ascii=False, indent=2)


# ---------------------------------------------------------------------------
# 5. JiWER용 평문 텍스트 작성
# ---------------------------------------------------------------------------


def write_jiwer_text(data: dict[str, Any], out_path: Path, syllable_mode: bool) -> None:
    """
    JiWER로 CER 계산할 때 쓸 참조 텍스트.
    화자 무시하고 시간순으로 이어붙인다.

    - syllable_mode=False: 정규화된 텍스트 그대로 (JiWER이 cer() 호출 시 문자 단위로 비교)
    - syllable_mode=True : 음절 사이 공백 삽입한 형태 (wer() 호출 시 음절 단위 토큰화 보장)

    JiWER 사용 시 권장 흐름:
      from jiwer import cer
      score = cer(reference_text, hypothesis_text)
    """
    parts: list[str] = []
    for seg in data["segments"]:
        text = seg["text"]
        parts.append(to_syllable_tokens(text) if syllable_mode else normalize_text(text))
    out_path.write_text(" ".join(parts) + "\n", encoding="utf-8")


# ---------------------------------------------------------------------------
# 6. 요약 리포트 (수기 검수 도우미)
# ---------------------------------------------------------------------------


def print_summary(data: dict[str, Any]) -> None:
    segs = data["segments"]
    speakers: dict[str, dict[str, float]] = {}
    overlaps = 0
    gaps: list[float] = []

    for i, seg in enumerate(segs):
        spk = str(seg["speaker"]).strip()
        dur = float(seg["end"]) - float(seg["start"])
        s = speakers.setdefault(spk, {"count": 0, "total_dur": 0.0})
        s["count"] += 1
        s["total_dur"] += dur

        if i > 0:
            prev_end = float(segs[i - 1]["end"])
            cur_start = float(seg["start"])
            if cur_start < prev_end - 1e-3:
                overlaps += 1
            else:
                gaps.append(cur_start - prev_end)

    print(f"[요약] session_id = {data['session_id']}")
    print(f"  총 segment 수 : {len(segs)}")
    print(f"  총 화자 수    : {len(speakers)}")
    print(f"  duration      : {data['duration']:.2f}s")
    print(f"  overlap 구간  : {overlaps}건")
    if gaps:
        print(f"  평균 침묵 간격: {sum(gaps)/len(gaps):.2f}s (max {max(gaps):.2f}s)")
    print("  화자별 통계:")
    for spk, s in sorted(speakers.items(), key=lambda x: -x[1]["total_dur"]):
        print(f"    - {spk:24s}  발화 {int(s['count']):3d}개  총 {s['total_dur']:7.2f}s")


# ---------------------------------------------------------------------------
# 7. CLI
# ---------------------------------------------------------------------------


def main() -> int:
    parser = argparse.ArgumentParser(
        description="마스터 JSON에서 RTTM/SegLST/JiWER 정답셋을 생성합니다."
    )
    parser.add_argument("master_json", type=Path, help="마스터 JSON 경로")
    parser.add_argument(
        "--outdir",
        type=Path,
        default=Path("./groundtruth"),
        help="출력 디렉토리 (기본 ./groundtruth)",
    )
    parser.add_argument(
        "--no-syllable",
        action="store_true",
        help="음절 단위 변환본을 생성하지 않음 (기본은 생성)",
    )
    args = parser.parse_args()

    try:
        data = load_master(args.master_json)
    except (json.JSONDecodeError, MasterJsonError) as e:
        print(f"[오류] 마스터 JSON 로드 실패: {e}", file=sys.stderr)
        return 1

    args.outdir.mkdir(parents=True, exist_ok=True)
    sid = data["session_id"]

    # 1. RTTM
    rttm_path = args.outdir / f"{sid}.rttm"
    write_rttm(data, rttm_path)
    print(f"[OK] RTTM           → {rttm_path}")

    # 2. SegLST (단어 모드 = 정규화된 원문)
    seglst_word_path = args.outdir / f"{sid}.seglst.json"
    write_seglst(data, seglst_word_path, syllable_mode=False)
    print(f"[OK] SegLST (word)  → {seglst_word_path}")

    # 3. JiWER 참조 텍스트 (문자 단위 CER용)
    jiwer_path = args.outdir / f"{sid}.ref.txt"
    write_jiwer_text(data, jiwer_path, syllable_mode=False)
    print(f"[OK] JiWER ref      → {jiwer_path}")

    # 4. 음절 단위 산출물 (cpCER 계산용)
    if not args.no_syllable:
        seglst_syl_path = args.outdir / f"{sid}.seglst.syl.json"
        write_seglst(data, seglst_syl_path, syllable_mode=True)
        print(f"[OK] SegLST (syl)   → {seglst_syl_path}  ※ MeetEval cpCER용")

        jiwer_syl_path = args.outdir / f"{sid}.ref.syl.txt"
        write_jiwer_text(data, jiwer_syl_path, syllable_mode=True)
        print(f"[OK] JiWER syl ref  → {jiwer_syl_path}")

    print()
    print_summary(data)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
