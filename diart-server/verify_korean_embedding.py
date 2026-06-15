#!/usr/bin/env python3
"""
한국어 화자 임베딩 검증 PoC.

pyannote embedding 모델이 5-10초 한국어 샘플로 화자를 구별할 수 있는지 검증한다.

목표:
- Intra-speaker similarity (동일 화자) > 0.85
- Inter-speaker similarity (다른 화자) < 0.6
"""

import argparse
import os
import sys
from pathlib import Path
from typing import Dict, List, Tuple

import numpy as np
import torch
from sklearn.metrics.pairwise import cosine_similarity

# torchaudio 호환 패치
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

torch.load = lambda *a, **k: torch.load(*a, **{**k, "weights_only": False})

SAMPLE_RATE = 16000


def load_embedding_model():
    """pyannote embedding 모델 로드"""
    from huggingface_hub import login as hf_login
    from diart.models import EmbeddingModel

    hf_token = os.environ.get("HF_TOKEN", "")
    if not hf_token:
        print("❌ 오류: HF_TOKEN 환경변수가 설정되지 않았습니다.")
        print("   https://huggingface.co/settings/tokens 에서 토큰 생성 후:")
        print("   export HF_TOKEN=hf_xxxxxxxxxxxxx")
        sys.exit(1)

    hf_login(token=hf_token)

    device = torch.device(
        "mps" if torch.backends.mps.is_available()
        else "cuda" if torch.cuda.is_available()
        else "cpu"
    )

    print(f"🔧 pyannote embedding 모델 로딩 중 (device={device})...")
    emb_model = EmbeddingModel.from_pyannote("pyannote/embedding")
    print("✅ 모델 로드 완료")

    return emb_model, device


def compute_embedding(emb_model, device, audio_waveform: np.ndarray) -> np.ndarray:
    """
    오디오 waveform에서 임베딩 추출.

    Args:
        emb_model: pyannote embedding 모델
        device: torch device
        audio_waveform: float32 1D array, 16kHz

    Returns:
        embedding vector (numpy array)
    """
    # (1, samples) tensor로 변환
    waveform_tensor = torch.from_numpy(audio_waveform).unsqueeze(0).to(device)

    with torch.no_grad():
        embedding = emb_model(waveform_tensor)

    return embedding.cpu().numpy().flatten()


def generate_synthetic_samples(num_speakers: int, samples_per_speaker: int,
                               duration_sec: int = 10) -> Dict[str, List[np.ndarray]]:
    """
    합성 오디오 샘플 생성 (테스트용).

    각 화자마다 고유한 주파수로 사인파 생성.
    실제 음성이 아니므로 임베딩 검증에는 한계가 있지만,
    모델 동작 확인 및 파이프라인 테스트에는 유용하다.

    Args:
        num_speakers: 화자 수
        samples_per_speaker: 각 화자당 샘플 수
        duration_sec: 각 샘플 길이 (초)

    Returns:
        {speaker_name: [sample1, sample2, ...]}
    """
    print(f"🔊 합성 오디오 생성 중 ({num_speakers}명, 각 {samples_per_speaker}개 샘플)...")

    samples = {}
    base_freq = 200  # Hz

    for i in range(num_speakers):
        speaker_name = f"Speaker_{i}"
        speaker_samples = []

        # 각 화자마다 고유 주파수
        freq = base_freq + i * 50

        for j in range(samples_per_speaker):
            # 약간의 변동 추가 (같은 화자의 다른 샘플)
            freq_variation = freq + (j * 10)

            # 사인파 생성
            t = np.linspace(0, duration_sec, SAMPLE_RATE * duration_sec, dtype=np.float32)
            waveform = np.sin(2 * np.pi * freq_variation * t).astype(np.float32)

            # 약간의 노이즈 추가
            noise = np.random.normal(0, 0.05, waveform.shape).astype(np.float32)
            waveform = waveform + noise

            # 정규화
            waveform = waveform / np.max(np.abs(waveform))

            speaker_samples.append(waveform)

        samples[speaker_name] = speaker_samples
        print(f"   ✅ {speaker_name}: {len(speaker_samples)}개 샘플 ({duration_sec}초 각)")

    return samples


def load_real_samples(sample_dir: Path) -> Dict[str, List[np.ndarray]]:
    """
    실제 오디오 샘플 로드 (PCM 16kHz 16bit mono).

    디렉토리 구조:
    sample_dir/
        speaker1/
            sample1.pcm
            sample2.pcm
        speaker2/
            sample1.pcm
            sample2.pcm

    Returns:
        {speaker_name: [sample1, sample2, ...]}
    """
    print(f"📂 실제 오디오 샘플 로드 중: {sample_dir}")

    if not sample_dir.exists():
        print(f"❌ 오류: 디렉토리가 없습니다: {sample_dir}")
        sys.exit(1)

    samples = {}

    for speaker_dir in sample_dir.iterdir():
        if not speaker_dir.is_dir():
            continue

        speaker_name = speaker_dir.name
        speaker_samples = []

        for pcm_file in speaker_dir.glob("*.pcm"):
            # PCM 16bit LE 읽기
            audio_int16 = np.fromfile(pcm_file, dtype=np.int16)
            audio_float32 = audio_int16.astype(np.float32) / 32768.0

            # 최소 3초 체크
            if len(audio_float32) < SAMPLE_RATE * 3:
                print(f"   ⚠️  스킵: {pcm_file.name} (너무 짧음: {len(audio_float32) / SAMPLE_RATE:.1f}초)")
                continue

            speaker_samples.append(audio_float32)

        if speaker_samples:
            samples[speaker_name] = speaker_samples
            print(f"   ✅ {speaker_name}: {len(speaker_samples)}개 샘플")

    if not samples:
        print("❌ 오류: 샘플을 찾을 수 없습니다.")
        sys.exit(1)

    return samples


def compute_all_embeddings(emb_model, device,
                           samples: Dict[str, List[np.ndarray]]) -> Dict[str, List[np.ndarray]]:
    """
    모든 샘플의 임베딩 계산.

    Returns:
        {speaker_name: [embedding1, embedding2, ...]}
    """
    print("🧮 임베딩 추출 중...")

    embeddings = {}

    for speaker_name, speaker_samples in samples.items():
        speaker_embeddings = []

        for i, waveform in enumerate(speaker_samples):
            print(f"   처리 중: {speaker_name} 샘플 {i+1}/{len(speaker_samples)}")
            emb = compute_embedding(emb_model, device, waveform)
            speaker_embeddings.append(emb)

        embeddings[speaker_name] = speaker_embeddings

    print("✅ 임베딩 추출 완료")
    return embeddings


def analyze_embeddings(embeddings: Dict[str, List[np.ndarray]]) -> Tuple[float, float]:
    """
    임베딩 분석: intra-speaker vs inter-speaker similarity.

    Returns:
        (intra_speaker_avg, inter_speaker_avg)
    """
    print("\n📊 임베딩 분석 중...")

    # Intra-speaker similarity (동일 화자 내)
    intra_similarities = []

    for speaker_name, speaker_embs in embeddings.items():
        if len(speaker_embs) < 2:
            continue

        # 모든 조합의 similarity 계산
        for i in range(len(speaker_embs)):
            for j in range(i + 1, len(speaker_embs)):
                sim = cosine_similarity(
                    speaker_embs[i].reshape(1, -1),
                    speaker_embs[j].reshape(1, -1)
                )[0][0]
                intra_similarities.append(sim)

    # Inter-speaker similarity (다른 화자 간)
    inter_similarities = []
    speaker_names = list(embeddings.keys())

    for i in range(len(speaker_names)):
        for j in range(i + 1, len(speaker_names)):
            speaker1_embs = embeddings[speaker_names[i]]
            speaker2_embs = embeddings[speaker_names[j]]

            # 각 화자의 첫 번째 샘플로 비교
            sim = cosine_similarity(
                speaker1_embs[0].reshape(1, -1),
                speaker2_embs[0].reshape(1, -1)
            )[0][0]
            inter_similarities.append(sim)

    # 통계 계산
    intra_avg = np.mean(intra_similarities) if intra_similarities else 0.0
    intra_min = np.min(intra_similarities) if intra_similarities else 0.0
    intra_max = np.max(intra_similarities) if intra_similarities else 0.0

    inter_avg = np.mean(inter_similarities) if inter_similarities else 0.0
    inter_min = np.min(inter_similarities) if inter_similarities else 0.0
    inter_max = np.max(inter_similarities) if inter_similarities else 0.0

    print("\n" + "="*60)
    print("📈 결과:")
    print("="*60)
    print(f"\n✅ Intra-speaker Similarity (동일 화자 내):")
    print(f"   평균: {intra_avg:.4f}")
    print(f"   범위: [{intra_min:.4f}, {intra_max:.4f}]")
    print(f"   샘플 수: {len(intra_similarities)}")

    print(f"\n✅ Inter-speaker Similarity (다른 화자 간):")
    print(f"   평균: {inter_avg:.4f}")
    print(f"   범위: [{inter_min:.4f}, {inter_max:.4f}]")
    print(f"   샘플 수: {len(inter_similarities)}")

    print("\n" + "="*60)
    print("🎯 검증 기준:")
    print("="*60)

    # 목표 달성 여부
    intra_pass = intra_avg > 0.85
    inter_pass = inter_avg < 0.6
    gap_pass = (intra_avg - inter_avg) > 0.25

    print(f"   Intra-speaker > 0.85: {'✅ PASS' if intra_pass else '❌ FAIL'} ({intra_avg:.4f})")
    print(f"   Inter-speaker < 0.6:  {'✅ PASS' if inter_pass else '❌ FAIL'} ({inter_avg:.4f})")
    print(f"   Gap > 0.25:           {'✅ PASS' if gap_pass else '❌ FAIL'} ({intra_avg - inter_avg:.4f})")

    if intra_pass and inter_pass and gap_pass:
        print("\n🎉 결과: 화자 구별 가능! (보이스 프린트 사용 권장)")
    else:
        print("\n⚠️  결과: 화자 구별 어려움 (실제 한국어 음성으로 재검증 필요)")

    print("\n💡 권장 임계값:")
    if intra_avg > 0.85 and inter_avg < 0.6:
        recommended_threshold = (intra_avg + inter_avg) / 2
        print(f"   Cosine similarity threshold: {recommended_threshold:.2f}")
    else:
        print("   실제 한국어 음성 데이터로 검증 후 설정 권장")

    print("="*60 + "\n")

    return intra_avg, inter_avg


def main():
    parser = argparse.ArgumentParser(
        description="한국어 화자 임베딩 검증 PoC"
    )
    parser.add_argument("--sample-dir", type=str,
                       help="실제 오디오 샘플 디렉토리 (지정 시 실제 샘플 사용)")
    parser.add_argument("--num-speakers", type=int, default=3,
                       help="합성 오디오 화자 수 (기본: 3)")
    parser.add_argument("--samples-per-speaker", type=int, default=3,
                       help="각 화자당 샘플 수 (기본: 3)")
    parser.add_argument("--duration", type=int, default=10,
                       help="각 샘플 길이 초 (기본: 10)")

    args = parser.parse_args()

    # 모델 로드
    emb_model, device = load_embedding_model()

    # 샘플 로드
    if args.sample_dir:
        samples = load_real_samples(Path(args.sample_dir))
    else:
        print("\n⚠️  실제 오디오 샘플이 지정되지 않아 합성 오디오를 사용합니다.")
        print("   실제 한국어 음성으로 검증하려면:")
        print("   python verify_korean_embedding.py --sample-dir /path/to/samples")
        print("")
        samples = generate_synthetic_samples(
            args.num_speakers,
            args.samples_per_speaker,
            args.duration
        )

    # 임베딩 추출
    embeddings = compute_all_embeddings(emb_model, device, samples)

    # 분석
    analyze_embeddings(embeddings)


if __name__ == "__main__":
    main()
