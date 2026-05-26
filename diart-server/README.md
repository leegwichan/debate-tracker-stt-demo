# diart 실시간 화자분리 서버

RTZR + diart 어댑터의 화자분리 사이드카 서버.
pyannote.audio 모델을 diart로 래핑하여 실시간 화자분리를 수행한다.

## 설치

```bash
cd diart-server

# 가상환경 생성 (권장)
python -m venv venv
source venv/bin/activate  # Windows: venv\Scripts\activate

# 의존성 설치
pip install -r requirements.txt
```

### Hugging Face 토큰 설정

pyannote 모델은 gated model이므로 Hugging Face 토큰이 필요하다:

1. https://huggingface.co/pyannote/speaker-diarization-3.1 에서 모델 사용 동의
2. https://huggingface.co/settings/tokens 에서 토큰 발급
3. 환경변수 설정:
   ```bash
   export HF_TOKEN=hf_xxxxx
   ```

## 실행

```bash
# CPU 모드 (기본)
python serve.py --port 7007 --device cpu

# GPU 모드 (CUDA 필요)
python serve.py --port 7007 --device cuda
```

서버가 `ws://localhost:7007`에서 시작된다.

## 프로토콜

- **입력**: PCM 16-bit LE, 16kHz, mono (binary WebSocket 프레임)
- **출력**: JSON 화자 세그먼트
  ```json
  {"speaker": "SPEAKER_00", "start": 12.5, "end": 17.3}
  ```

## diart 없이 실행

diart/pyannote가 설치되지 않아도 서버는 시작된다 (더미 모드).
이 경우 Java 어댑터는 RTZR STT만으로 동작하며 모든 세그먼트에 `Speaker_0`이 할당된다.

## 참고

- GPU가 없으면 CPU 모드로도 동작하지만 처리 속도가 느릴 수 있다
- 최소 8GB RAM 권장
- diart는 5초 윈도우 + 500ms 스텝으로 처리하므로 초기 5초간 결과가 없을 수 있다
