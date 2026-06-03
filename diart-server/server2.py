#!/usr/bin/env python3
"""
pyannote 배치 방식 실시간 화자분리 WebSocket 서버 (2초 간격).

원본 serve.py의 배치 파이프라인을 유지하되,
처리 간격을 10초 → 2초로 줄여 화자 전환 민감도를 높인다.
전체 오디오를 누적하여 재처리하므로 화자 레이블 일관성이 높다.

serve.py (diart 스트리밍) 대비:
  - 장점: 전체 컨텍스트 기반 → 화자 레이블 안정적, 긴 대화에서 정확도 높음
  - 단점: 처리 시간이 오디오 길이에 비례하여 증가, 2초마다 전체 재처리 부하
"""

import argparse
import asyncio
import json
import logging
import os
import traceback

import numpy as np
import websockets

logging.basicConfig(level=logging.INFO, format="%(asctime)s [pyannote-batch] %(message)s")
logger = logging.getLogger(__name__)

SAMPLE_RATE = 16000

# --- torchaudio 호환 패치 ---
import torchaudio
from dataclasses import dataclass

if not hasattr(torchaudio, "AudioMetaData"):
    @dataclass
    class _AudioMetaData:
        sample_rate: int = 0
        num_frames: int = 0
        num_channels: int = 0
        bits_per_sample: int = 0
        encoding: str = ""
    torchaudio.AudioMetaData = _AudioMetaData
if not hasattr(torchaudio, "info"):
    torchaudio.info = lambda *a, **k: torchaudio.AudioMetaData()
if not hasattr(torchaudio, "list_audio_backends"):
    torchaudio.list_audio_backends = lambda: ["soundfile"]
if not hasattr(torchaudio, "set_audio_backend"):
    torchaudio.set_audio_backend = lambda x: None

import torch
_original_torch_load = torch.load
def _patched_torch_load(*args, **kwargs):
    kwargs["weights_only"] = False
    return _original_torch_load(*args, **kwargs)
torch.load = _patched_torch_load
# -----------------------------------------------------------

# pyannote pipeline 로드
PIPELINE = None
TORCH_DEVICE = None
try:
    from pyannote.audio import Pipeline
    import torch

    hf_token = os.environ.get("HF_TOKEN", "")
    if hf_token:
        logger.info("pyannote 파이프라인 로딩 중...")
        models = [
            "pyannote/speaker-diarization-3.1",
            "pyannote/speaker-diarization-community-1",
        ]
        for model_id in models:
            try:
                logger.info("모델 시도: %s", model_id)
                PIPELINE = Pipeline.from_pretrained(model_id, use_auth_token=hf_token)
                logger.info("모델 로드 성공: %s", model_id)
                break
            except Exception as e:
                logger.warning("모델 %s 로드 실패: %s", model_id, e)
                PIPELINE = None

        if PIPELINE is not None:
            TORCH_DEVICE = torch.device(
                "mps" if torch.backends.mps.is_available()
                else "cuda" if torch.cuda.is_available()
                else "cpu"
            )
            PIPELINE.to(TORCH_DEVICE)
            logger.info("pyannote 파이프라인 로드 완료 (device=%s)", TORCH_DEVICE)
    else:
        logger.warning("HF_TOKEN 환경변수 없음 — 더미 모드로 동작")
except ImportError as e:
    logger.warning("pyannote.audio 미설치: %s — 더미 모드로 동작", e)
except Exception as e:
    logger.error("pyannote 파이프라인 로드 실패: %s — 더미 모드로 동작", e)


def run_diarization(waveform_np, sample_rate):
    """동기적으로 pyannote 파이프라인을 실행한다."""
    import torch
    waveform = torch.tensor(waveform_np, dtype=torch.float32).unsqueeze(0)
    input_data = {"waveform": waveform, "sample_rate": sample_rate}
    return PIPELINE(input_data)


async def handle_client(websocket):
    addr = websocket.remote_address
    logger.info("클라이언트 연결: %s", addr)

    all_audio = np.array([], dtype=np.float32)
    chunk_count = 0
    process_interval = 2.0   # ★ 2초마다 처리
    window_sec = 60.0        # ★ 최근 60초 윈도우 처리 (화자 구분 컨텍스트 확보)
    last_process_len = 0
    processing = False       # 중복 처리 방지 플래그

    try:
        async for message in websocket:
            if not isinstance(message, bytes):
                continue

            chunk = np.frombuffer(message, dtype=np.int16).astype(np.float32) / 32768.0
            all_audio = np.concatenate([all_audio, chunk])
            chunk_count += 1

            if chunk_count % 50 == 0:
                logger.info("오디오 수신 중: chunks=%d, total=%.1fs",
                            chunk_count, len(all_audio) / SAMPLE_RATE)

            total_sec = len(all_audio) / SAMPLE_RATE
            last_process_sec = last_process_len / SAMPLE_RATE

            # 처리 중이 아니고, 마지막 처리 이후 process_interval초 이상 새 오디오가 쌓이면 처리
            if PIPELINE is not None and not processing \
                    and (total_sec - last_process_sec) >= process_interval:
                processing = True
                last_process_len = len(all_audio)

                # 최근 window_sec초만 추출하여 처리 (속도 확보)
                window_samples = int(window_sec * SAMPLE_RATE)
                if len(all_audio) > window_samples:
                    audio_to_process = all_audio[-window_samples:]
                    window_offset = (len(all_audio) - window_samples) / SAMPLE_RATE
                else:
                    audio_to_process = all_audio.copy()
                    window_offset = 0.0

                logger.info("pyannote 처리 시작: window=%.1fs~%.1fs (total=%.1fs)",
                            window_offset, total_sec, total_sec)
                try:
                    diarization = await asyncio.to_thread(
                        run_diarization, audio_to_process, SAMPLE_RATE)

                    annotation = getattr(diarization, 'speaker_diarization', diarization)

                    # BATCH_START → 세그먼트들 → BATCH_END
                    await websocket.send(json.dumps({"type": "BATCH_START"}))

                    count = 0
                    for turn, _, speaker in annotation.itertracks(yield_label=True):
                        # 윈도우 오프셋을 더해 절대 타임스탬프로 변환
                        segment = {
                            "speaker": speaker,
                            "start": round(turn.start + window_offset, 3),
                            "end": round(turn.end + window_offset, 3),
                        }
                        await websocket.send(json.dumps(segment))
                        count += 1

                    await websocket.send(json.dumps({"type": "BATCH_END"}))

                    logger.info("pyannote 처리 완료: %d segments (window=%.1fs~%.1fs)",
                                count, window_offset, total_sec)

                except Exception as e:
                    logger.error("pyannote 처리 에러: %s\n%s", e, traceback.format_exc())
                finally:
                    processing = False

    except websockets.exceptions.ConnectionClosed:
        logger.info("클라이언트 연결 종료: %s", addr)
    except Exception as e:
        logger.error("핸들러 에러: %s\n%s", e, traceback.format_exc())


async def main(port):
    mode = "pyannote-batch (2s)" if PIPELINE is not None else "더미(PIPELINE 미로드)"
    logger.info("화자분리 서버 시작: port=%d, mode=%s, interval=%.1fs", port, mode, 2.0)
    async with websockets.serve(handle_client, "0.0.0.0", port):
        await asyncio.Future()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="pyannote 배치 화자분리 서버 (2초 간격)")
    parser.add_argument("--port", type=int, default=7007, help="WebSocket 포트 (기본: 7007)")
    parser.add_argument("--interval", type=float, default=2.0, help="처리 간격 (초, 기본: 2)")
    args = parser.parse_args()

    asyncio.run(main(args.port))
