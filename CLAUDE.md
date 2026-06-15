# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

**STT Vendor Comparison Harness with Voice Print Enrollment** — Real-time Korean debate transcription testing platform with pre-enrolled speaker identification.

**Stack:** Java 21, Spring Boot 3.3.5, WebSocket, Virtual Threads, Python pyannote-audio, gRPC  
**Current Vendors:** Azure, Deepgram, Soniox, RTZR-Diart, Clova (gRPC)  
**Core Feature:** Pre-debate voice enrollment → Real-time transcription with accurate speaker names  
**Target Use Case:** Korean debate tournaments where participant identities must be tracked accurately

## Build & Run Commands

```bash
# Build the project
./gradlew build

# Start voice print server (required for enrollment features)
cd diart-server
./start_all.sh  # Starts voice_print_server.py on port 7007

# Run the Spring Boot application (requires API keys)
./run.sh        # Checks Azure key and starts on port 8080

# Access enrollment page (pre-debate speaker registration)
open http://localhost:8080/enrollment.html

# Access 5-panel dashboard (real-time transcription comparison)
open http://localhost:8080/dashboard.html

# Stop voice print server
cd diart-server
./stop_all.sh
```

## Development Environment Setup

### Required Environment Variables

Copy `.env.example` to `.env` and set your API keys:

```bash
# STT Vendor API Keys
DEEPGRAM_API_KEY=your_deepgram_api_key
SONIOX_API_KEY=your_soniox_api_key
AZURE_SUBSCRIPTION_KEY=your_azure_key
ASSEMBLYAI_API_KEY=your_assemblyai_api_key
RTZR_CLIENT_ID=your_rtzr_client_id
RTZR_CLIENT_SECRET=your_rtzr_client_secret
RTZR_DEEPGRAM_API_KEY=your_rtzr_deepgram_api_key
CLOVA_SECRET_KEY=your_clova_secret_key  # Naver Cloud Platform API Gateway secret

# Voice Print Server (pyannote models)
HF_TOKEN=hf_xxxxxxxxxxxx  # Required for speaker enrollment
```

**Note:** Vendors can be individually enabled/disabled in `application.yml` under `stt.vendors.<vendor>.enabled`.

**Hugging Face Token Setup:**
1. Create account at https://huggingface.co
2. Accept model licenses:
   - https://huggingface.co/pyannote/segmentation
   - https://huggingface.co/pyannote/embedding
3. Generate token at https://huggingface.co/settings/tokens
4. Set `HF_TOKEN` in `diart-server/.env`

### Voice Print Server Setup

**Required** for speaker enrollment and voice-print-enabled adapters:

```bash
cd diart-server
python -m venv venv
source venv/bin/activate
pip install -r requirements.txt

# Copy .env.example and set HF_TOKEN
cp .env.example .env
# Edit .env and set HF_TOKEN=hf_xxxxx

# Start server (listens on port 7007)
./start_all.sh

# Server endpoints:
# - ws://localhost:7007/enroll - Speaker enrollment
# - ws://localhost:7007/stream - Real-time identification
```

**What it does:**
- **Enrollment**: Accepts 5-10 second audio samples, extracts pyannote embeddings, stores speaker profiles
- **Streaming**: Performs diart speaker diarization + embedding matching → returns segments with real names ("커찬", "홍길동") instead of generic labels ("Speaker_0")

## Architecture Highlights

### Audio Flow

**Enrollment Phase** (Pre-Debate):
```
Browser (/enrollment.html)
  → Record 5-10 sec per participant
  → /ws/audio [Binary PCM + ENROLL control message]
  → AudioWebSocketHandler.handleEnrollMessage()
  → AudioStreamDistributor.enrollSpeaker()
  ├─ CircularAudioBuffer.getRecent(10 seconds)
  └─ VoicePrintAdapterBase.enrollSpeaker()
      → VoicePrintDiartClient → ws://localhost:7007/enroll
      → voice_print_server.py extracts embedding, stores {name: vector}
  → Response: ENROLL_SUCCESS or ENROLL_FAILURE
```

**Transcription Phase** (During Debate):
```
Browser (/dashboard.html)
  → getUserMedia() → AudioContext → downsample to 16kHz PCM
  → /ws/audio [Binary WebSocket]
  → AudioWebSocketHandler → AudioStreamDistributor (Virtual Threads)
  
  ├─ Azure Baseline (자체 화자분리)
  │   └─ ConversationTranscriber → generic "Guest_1", "Guest_2"
  │
  ├─ Azure + VoicePrint
  │   ├─ Azure STT → text + timestamps
  │   └─ voice_print_server → real names ("커찬", "홍길동")
  │       → Merge by timestamp
  │
  ├─ Deepgram + VoicePrint (동일 패턴)
  ├─ Soniox + VoicePrint (동일 패턴)
  └─ Clova + VoicePrint (planned)
  
  → SessionManager.addSegment()
  → /ws/dashboard [JSON WebSocket]
  → Browser Dashboard (5-panel live transcription)
```

**Key Design Decision:** Client-side audio preprocessing (48kHz → 16kHz downsampling) minimizes network bandwidth (1/6 reduction) and server CPU load. All vendors accept LINEAR16 PCM 16kHz mono.

### Concurrency Model

- **Java 21 Virtual Threads** for non-blocking audio distribution to vendors
- **ConcurrentHashMap** for session state management
- **Synchronized WebSocket broadcast** for dashboard updates
- Each vendor adapter runs in its own virtual thread to prevent blocking

### WebSocket Channels

1. **`/ws/audio`** (Client → Server)
   - Binary: PCM audio chunks (~200ms, 6400 bytes at 16kHz)
   - Text: Control messages in JSON format:
     - `START`: Begin transcription session (`{type: "START", session_id: "debate_001"}`)
     - `STOP`: End transcription session (`{type: "STOP", session_id: "debate_001"}`)
     - `ENROLL`: Register speaker voice (`{type: "ENROLL", session_id: "enroll_001", name: "커찬", duration_sec: 10}`)

2. **`/ws/audio`** (Server → Client, Enrollment Responses)
   - `ENROLL_SUCCESS`: `{type: "ENROLL_SUCCESS", name: "커찬"}`
   - `ENROLL_FAILURE`: `{type: "ENROLL_FAILURE", name: "커찬", reason: "오디오가 너무 짧습니다"}`
   - `ENROLL_MULTI_SPEAKER`: `{type: "ENROLL_MULTI_SPEAKER", name: "커찬", speakerCount: 2}` (warning)

3. **`/ws/dashboard`** (Server → Client)
   - JSON messages: `SESSION_START`, `FINAL`, `VENDOR_STATUS`, `SESSION_END`
   - Real-time transcription segments with timestamps and speaker labels (real names if enrolled)

### Vendor Adapter Architecture

**Base Interface** (`VendorAdapter`):
```java
String getVendorName();
void startStreaming(String sessionId, Consumer<TranscriptionSegment> onSegment);
void sendAudioChunk(byte[] pcmData);
void stopStreaming();
boolean isConnected();
```

**Voice Print Extension** (`VoicePrintAdapterBase`):
```java
boolean enrollSpeaker(String name, byte[] audioSample);  // Pre-debate enrollment
```

**Adapter Types:**

1. **Baseline Adapters** (vendor's built-in diarization)
   - `AzureAdapter`: ConversationTranscriber with built-in speaker separation
   - `ClovaAdapter`: Naver Clova Speech gRPC streaming (NEST protocol)
   - Returns generic labels: "Guest_1", "Guest_2", "Speaker_0"

2. **Voice Print Adapters** (custom speaker identification)
   - `AzureVoicePrintAdapter`: Azure STT + voice_print_server speaker matching
   - `DeepgramVoicePrintAdapter`: Deepgram STT + voice_print_server
   - `SonioxVoicePrintAdapter`: Soniox STT + voice_print_server
   - `ClovaVoicePrintAdapter`: Clova gRPC STT + voice_print_server (NEST protocol)
   - Returns enrolled names: "커찬", "홍길동", or "Unknown_0" if not enrolled

3. **Hybrid Adapter**
   - `RtzrDiartAdapter`: RTZR STT + Deepgram diarization (timestamp merge)

**Implementation Pattern (Voice Print Adapters):**
```java
class XyzVoicePrintAdapter extends VoicePrintAdapterBase {
    // 1. Vendor-specific STT streaming (WebSocket/SDK)
    // 2. onSttResult(text, start, end) → buffer
    // 3. VoicePrintDiartClient → voice_print_server → speaker segments
    // 4. Merge by timestamp → emit(text, speaker_name, timestamps)
}
```

## Project Structure

```
src/main/java/com/stt/harness/
├── StreamingHarnessApplication.java   # Spring Boot entry
├── config/
│   ├── AudioProperties.java           # 16kHz mono LINEAR16
│   ├── VendorProperties.java          # API keys & vendor settings
│   └── WebSocketConfig.java           # /ws/audio, /ws/dashboard
├── model/
│   ├── TranscriptionSegment.java      # record(start, end, speaker, text)
│   ├── ControlMessage.java            # START/STOP/ENROLL messages
│   └── WebSocketMessage.java          # Dashboard broadcast payload
├── vendor/
│   ├── VendorAdapter.java             # Common interface
│   ├── voiceprint/
│   │   ├── VoicePrintAdapterBase.java         # Base class for VP adapters
│   │   ├── VoicePrintDiartClient.java         # voice_print_server client
│   │   ├── AzureVoicePrintAdapter.java        # Azure + VP
│   │   ├── DeepgramVoicePrintAdapter.java     # Deepgram + VP
│   │   ├── SonioxVoicePrintAdapter.java       # Soniox + VP
│   │   └── ClovaVoicePrintAdapter.java        # Clova gRPC + VP
│   ├── azure/AzureAdapter.java               # Azure baseline
│   ├── deepgram/DeepgramAdapter.java         # Deepgram baseline
│   ├── soniox/SonioxAdapter.java             # Soniox baseline
│   ├── clova/ClovaAdapter.java               # Clova gRPC (NEST protocol)
│   └── rtzr/RtzrDiartAdapter.java            # RTZR + Deepgram hybrid
├── audio/
│   ├── AudioStreamDistributor.java    # Virtual Thread fanout + enrollment
│   └── CircularAudioBuffer.java       # Recent N-second audio buffer
├── session/
│   └── SessionManager.java            # Session lifecycle & JSON output
└── websocket/
    ├── AudioWebSocketHandler.java     # Audio + ENROLL control messages
    └── DashboardWebSocketHandler.java # Transcription broadcast

src/main/proto/
└── nest.proto                         # Naver Clova NEST gRPC protocol definition

src/main/resources/
├── application.yml                    # Vendor config & feature flags
└── static/                            # UI pages
    ├── enrollment.html                # Speaker enrollment page
    ├── dashboard.html                 # 5-panel transcription dashboard
    ├── css/style.css
    └── js/
        ├── enrollment.js              # Enrollment UI logic
        ├── dashboard.js               # Dashboard UI logic
        └── audio-processor.js         # AudioWorklet (48kHz → 16kHz)

output/                                # Generated JSON per session/vendor
diart-server/                          # Python voice print & diarization server
├── voice_print_server.py              # Main enrollment + identification server
├── serve.py                           # Standalone diart (legacy)
├── start_all.sh                       # Start voice_print_server
├── stop_all.sh                        # Stop voice_print_server
└── CLAUDE.md                          # Server-specific docs
asr-eval/                              # Transcription evaluation scripts (WER/DER)
└── CLAUDE.md                          # Evaluation pipeline docs
docs/                                  # Research notes
└── voice-print-research.md            # Vendor voice enrollment investigation
```

## Common Development Tasks

### Adding a New STT Vendor

**Option A: Baseline Adapter (vendor's built-in diarization)**

1. Create `src/main/java/com/stt/harness/vendor/{vendor}/{Vendor}Adapter.java`
2. Implement `VendorAdapter` interface
3. Add config to `VendorProperties.java`:
   ```java
   public record VendorConfig(String apiKey, String endpoint, boolean enabled) {}
   ```
4. Add to `application.yml`:
   ```yaml
   stt.vendors.{vendor}:
     enabled: true
     api-key: ${VENDOR_API_KEY}
     endpoint: wss://api.vendor.com/stream
   ```
5. Handle vendor WebSocket/SDK protocol in adapter
6. Convert responses to `TranscriptionSegment(start, end, speaker, text)`
7. Test: `curl -X POST http://localhost:8080/api/test/{vendor}`

**Option B: Voice Print Adapter (custom speaker identification)**

1. Extend `VoicePrintAdapterBase` instead of implementing `VendorAdapter`
2. Implement vendor STT streaming in subclass
3. Call `onSttResult(text, startTime, endTime)` when vendor returns final text
4. Base class handles voice_print_server communication and timestamp merging
5. Example: see `DeepgramVoicePrintAdapter.java`

**Comparison:**
- **Baseline**: Faster to implement, uses vendor's labels ("Speaker_0")
- **Voice Print**: Requires enrollment step, returns real names ("커찬")

### Debugging Audio Issues

- **No audio received:** Check browser microphone permissions and `getUserMedia()` constraints
- **Garbled transcription:** Verify 16kHz sample rate in browser downsampling logic (`app.js`)
- **Vendor connection failures:** Check API keys in environment variables
- **Azure quota errors:** Verify subscription tier (F0 has 1 concurrent connection limit)

### Session Output Format

On session end, each vendor generates `output/{session_id}_{vendor}.json`:

```json
{
  "session_id": "debate_001",
  "audio_file": "debate_001.wav",
  "duration": 45.2,
  "segments": [
    {"start": 0.0, "end": 2.3, "speaker": "Speaker_0", "text": "안녕하세요"}
  ]
}
```

## Testing & Evaluation

### ASR Evaluation Pipeline

Located in `asr-eval/`:
- **Ground truth:** `debate_006.ref.txt` (syllable-segmented reference)
- **Conversion:** `convert_vendor.py` normalizes vendor output to evaluation format
- **Metrics:** WER (Word Error Rate), DER (Diarization Error Rate)

**Note:** Ground truth preparation requires manual transcription and RTTM diarization files.

### Local Testing Workflow

**Full Voice Print Testing:**

1. Start voice print server:
   ```bash
   cd diart-server
   ./start_all.sh  # Listens on port 7007
   ```

2. Start Spring Boot backend:
   ```bash
   ./run.sh  # Listens on port 8080
   ```

3. Enroll speakers (pre-debate):
   ```
   Open http://localhost:8080/enrollment.html
   For each participant:
     - Enter name: "찬성측 일번 토론자 커찬"
     - Click [녹음 시작]
     - Speak for 5-10 seconds (자기소개)
     - Click [다음 참여자]
   Click [토론 시작] when all enrolled (minimum 2)
   ```

4. Run debate transcription:
   ```
   Auto-redirects to http://localhost:8080/dashboard.html
   - 5-panel dashboard shows real-time transcription
   - Azure baseline: generic "Guest_1", "Guest_2"
   - VP adapters: real names "커찬", "홍길동"
   - Click [토론 종료] to stop
   ```

5. Check results:
   ```bash
   ls -l output/  # JSON files per vendor
   # debate_001_azure.json
   # debate_001_azure-voiceprint.json
   # debate_001_deepgram-voiceprint.json
   # ...
   ```

**Quick Test (No Enrollment):**

1. Start only Spring Boot: `./run.sh`
2. Open `http://localhost:8080/dashboard.html`
3. Enter session ID → [토론 시작]
4. Baseline vendors will use generic speaker labels

## Configuration Files

- **`application.yml`:** Vendor API endpoints, language settings, feature flags
- **`.env`:** API keys (never commit this file)
- **`build.gradle`:** Java 21 toolchain, Azure Speech SDK @jar dependency
- **`run.sh`:** Pre-flight checks for Azure key before starting server

## Important Architectural Decisions

### 1. Client-Side Audio Preprocessing

**Decision:** Browser performs 48kHz → 16kHz downsampling and Float32 → Int16 conversion.

**Rationale:**
- Reduces network traffic by 6x (4 bytes × 48kHz vs 2 bytes × 16kHz)
- Server only performs binary passthrough (zero CPU for audio processing)
- Scales linearly with number of concurrent users
- All vendors accept same format (16kHz mono LINEAR16)

**Trade-off:** Slight browser compatibility risk (edge cases in WebAudio API), but acceptable for Chrome/Edge target.

### 2. Virtual Threads for Vendor Fanout

**Decision:** Each vendor adapter receives audio in a separate Virtual Thread.

**Rationale:**
- Non-blocking audio distribution to 4+ vendors simultaneously
- Vendor-specific network delays don't cascade (Azure SDK uses blocking I/O)
- Simplifies error isolation (one vendor failure doesn't block others)

### 3. Azure Speaker Recognition Deprecation

**Critical:** Azure's Speaker Recognition API was **deprecated in Nov 2025**. This project has two Azure adapters:

1. **AzureAdapter** (baseline): Uses `ConversationTranscriber` for automatic diarization. Returns generic "Guest_1", "Guest_2" labels.
2. **AzureVoicePrintAdapter**: Uses Azure STT + our custom voice_print_server for enrolled speaker identification. Returns real names.

### 4. RTZR Hybrid Architecture

**Decision:** RTZR adapter runs two parallel streams (RTZR for text, Deepgram for speakers) and merges by timestamp.

**Rationale:**
- RTZR has excellent Korean STT but no native speaker diarization
- Deepgram provides high-quality diarization for Korean
- pyannote-audio (diart) is available but adds latency and complexity
- Timestamp-based merge is simpler than full speaker embedding alignment

### 5. Voice Print Architecture

**Decision:** Separate Python server (voice_print_server.py) handles speaker enrollment and identification. Java adapters communicate via WebSocket.

**Rationale:**
- pyannote models require PyTorch, incompatible with Java ecosystem
- Separate process allows GPU acceleration (MPS/CUDA) without affecting Spring Boot
- Enrollment can be reused across multiple transcription sessions
- Multiple Java adapters (Azure, Deepgram, Soniox) share same voice print server

**Trade-offs:**
- **Pro:** Vendor-agnostic speaker identification, any STT can add voice print
- **Pro:** Enrollment persists in server memory (no DB needed for prototype)
- **Con:** Additional service to deploy/monitor
- **Con:** Latency from dual-stream architecture (~200-500ms speaker ID delay)

## Known Limitations

- **Voice Print Server:** Requires separate Python process with GPU for optimal performance. CPU mode has ~800ms latency per 500ms audio chunk (not real-time on CPU).
- **Enrollment Persistence:** Speaker profiles stored in-memory only. Server restart clears all enrollments. Persistent storage not implemented.
- **Clova Streaming (Baseline):** No native speaker diarization support (returns "Speaker_0" only). NEST protocol provides text + timestamps but no speaker labels. Long Sentence (batch) API supports diarization but not implemented.
- **Clova Voice Print Adapter:** Requires voice_print_server.py on port 7008. Dual-stream architecture (Clova gRPC STT + voice_print_server) with 20-second merge timeout.
- **Azure F0 Tier:** Limited to 1 concurrent connection. Use S0 for multi-vendor testing.
- **Browser Support:** Chrome/Edge recommended. Safari WebAudio API has known quirks.
- **Korean-Specific Tuning:** Vendor default models are multilingual. Fine-tuning for Korean debate scenarios requires custom datasets.
- **Voice Print Latency:** Dual-stream architecture (STT + speaker ID) adds 200-500ms delay before speaker name is known. Text appears before speaker label in some cases.

## Related Documentation

- **SETUP_GUIDE.md:** Vendor API key provisioning, Korean language support status, cost estimates
- **diart-server/CLAUDE.md:** Voice print server architecture, pyannote model setup, performance tuning
- **asr-eval/CLAUDE.md:** Evaluation pipeline for CER, DER, cpWER, cpCER metrics
- **docs/voice-print-research.md:** Deep research on voice enrollment across vendors (spoiler: none support it natively as of June 2026)
- **API_DOCS.md:** WebSocket message formats, TypeScript types, React integration examples (if exists)
- **structure.md:** Detailed audio flow diagrams, lifecycle state machines, vendor protocols (if exists)

## When to Use Specialized Agents

- **Vendor adapter implementation:** Spawn `general-purpose` agent for vendor protocol reverse-engineering
- **Voice print server tuning:** Use `oh-my-claudecode:scientist` for pyannote model parameter optimization
- **Audio processing bugs:** Use `oh-my-claudecode:debugger` for WebSocket timing issues
- **Performance optimization:** Use `oh-my-claudecode:tracer` for latency profiling
- **Korean language tuning:** Spawn `oh-my-claudecode:scientist` for dataset analysis
- **Enrollment UI improvements:** Use `oh-my-claudecode:designer` for UX iteration

## Deployment Notes

**Not production-ready.** This is a benchmarking harness for vendor comparison, not a production transcription service.

**Missing for production:**
- Persistent storage (currently in-memory sessions)
- Authentication/authorization
- Rate limiting
- Metrics/observability (Prometheus/Grafana)
- Horizontal scaling (sessions are server-local)
- Audio recording/playback (only live streaming supported)

## Debugging Common Issues

### Voice Print Enrollment Fails

**Symptom:** `ENROLL_FAILURE` with "오디오가 너무 짧습니다"

**Diagnosis:**
1. Check CircularAudioBuffer has accumulated enough data:
   ```bash
   # Look for log: "CircularAudioBuffer available: X bytes"
   # Need: 10 seconds * 16000 Hz * 2 bytes = 320,000 bytes minimum
   ```
2. Check voice_print_server.py is running:
   ```bash
   curl http://localhost:7007/health || echo "Server down"
   ```
3. Check HF_TOKEN is set in diart-server/.env

**Fix:**
- Record for at least 5 seconds before clicking [다음 참여자]
- Restart voice_print_server.py with correct HF_TOKEN

### Speaker Names Are Generic ("Unknown_0")

**Symptom:** Voice print adapters return "Unknown_0", "Unknown_1" instead of enrolled names

**Diagnosis:**
1. Check enrollment actually succeeded (look for "Enrollment success" logs)
2. Check voice_print_server.py logs for similarity scores:
   ```bash
   tail -f diart-server/voice_print.log
   # Look for: "매칭: 커찬 (similarity=0.742)"
   ```
3. Similarity threshold may be too high (default 0.5)

**Fix:**
- Re-enroll speakers with clearer audio (less background noise)
- Adjust threshold in voice_print_server.py line 175: `self.similarity_threshold = 0.5`

### Dashboard Shows No Transcription

**Symptom:** Dashboard panels empty despite recording

**Diagnosis:**
1. Check WebSocket connections in browser console (F12)
2. Check vendor adapters are enabled in application.yml
3. Check API keys are set in environment variables
4. Look for errors in Spring Boot logs: `tail -f logs/application.log`

**Fix:**
- Verify `stt.vendors.<vendor>.enabled: true` in application.yml
- Check API key environment variables: `env | grep API_KEY`
- Restart Spring Boot after changing configs

### Clova Adapter Not Working

**Expected:** Clova is a skeleton implementation. It logs warnings:
```
[clova] gRPC 스트리밍 실제 구현 필요 (protobuf 정의 필요)
[clova] 응답 처리 로직 미구현
```

**To implement:**
1. Obtain Naver Cloud Clova Speech protobuf definitions (.proto files)
2. Compile with protoc to generate Java classes
3. Implement authentication (client_id/secret → access_token)
4. Replace mock logic in ClovaAdapter.java with real gRPC calls

## Last Updated

2026-06-11 — Clova gRPC adapters fully implemented: baseline (ClovaAdapter) and voice print (ClovaVoicePrintAdapter) using NEST protocol. All Voice Print adapters operational (Azure, Deepgram, Soniox, Clova). 5-panel dashboard supports 9 adapter configurations.
