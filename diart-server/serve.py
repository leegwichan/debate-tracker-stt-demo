#!/usr/bin/env python3
"""
diart 기반 실시간 화자분리 WebSocket 서버.
500ms 슬라이딩 윈도우 스텝으로 빠른 화자 전환 감지.
"""

import argparse
import asyncio
import json
import logging
import os
import traceback

import numpy as np
import websockets

logging.basicConfig(level=logging.INFO, format="%(asctime)s [diart] %(message)s")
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

PIPELINE = None
PIPELINE_CONFIG = None

try:
    from huggingface_hub import login as hf_login
    from pyannote.core import SlidingWindow, SlidingWindowFeature
    from diart import SpeakerDiarization, SpeakerDiarizationConfig
    from diart.models import SegmentationModel, EmbeddingModel

    hf_token = os.environ.get("HF_TOKEN", "")
    if hf_token:
        hf_login(token=hf_token)

        device = torch.device(
            "mps" if torch.backends.mps.is_available()
            else "cuda" if torch.cuda.is_available()
            else "cpu"
        )

        logger.info("diart 모델 로딩 중 (device=%s)...", device)
        seg_model = SegmentationModel.from_pyannote("pyannote/segmentation")
        logger.info("segmentation 모델 로드 완료")

        emb_model = EmbeddingModel.from_pyannote("pyannote/embedding")
        logger.info("embedding 모델 로드 완료")

        PIPELINE_CONFIG = SpeakerDiarizationConfig(
            segmentation=seg_model,
            embedding=emb_model,
            duration=5.0,        # 5초 슬라이딩 윈도우
            step=0.5,            # 500ms 스텝
            latency="min",       # 최소 지연
            tau_active=0.5,      # 발화 감지 임계값
            rho_update=0.1,      # 화자 임베딩 업데이트 최소 발화 비율
            delta_new=0.57,      # 새 화자 감지 임계값
            max_speakers=10,     # 토론 참여자 최대 수
            device=device,
        )
        PIPELINE = SpeakerDiarization(PIPELINE_CONFIG)
        logger.info("diart 파이프라인 로드 완료 (step=%.1fs, duration=%.1fs)",
                     PIPELINE_CONFIG.step, PIPELINE_CONFIG.duration)
    else:
        logger.warning("HF_TOKEN 환경변수 없음 — 더미 모드로 동작")

except ImportError as e:
    logger.warning("diart 미설치: %s — 더미 모드로 동작", e)
except Exception as e:
    logger.error("diart 파이프라인 로드 실패: %s\n%s — 더미 모드로 동작",
                 e, traceback.format_exc())


class SlidingWindowAssembler:
    """
    diart의 rearrange_audio_stream과 동일한 로직.
    step(500ms) 크기 청크를 누적하여 duration(5초) 슬라이딩 윈도우를 조합한다.
    """

    def __init__(self, duration_samples, step_samples, sample_rate):
        self.duration_samples = duration_samples
        self.step_samples = step_samples
        self.sample_rate = sample_rate
        self.chunk = None       # 현재 슬라이딩 윈도우 (1, samples)
        self.buffer = None      # step 이하의 잔여 버퍼
        self.start_time = 0.0

    def add_audio(self, audio_1d):
        """
        float32 1D 오디오를 받아 step만큼 쌓이면 5초 윈도우를 반환.
        반환값: SlidingWindowFeature 또는 None (아직 step만큼 안 쌓임)
        """
        value = audio_1d.reshape(1, -1)  # (1, samples)

        # 버퍼에 추가
        if self.buffer is None:
            self.buffer = value
        else:
            self.buffer = np.concatenate([self.buffer, value], axis=1)

        # step_samples 이상 쌓이면 윈도우 갱신
        if self.buffer.shape[1] < self.step_samples:
            return None

        # 버퍼에서 step만큼 꺼내기
        if self.buffer.shape[1] == self.step_samples:
            new_chunk, self.buffer = self.buffer, None
        else:
            new_chunk = self.buffer[:, :self.step_samples]
            self.buffer = self.buffer[:, self.step_samples:]

        # 기존 윈도우에 추가
        if self.chunk is not None:
            new_chunk = np.concatenate([self.chunk, new_chunk], axis=1)

        # duration 초과 시 앞부분 제거 (슬라이딩)
        if new_chunk.shape[1] > self.duration_samples:
            new_chunk = new_chunk[:, -self.duration_samples:]
            self.start_time += self.step_samples / self.sample_rate

        self.chunk = new_chunk

        # duration만큼 쌓여야 유효
        if self.chunk.shape[1] != self.duration_samples:
            return None

        # SlidingWindowFeature 생성: data=(samples, 1), SlidingWindow per-sample
        resolution = SlidingWindow(
            start=self.start_time,
            duration=1.0 / self.sample_rate,
            step=1.0 / self.sample_rate,
        )
        return SlidingWindowFeature(self.chunk.T, resolution)  # .T → (samples, 1)


def process_step(pipeline, chunk_feature):
    """diart 파이프라인에 5초 윈도우를 넘겨 화자분리 결과를 반환한다."""
    results = pipeline([chunk_feature])
    if results and results[0] is not None:
        return results[0]  # (Annotation, SlidingWindowFeature)
    return None


async def handle_client(websocket):
    addr = websocket.remote_address
    logger.info("클라이언트 연결: %s", addr)

    if PIPELINE is None or PIPELINE_CONFIG is None:
        logger.warning("파이프라인 미로드, 더미 모드")
        async for _ in websocket:
            pass
        return

    # 세션마다 파이프라인 상태 초기화
    PIPELINE.reset()

    duration_samples = int(np.rint(PIPELINE_CONFIG.duration * SAMPLE_RATE))
    step_samples = int(np.rint(PIPELINE_CONFIG.step * SAMPLE_RATE))
    assembler = SlidingWindowAssembler(duration_samples, step_samples, SAMPLE_RATE)

    chunk_count = 0
    step_count = 0

    try:
        async for message in websocket:
            if not isinstance(message, bytes):
                continue

            # int16 PCM → float32 [-1.0, 1.0]
            audio = np.frombuffer(message, dtype=np.int16).astype(np.float32) / 32768.0
            chunk_count += 1

            if chunk_count % 100 == 0:
                logger.info("오디오 수신 중: chunks=%d", chunk_count)

            # step만큼 쌓이면 5초 윈도우 생성
            window = assembler.add_audio(audio)
            if window is None:
                continue

            step_count += 1

            try:
                result = await asyncio.to_thread(process_step, PIPELINE, window)

                if result is not None:
                    annotation, _ = result

                    await websocket.send(json.dumps({"type": "BATCH_START"}))
                    seg_count = 0
                    for turn, _, speaker in annotation.itertracks(yield_label=True):
                        await websocket.send(json.dumps({
                            "speaker": speaker,
                            "start": round(turn.start, 3),
                            "end": round(turn.end, 3),
                        }))
                        seg_count += 1
                    await websocket.send(json.dumps({"type": "BATCH_END"}))

                    if seg_count > 0 and step_count % 5 == 0:
                        logger.info("step %d: %d segments", step_count, seg_count)

            except Exception as e:
                logger.error("step %d 처리 에러: %s\n%s",
                             step_count, e, traceback.format_exc())

    except websockets.exceptions.ConnectionClosed:
        logger.info("클라이언트 연결 종료: %s", addr)
    except Exception as e:
        logger.error("핸들러 에러: %s\n%s", e, traceback.format_exc())


async def main(port):
    mode = "diart (streaming)" if PIPELINE is not None else "더미(PIPELINE 미로드)"
    logger.info("화자분리 서버 시작: port=%d, mode=%s", port, mode)
    async with websockets.serve(handle_client, "0.0.0.0", port):
        await asyncio.Future()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="diart 실시간 화자분리 WebSocket 서버")
    parser.add_argument("--port", type=int, default=7007, help="WebSocket 포트 (기본: 7007)")
    args = parser.parse_args()

    asyncio.run(main(args.port))
