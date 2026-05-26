#!/usr/bin/env python3
"""
pyannote 기반 실시간 화자분리 WebSocket 서버.
"""

import argparse
import asyncio
import json
import logging
import os
import threading
import traceback

import numpy as np
import websockets

logging.basicConfig(level=logging.INFO, format="%(asctime)s [diart] %(message)s")
logger = logging.getLogger(__name__)

SAMPLE_RATE = 16000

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
                PIPELINE = Pipeline.from_pretrained(model_id, token=hf_token)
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

    # 전체 오디오를 누적하고, 주기적으로 누적된 전체에 대해 화자분리 실행
    # 긴 컨텍스트일수록 화자분리 정확도가 높아짐
    all_audio = np.array([], dtype=np.float32)
    chunk_count = 0
    process_interval = 10.0  # 10초마다 전체 재처리
    last_process_len = 0     # 마지막 처리 시 오디오 길이(samples)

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

            # 마지막 처리 이후 process_interval초 이상 새 오디오가 쌓이면 전체 재처리
            if PIPELINE is not None and (total_sec - last_process_sec) >= process_interval:
                audio_to_process = all_audio.copy()
                last_process_len = len(all_audio)

                logger.info("pyannote 처리 시작: total=%.1fs", total_sec)
                try:
                    diarization = await asyncio.to_thread(
                        run_diarization, audio_to_process, SAMPLE_RATE)

                    annotation = getattr(diarization, 'speaker_diarization', diarization)

                    # BATCH_START → 세그먼트들 → BATCH_END (클라이언트가 버퍼 교체)
                    await websocket.send(json.dumps({"type": "BATCH_START"}))

                    count = 0
                    for turn, _, speaker in annotation.itertracks(yield_label=True):
                        segment = {
                            "speaker": speaker,
                            "start": round(turn.start, 3),
                            "end": round(turn.end, 3),
                        }
                        await websocket.send(json.dumps(segment))
                        count += 1

                    await websocket.send(json.dumps({"type": "BATCH_END"}))

                    logger.info("pyannote 처리 완료: %d segments emit (total=%.1fs)",
                                count, total_sec)

                except Exception as e:
                    logger.error("pyannote 처리 에러: %s\n%s", e, traceback.format_exc())

    except websockets.exceptions.ConnectionClosed:
        logger.info("클라이언트 연결 종료: %s", addr)
    except Exception as e:
        logger.error("핸들러 에러: %s\n%s", e, traceback.format_exc())


async def main(port):
    mode = "pyannote" if PIPELINE is not None else "더미(PIPELINE 미로드)"
    logger.info("화자분리 서버 시작: port=%d, mode=%s", port, mode)
    async with websockets.serve(handle_client, "0.0.0.0", port):
        await asyncio.Future()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="pyannote 실시간 화자분리 WebSocket 서버")
    parser.add_argument("--port", type=int, default=7007, help="WebSocket 포트 (기본: 7007)")
    args = parser.parse_args()

    asyncio.run(main(args.port))
