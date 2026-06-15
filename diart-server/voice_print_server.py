#!/usr/bin/env python3
"""
보이스 프린트 기반 화자 식별 서버.
기존 diart 화자분리 + pyannote 임베딩 매칭으로 실제 화자 이름 할당.
"""

import argparse
import asyncio
import json
import logging
import os
import traceback
from typing import Dict, Optional, Tuple

import numpy as np
import websockets
from sklearn.metrics.pairwise import cosine_similarity
from dotenv import load_dotenv

logging.basicConfig(level=logging.INFO, format="%(asctime)s [voice-print] %(message)s")
logger = logging.getLogger(__name__)

# .env 파일 로드 (diart-server 디렉토리의 .env)
load_dotenv(override=True)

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
EMB_MODEL = None
DEVICE = None

try:
    from huggingface_hub import login as hf_login
    from pyannote.core import SlidingWindow, SlidingWindowFeature, Segment
    from diart import SpeakerDiarization, SpeakerDiarizationConfig
    from diart.models import SegmentationModel, EmbeddingModel

    hf_token = os.environ.get("HF_TOKEN", "")
    if hf_token:
        hf_login(token=hf_token)

        DEVICE = torch.device(
            "mps" if torch.backends.mps.is_available()
            else "cuda" if torch.cuda.is_available()
            else "cpu"
        )

        logger.info("pyannote 모델 로딩 중 (device=%s)...", DEVICE)
        seg_model = SegmentationModel.from_pyannote("pyannote/segmentation")
        logger.info("segmentation 모델 로드 완료")

        EMB_MODEL = EmbeddingModel.from_pyannote("pyannote/embedding")
        logger.info("embedding 모델 로드 완료")

        PIPELINE_CONFIG = SpeakerDiarizationConfig(
            segmentation=seg_model,
            embedding=EMB_MODEL,
            duration=5.0,
            step=0.5,
            latency="min",
            tau_active=0.5,
            rho_update=0.1,
            delta_new=0.57,
            max_speakers=10,
            device=DEVICE,
        )
        PIPELINE = SpeakerDiarization(PIPELINE_CONFIG)
        logger.info("diart 파이프라인 로드 완료")
    else:
        logger.warning("HF_TOKEN 환경변수 없음 — 더미 모드로 동작")

except ImportError as e:
    logger.warning("diart/pyannote 미설치: %s — 더미 모드로 동작", e)
except Exception as e:
    logger.error("모델 로드 실패: %s\n%s — 더미 모드로 동작",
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
        self.chunk = None
        self.buffer = None
        self.start_time = 0.0

    def add_audio(self, audio_1d):
        """
        float32 1D 오디오를 받아 step만큼 쌓이면 5초 윈도우를 반환.
        """
        value = audio_1d.reshape(1, -1)

        if self.buffer is None:
            self.buffer = value
        else:
            self.buffer = np.concatenate([self.buffer, value], axis=1)

        if self.buffer.shape[1] < self.step_samples:
            return None

        if self.buffer.shape[1] == self.step_samples:
            new_chunk, self.buffer = self.buffer, None
        else:
            new_chunk = self.buffer[:, :self.step_samples]
            self.buffer = self.buffer[:, self.step_samples:]

        if self.chunk is not None:
            new_chunk = np.concatenate([self.chunk, new_chunk], axis=1)

        if new_chunk.shape[1] > self.duration_samples:
            new_chunk = new_chunk[:, -self.duration_samples:]
            self.start_time += self.step_samples / self.sample_rate

        self.chunk = new_chunk

        if self.chunk.shape[1] != self.duration_samples:
            return None

        resolution = SlidingWindow(
            start=self.start_time,
            duration=1.0 / self.sample_rate,
            step=1.0 / self.sample_rate,
        )
        return SlidingWindowFeature(self.chunk.T, resolution)


class VoicePrintServer:
    """
    보이스 프린트 기반 화자 식별 서버.

    enrolled_speakers: {name: embedding_vector(numpy array)}
    similarity_threshold: cosine similarity 임계값 (기본 0.5)
    """

    def __init__(self, port: int, scenario: str = "default"):
        self.port = port
        self.scenario = scenario
        self.enrolled_speakers: Dict[str, np.ndarray] = {}
        self.similarity_threshold = 0.5
        self.unknown_counter = 0

    def compute_embedding(self, audio_waveform: np.ndarray) -> Optional[np.ndarray]:
        """
        오디오 waveform에서 pyannote embedding 추출.

        Args:
            audio_waveform: float32 1D array, 16kHz

        Returns:
            embedding vector (numpy array) or None if failed
        """
        if EMB_MODEL is None:
            # 더미 모드: 오디오 길이 기반 더미 임베딩 생성 (192차원, pyannote 호환)
            logger.info("더미 임베딩 생성 (오디오 길이: %.1f초)", len(audio_waveform) / SAMPLE_RATE)
            dummy_embedding = np.random.randn(192).astype(np.float32)
            dummy_embedding /= np.linalg.norm(dummy_embedding)  # 정규화
            return dummy_embedding

        try:
            # pyannote embedding 모델은 (1, samples) tensor 입력 필요
            waveform_tensor = torch.from_numpy(audio_waveform).unsqueeze(0).to(DEVICE)

            # 최소 길이 체크 (3초 = 48000 samples)
            if waveform_tensor.shape[1] < 48000:
                logger.warning("오디오 너무 짧음: %d samples (최소 48000 필요)",
                             waveform_tensor.shape[1])
                return None

            # 임베딩 추출
            with torch.no_grad():
                embedding = EMB_MODEL(waveform_tensor)

            # numpy로 변환
            embedding_np = embedding.cpu().numpy().flatten()
            return embedding_np

        except Exception as e:
            logger.error("임베딩 추출 실패: %s\n%s", e, traceback.format_exc())
            return None

    def match_speaker(self, embedding: np.ndarray) -> str:
        """
        임베딩을 등록된 화자와 매칭.

        Args:
            embedding: query embedding vector

        Returns:
            화자 이름 or "Unknown_N"
        """
        if not self.enrolled_speakers:
            return f"Unknown_{self.unknown_counter}"

        # 모든 등록된 화자와 cosine similarity 계산
        best_match = None
        best_similarity = -1.0

        for name, enrolled_emb in self.enrolled_speakers.items():
            # cosine similarity: [-1, 1]
            similarity = cosine_similarity(
                embedding.reshape(1, -1),
                enrolled_emb.reshape(1, -1)
            )[0][0]

            if similarity > best_similarity:
                best_similarity = similarity
                best_match = name

        # 임계값 체크
        if best_similarity >= self.similarity_threshold:
            logger.debug("매칭: %s (similarity=%.3f)", best_match, best_similarity)
            return best_match
        else:
            # 미등록 화자
            unknown_id = f"Unknown_{self.unknown_counter}"
            self.unknown_counter += 1
            logger.info("미등록 화자 감지: %s (best_similarity=%.3f < %.3f)",
                       unknown_id, best_similarity, self.similarity_threshold)
            return unknown_id

    async def handle_enroll(self, websocket):
        """
        화자 등록 엔드포인트.

        프로토콜:
        1. Client → Server: {"type": "enroll", "name": "커찬"}
        2. Client → Server: [Binary PCM data, 10초]
        3. Server → Client: {"status": "success", "name": "커찬"} or {"status": "error", "message": "..."}
        """
        addr = websocket.remote_address
        logger.info("[ENROLL] 연결: %s", addr)

        try:
            # 1. 이름 수신
            name_msg = await websocket.recv()
            if isinstance(name_msg, bytes):
                await websocket.send(json.dumps({
                    "status": "error",
                    "message": "첫 메시지는 JSON이어야 합니다"
                }))
                return

            try:
                data = json.loads(name_msg)
                if data.get("type") != "enroll":
                    await websocket.send(json.dumps({
                        "status": "error",
                        "message": "type이 'enroll'이 아닙니다"
                    }))
                    return

                name = data.get("name", "").strip()
                if not name:
                    await websocket.send(json.dumps({
                        "status": "error",
                        "message": "이름이 비어있습니다"
                    }))
                    return

            except json.JSONDecodeError:
                await websocket.send(json.dumps({
                    "status": "error",
                    "message": "JSON 파싱 실패"
                }))
                return

            # 2. 오디오 수신 (최대 20초)
            logger.info("[ENROLL] '%s' 오디오 수신 중...", name)
            audio_chunks = []
            max_duration_sec = 20
            max_samples = SAMPLE_RATE * max_duration_sec

            try:
                async with asyncio.timeout(30):  # 30초 타임아웃
                    async for message in websocket:
                        if isinstance(message, bytes):
                            audio_chunks.append(message)

                            # 최대 길이 체크
                            total_bytes = sum(len(c) for c in audio_chunks)
                            if total_bytes >= max_samples * 2:  # int16 = 2 bytes
                                break
                        else:
                            # JSON 메시지 = 완료 신호
                            try:
                                msg = json.loads(message)
                                if msg.get("type") == "enroll_complete":
                                    break
                            except:
                                pass

            except asyncio.TimeoutError:
                logger.warning("[ENROLL] 타임아웃")

            # 3. 오디오 결합 및 임베딩 추출
            if not audio_chunks:
                await websocket.send(json.dumps({
                    "status": "error",
                    "message": "오디오 데이터가 없습니다"
                }))
                return

            audio_bytes = b''.join(audio_chunks)
            audio_int16 = np.frombuffer(audio_bytes, dtype=np.int16)
            audio_float32 = audio_int16.astype(np.float32) / 32768.0

            logger.info("[ENROLL] '%s': %.1f초 오디오 수신",
                       name, len(audio_float32) / SAMPLE_RATE)

            # 최소 길이 체크
            if len(audio_float32) < SAMPLE_RATE * 3:
                await websocket.send(json.dumps({
                    "status": "error",
                    "message": "오디오가 너무 짧습니다 (최소 3초)"
                }))
                return

            # 임베딩 추출
            embedding = self.compute_embedding(audio_float32)
            if embedding is None:
                await websocket.send(json.dumps({
                    "status": "error",
                    "message": "임베딩 추출 실패"
                }))
                return

            # 4. 등록 저장
            self.enrolled_speakers[name] = embedding
            logger.info("[ENROLL] '%s' 등록 완료 (총 %d명)",
                       name, len(self.enrolled_speakers))

            await websocket.send(json.dumps({
                "status": "success",
                "name": name,
                "embedding_shape": embedding.shape[0]
            }))

        except websockets.exceptions.ConnectionClosed:
            logger.info("[ENROLL] 연결 종료: %s", addr)
        except Exception as e:
            logger.error("[ENROLL] 에러: %s\n%s", e, traceback.format_exc())
            try:
                await websocket.send(json.dumps({
                    "status": "error",
                    "message": str(e)
                }))
            except:
                pass

    async def handle_stream(self, websocket):
        """
        실시간 화자 분리 + 보이스 프린트 매칭.

        프로토콜:
        1. Client → Server: [Binary PCM chunks]
        2. Server → Client: {"type": "BATCH_START"}
        3. Server → Client: {"speaker": "커찬", "start": 1.5, "end": 3.2}
        4. Server → Client: {"type": "BATCH_END"}
        """
        addr = websocket.remote_address
        logger.info("[STREAM] 연결: %s (등록된 화자: %d명)",
                   addr, len(self.enrolled_speakers))

        if PIPELINE is None or PIPELINE_CONFIG is None:
            logger.warning("[STREAM] 파이프라인 미로드, 더미 모드")
            async for _ in websocket:
                pass
            return

        # 세션마다 파이프라인 초기화
        PIPELINE.reset()
        self.unknown_counter = 0

        duration_samples = int(np.rint(PIPELINE_CONFIG.duration * SAMPLE_RATE))
        step_samples = int(np.rint(PIPELINE_CONFIG.step * SAMPLE_RATE))
        assembler = SlidingWindowAssembler(duration_samples, step_samples, SAMPLE_RATE)

        chunk_count = 0
        step_count = 0

        # 전체 오디오 저장 (임베딩 추출용)
        all_audio = []

        try:
            async for message in websocket:
                if not isinstance(message, bytes):
                    continue

                # int16 PCM → float32
                audio = np.frombuffer(message, dtype=np.int16).astype(np.float32) / 32768.0
                chunk_count += 1
                all_audio.append(audio)

                if chunk_count % 100 == 0:
                    logger.info("[STREAM] 오디오 수신: chunks=%d", chunk_count)

                # diart 처리
                window = assembler.add_audio(audio)
                if window is None:
                    continue

                step_count += 1

                try:
                    result = await asyncio.to_thread(self._process_step, window, all_audio)

                    if result is not None:
                        annotation, _ = result

                        await websocket.send(json.dumps({"type": "BATCH_START"}))
                        seg_count = 0

                        for turn, _, speaker in annotation.itertracks(yield_label=True):
                            # 보이스 프린트 매칭
                            matched_name = await self._match_segment(
                                all_audio, turn.start, turn.end
                            )

                            await websocket.send(json.dumps({
                                "speaker": matched_name,
                                "start": round(turn.start, 3),
                                "end": round(turn.end, 3),
                                "original_label": speaker  # 디버그용
                            }))
                            seg_count += 1

                        await websocket.send(json.dumps({"type": "BATCH_END"}))

                        if seg_count > 0 and step_count % 5 == 0:
                            logger.info("[STREAM] step %d: %d segments", step_count, seg_count)

                except Exception as e:
                    logger.error("[STREAM] step %d 처리 에러: %s\n%s",
                               step_count, e, traceback.format_exc())

        except websockets.exceptions.ConnectionClosed:
            logger.info("[STREAM] 연결 종료: %s", addr)
        except Exception as e:
            logger.error("[STREAM] 에러: %s\n%s", e, traceback.format_exc())

    def _process_step(self, window, all_audio):
        """diart 파이프라인 처리 (동기 함수)"""
        results = PIPELINE([window])
        if results and results[0] is not None:
            return results[0]
        return None

    async def _match_segment(self, all_audio_chunks, start_sec, end_sec):
        """
        세그먼트 시간 범위의 오디오에서 임베딩 추출 후 화자 매칭.
        """
        if not self.enrolled_speakers:
            return f"Speaker_{self.unknown_counter}"

        try:
            # 전체 오디오 결합
            full_audio = np.concatenate(all_audio_chunks)

            # 시간 범위로 슬라이싱
            start_sample = int(start_sec * SAMPLE_RATE)
            end_sample = int(end_sec * SAMPLE_RATE)
            segment_audio = full_audio[start_sample:end_sample]

            # 너무 짧으면 매칭 스킵
            if len(segment_audio) < SAMPLE_RATE * 1:  # 최소 1초
                return f"Unknown_{self.unknown_counter}"

            # 임베딩 추출
            embedding = await asyncio.to_thread(self.compute_embedding, segment_audio)
            if embedding is None:
                return f"Unknown_{self.unknown_counter}"

            # 화자 매칭
            return self.match_speaker(embedding)

        except Exception as e:
            logger.error("세그먼트 매칭 실패: %s", e)
            return f"Unknown_{self.unknown_counter}"

    async def handle_client(self, websocket):
        """
        WebSocket 요청 라우팅.

        Path:
        - /enroll: 화자 등록
        - /stream (또는 /): 실시간 스트리밍
        """
        path = websocket.request.path if hasattr(websocket, 'request') else "/"
        if path == "/enroll":
            await self.handle_enroll(websocket)
        else:
            await self.handle_stream(websocket)

    async def run(self):
        """서버 시작"""
        mode = "voice-print" if PIPELINE is not None else "더미(PIPELINE 미로드)"
        logger.info("보이스 프린트 서버 시작: port=%d, scenario=%s, mode=%s",
                   self.port, self.scenario, mode)

        async with websockets.serve(self.handle_client, "0.0.0.0", self.port):
            await asyncio.Future()


async def main(port, scenario):
    server = VoicePrintServer(port, scenario)
    await server.run()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(
        description="보이스 프린트 기반 화자 식별 서버"
    )
    parser.add_argument("--port", type=int, default=7007,
                       help="WebSocket 포트 (기본: 7007)")
    parser.add_argument("--scenario", type=str, default="default",
                       help="시나리오 이름 (로깅용)")
    args = parser.parse_args()

    asyncio.run(main(args.port, args.scenario))
