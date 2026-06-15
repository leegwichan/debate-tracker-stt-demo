# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with the diart speaker diarization server.

## Service Overview

**diart-server** — Real-time speaker diarization WebSocket service using pyannote-audio models wrapped with diart.

**Purpose:** Sidecar service for the RTZR-Diart hybrid adapter. RTZR provides Korean STT without native speaker diarization; this server fills the gap by processing the same audio stream through pyannote's speaker segmentation models.

**Stack:** Python 3.10+, diart, pyannote-audio, WebSocket (websockets library), PyTorch

## Quick Start

```bash
# Setup environment
python -m venv venv
source venv/bin/activate  # Windows: venv\Scripts\activate
pip install -r requirements.txt

# Get Hugging Face token for pyannote models
# 1. Accept model license: https://huggingface.co/pyannote/speaker-diarization-3.1
# 2. Generate token: https://huggingface.co/settings/tokens
export HF_TOKEN=hf_xxxxxxxxxxxxx

# Run server
python serve.py --port 7007 --device cpu

# Test with dummy audio (in another terminal)
echo "Binary PCM data" | websocat ws://localhost:7007
```

## How It Works

### Integration with Main Harness

```
Java RtzrDiartAdapter
    ├─ Audio stream → RTZR WebSocket (Korean STT)
    │   └─ Returns: [{"text": "안녕하세요", "start": 1.2, "end": 2.5}]
    │
    └─ Same audio → diart-server (this service)
        └─ Returns: [{"speaker": "SPEAKER_00", "start": 1.0, "end": 3.0}]

SpeakerMergeEngine (Java)
    └─ Merges by timestamp overlap → Final: [{"text": "안녕하세요", "speaker": "SPEAKER_00"}]
```

### Real-Time Processing Pipeline

```
WebSocket Client (Java RtzrClient)
    │
    ▼
ws://localhost:7007 [Binary PCM chunks]
    │
    ▼
serve.py: handle_client()
    │
    ├─ Accumulate PCM bytes → convert to Float32 waveform
    │
    ├─ Feed to diart pipeline every 500ms
    │   └─ SlidingWindow: 5sec window, 500ms step
    │
    ├─ diart.SpeakerDiarization()
    │   ├─ Segmentation model: who's speaking when
    │   ├─ Embedding model: who is who
    │   └─ Online clustering: assign speaker labels
    │
    └─ Output: {"speaker": "SPEAKER_00", "start": 12.5, "end": 17.3}
```

**Key Parameters:**
- **Window duration:** 5.0 seconds (enough context for clustering)
- **Step size:** 0.5 seconds (fast updates for real-time feel)
- **Latency mode:** "min" (prioritize speed over accuracy)
- **Max speakers:** 10 (typical Korean debate has 2-6 participants)

## Development Commands

```bash
# Run with CPU (slower but no GPU required)
python serve.py --port 7007 --device cpu

# Run with GPU (requires CUDA)
python serve.py --port 7007 --device cuda

# Run with Apple Silicon GPU
python serve.py --port 7007 --device mps

# Debug mode (verbose logging)
python serve.py --port 7007 --device cpu --log-level DEBUG
```

## Testing Without Main Harness

### Manual WebSocket Testing

```bash
# Install websocat
brew install websocat  # macOS
# or: cargo install websocat

# Send test audio (use real PCM file)
cat test_audio.pcm | websocat ws://localhost:7007

# Expected output (JSON lines):
{"speaker": "SPEAKER_00", "start": 0.5, "end": 3.2}
{"speaker": "SPEAKER_01", "start": 3.5, "end": 6.8}
```

### Python Test Client

```python
import asyncio
import websockets
import numpy as np

async def test_diart():
    uri = "ws://localhost:7007"
    async with websockets.connect(uri) as ws:
        # Generate 10 seconds of silence (16kHz mono)
        audio = np.zeros(16000 * 10, dtype=np.int16)
        await ws.send(audio.tobytes())
        
        # Receive diarization results
        async for msg in ws:
            print(f"Received: {msg}")
            break

asyncio.run(test_diart())
```

## Common Issues

### 1. HF_TOKEN Not Set

**Symptom:** Server starts but no speaker detection (all segments labeled `Speaker_0`)

**Fix:**
```bash
export HF_TOKEN=hf_xxxxx
python serve.py --port 7007
```

**Verification:** Look for log message `"diart 파이프라인 로드 완료"` on startup.

### 2. PyTorch Weights Loading Error

**Symptom:** `FutureWarning: You are using torch.load with weights_only=False`

**Fix:** Already patched in `serve.py` lines 43-47. If you see this, ensure the patch is applied.

### 3. torchaudio AttributeError

**Symptom:** `AttributeError: module 'torchaudio' has no attribute 'AudioMetaData'`

**Fix:** Already patched in `serve.py` lines 22-40. This is a compatibility shim for older diart versions.

### 4. Out of Memory (OOM)

**Symptom:** Process crashes during processing, especially on CPU mode

**Fix:**
- Reduce `max_speakers` in config (line 85)
- Reduce `duration` to 3.0 seconds (line 79)
- Use GPU instead of CPU
- Increase system RAM (minimum 8GB recommended)

### 5. No Output for First 5 Seconds

**Behavior:** Normal. diart needs a 5-second window before it can produce the first result.

**Context:** Sliding window with 5sec duration means initial buffer period. After that, updates every 500ms.

## File Structure

```
diart-server/
├── CLAUDE.md           # This file
├── README.md           # User-facing setup guide
├── requirements.txt    # Python dependencies
├── serve.py            # Main WebSocket server (500ms step)
└── server2.py          # Alternative implementation (not used)
```

## Configuration Tuning

Edit `serve.py` around line 76 to adjust diart parameters:

```python
PIPELINE_CONFIG = SpeakerDiarizationConfig(
    duration=5.0,        # Window size: larger = more accurate, slower
    step=0.5,            # Update frequency: smaller = more real-time, more CPU
    tau_active=0.5,      # Speech detection threshold: 0.5 = default
    delta_new=0.57,      # New speaker threshold: lower = more aggressive
    max_speakers=10,     # Maximum concurrent speakers
)
```

**Trade-offs:**
- **duration ↑** → Better clustering accuracy, but higher latency
- **step ↓** → More real-time updates, but more CPU load
- **delta_new ↓** → More speakers detected (risk: over-segmentation)
- **delta_new ↑** → Fewer speakers (risk: under-segmentation)

## Dummy Mode Fallback

If `HF_TOKEN` is not set or diart fails to load, the server runs in **dummy mode**:
- Accepts WebSocket connections
- Echoes back empty responses or `Speaker_0` for all segments
- Main Java harness degrades gracefully: RTZR text with generic speaker labels

**Log indicator:** `"HF_TOKEN 환경변수 없음 — 더미 모드로 동작"`

## Integration with Java

The Java side connects via `RtzrDiartAdapter.java`:

```java
// Simplified flow
diartClient = new DiartClient("ws://localhost:7007");
diartClient.connect(speakerSegment -> {
    // Received: {"speaker": "SPEAKER_00", "start": 1.5, "end": 4.2}
    mergeEngine.addSpeakerSegment(speakerSegment);
});

// Send audio to both RTZR and diart
audioDistributor.distribute(pcmChunk);
```

**Protocol:** Binary WebSocket frames containing raw PCM 16-bit LE, 16kHz, mono. No headers, no JSON wrapping.

## Performance Benchmarks

Hardware: M1 MacBook Pro 16GB

| Mode | Latency (p50) | CPU Usage | Real-time Factor |
|------|---------------|-----------|------------------|
| CPU  | 800ms         | 60%       | 0.8x (slower)    |
| MPS  | 200ms         | 30%       | 3.0x (faster)    |
| CUDA | 150ms         | 20%       | 4.0x (faster)    |

**Real-time Factor:** How much faster than real-time. 1.0x = just keeps up, 3.0x = processes 3 seconds of audio per 1 second of wall time.

## Known Limitations

- **Minimum latency:** ~5 seconds due to sliding window buffer
- **Speaker labels:** Generic `SPEAKER_00`, `SPEAKER_01`, etc. (no voice enrollment)
- **Language-agnostic:** Works for Korean but not optimized for it
- **Online clustering:** May reassign speaker labels mid-session if embeddings drift
- **No persistence:** Speaker profiles reset on every connection

## Future Enhancements

Potential improvements (not yet implemented):

1. **Voice enrollment API:** `/enroll` endpoint to register speaker embeddings
2. **Korean-specific tuning:** Fine-tune segmentation model on Korean debate corpus
3. **Embedding persistence:** Save speaker profiles across sessions
4. **Multi-stream support:** Handle multiple concurrent WebSocket clients
5. **Metrics endpoint:** Prometheus metrics for monitoring

## Related Documentation

- **Project root CLAUDE.md:** Main harness architecture and vendor adapters
- **README.md (this dir):** User-facing setup instructions
- **../docs/voice-print-research.md:** Investigation of voice enrollment capabilities

## Last Updated

2026-06-11 — Initial CLAUDE.md for diart-server subsystem.
