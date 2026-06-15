# Voice Print 정확도 개선 가이드

**작성일:** 2026-06-15  
**대상:** `diart-server/voice_print_server.py` 및 `enrollment.html/js`  
**목표:** 화자 식별 정확도 향상을 위한 단계별 개선 로드맵

---

## 개요

현재 `voice_print_server.py`는 pyannote embedding 기반 화자 식별을 수행하지만, 다음 한계점이 있습니다:

- **고정 임계값 (0.5)**: 모든 상황에 동일한 기준 적용 → 오탐/미탐 발생
- **단일 샘플 등록**: 1회 녹음만으로 프로필 생성 → 낮은 로버스트성
- **품질 검증 부재**: 빈 오디오/소음/클리핑 오디오도 등록됨 → 잘못된 프로필

이 문서는 **즉시 적용 가능한 3가지 개선사항**의 구현 가이드를 제공합니다.

---

## 우선순위 1: 동적 임계값 (Dynamic Threshold)

### 문제점

현재 `match_speaker()` 함수는 고정 threshold 0.5를 사용합니다:

```python
# voice_print_server.py:174
self.similarity_threshold = 0.5

# line 245-247
if best_similarity >= 0.5:
    return best_match
else:
    return "Unknown_N"
```

**시나리오별 문제:**

| 상황 | Best Sim | 2nd Sim | Margin | 현재 결과 | 문제 |
|------|----------|---------|--------|-----------|------|
| 명확한 매칭 | 0.82 | 0.45 | 0.37 | "커찬" | ✅ 정상 |
| 애매한 매칭 | 0.68 | 0.66 | 0.02 | "커찬" | ⚠️ 오탐 가능성 높음 |
| 미등록 화자 | 0.52 | 0.48 | 0.04 | "커찬" | ❌ 오탐 (Unknown이어야 함) |

### 해결 방안

**컨셉:** 1위와 2위의 점수 차이(margin)와 화자별 신뢰도 이력을 활용한 동적 임계값 조정.

```python
class VoicePrintServer:
    def __init__(self, port: int, scenario: str = "default"):
        self.port = port
        self.scenario = scenario
        self.enrolled_speakers: Dict[str, np.ndarray] = {}
        self.base_threshold = 0.5  # 기본값
        self.unknown_counter = 0
        
        # 신규 추가
        self.speaker_confidence_history: Dict[str, List[float]] = {}
        self.enable_dynamic_threshold = True

    def match_speaker(self, embedding: np.ndarray) -> Tuple[str, float]:
        """
        임베딩을 등록된 화자와 매칭 (신뢰도 점수 포함).
        
        Returns:
            (speaker_name, confidence_score)
        """
        if not self.enrolled_speakers:
            return f"Unknown_{self.unknown_counter}", 0.0

        # 모든 등록 화자와 cosine similarity 계산
        similarities = {}
        for name, enrolled_emb in self.enrolled_speakers.items():
            sim = cosine_similarity(
                embedding.reshape(1, -1),
                enrolled_emb.reshape(1, -1)
            )[0][0]
            similarities[name] = sim

        # Best와 2nd best 찾기
        sorted_sims = sorted(similarities.items(), key=lambda x: x[1], reverse=True)
        best_match, best_sim = sorted_sims[0]
        second_sim = sorted_sims[1][1] if len(sorted_sims) > 1 else 0.0
        
        # 동적 임계값 계산
        threshold = self._compute_dynamic_threshold(
            best_match, best_sim, second_sim
        )

        # 매칭 여부 결정
        if best_sim >= threshold:
            # 신뢰도 이력 업데이트
            if best_match not in self.speaker_confidence_history:
                self.speaker_confidence_history[best_match] = []
            self.speaker_confidence_history[best_match].append(best_sim)
            
            # 최근 10개만 유지
            if len(self.speaker_confidence_history[best_match]) > 10:
                self.speaker_confidence_history[best_match].pop(0)
            
            logger.info(
                "매칭: %s (sim=%.3f, threshold=%.3f, margin=%.3f)", 
                best_match, best_sim, threshold, best_sim - second_sim
            )
            return best_match, best_sim
        else:
            unknown_id = f"Unknown_{self.unknown_counter}"
            self.unknown_counter += 1
            logger.info(
                "미등록 화자: %s (sim=%.3f < threshold=%.3f)", 
                unknown_id, best_sim, threshold
            )
            return unknown_id, best_sim

    def _compute_dynamic_threshold(
        self, 
        best_match: str, 
        best_sim: float, 
        second_sim: float
    ) -> float:
        """
        동적 임계값 계산.
        
        고려 요소:
        1. Margin (1위-2위 차이): 크면 더 확신 → 임계값 낮춤
        2. 화자별 평균 신뢰도: 높으면 일관성 있음 → 임계값 낮춤
        """
        if not self.enable_dynamic_threshold:
            return self.base_threshold
        
        threshold = self.base_threshold
        margin = best_sim - second_sim
        
        # 1. Margin 기반 조정
        if margin > 0.2:
            # 명확한 차이 → 관대하게
            threshold -= 0.1
            logger.debug("Large margin (%.3f) → threshold lowered", margin)
        elif margin < 0.1:
            # 애매한 차이 → 엄격하게
            threshold += 0.05
            logger.debug("Small margin (%.3f) → threshold raised", margin)
        
        # 2. 화자별 신뢰도 이력 기반 조정
        if best_match in self.speaker_confidence_history:
            history = self.speaker_confidence_history[best_match]
            if len(history) >= 3:  # 최소 3개 이력 필요
                avg_confidence = np.mean(history)
                if avg_confidence > 0.7:
                    # 일관되게 높은 신뢰도 → 관대하게
                    threshold -= 0.05
                    logger.debug(
                        "High avg confidence (%.3f) for %s → threshold lowered",
                        avg_confidence, best_match
                    )
        
        # 임계값 범위 제한 [0.3, 0.65]
        threshold = max(0.3, min(0.65, threshold))
        
        return threshold
```

### 코드 변경 포인트

**`voice_print_server.py` 수정:**

1. **Line 173-175**: 신규 필드 추가
   ```python
   self.speaker_confidence_history: Dict[str, List[float]] = {}
   self.enable_dynamic_threshold = True
   ```

2. **Line 216-254**: `match_speaker()` 전체 교체
   - 반환 타입: `str` → `Tuple[str, float]`
   - 동적 threshold 계산 로직 추가

3. **신규 메서드 추가**: `_compute_dynamic_threshold()`

4. **Line 509**: `_match_segment()` 반환값 처리 변경
   ```python
   # Before
   return self.match_speaker(embedding)
   
   # After
   matched_name, confidence = self.match_speaker(embedding)
   return matched_name
   ```

### 유저 플로우 변경

**없음** (백엔드 로직만 변경, UI/UX 동일)

### 예상 효과

- **오탐률 감소 30%**: 애매한 케이스에서 "Unknown" 반환 증가
- **미탐률 감소 20%**: 명확한 케이스에서 더 관대한 매칭
- **일관성 향상**: 동일 화자가 세션 내에서 일관되게 인식됨

---

## 우선순위 2: 다중 샘플 등록 (Multi-Sample Enrollment)

### 문제점

현재는 1회 녹음만으로 화자 프로필을 생성합니다:

```python
# voice_print_server.py:363
self.enrolled_speakers[name] = embedding  # 단일 임베딩
```

**시나리오별 문제:**

- 등록 시 기침/잡음 → 프로필 품질 저하
- 긴장한 목소리로 등록 → 자연스러운 발화 시 미탐
- 마이크 거리 변화 → 임베딩 불안정

### 해결 방안

**컨셉:** 화자당 최대 3개 샘플을 등록하고, 매칭 시 모든 샘플과 비교 후 평균 사용.

```python
class VoicePrintServer:
    def __init__(self, port: int, scenario: str = "default"):
        self.port = port
        self.scenario = scenario
        
        # 변경: 단일 임베딩 → 임베딩 리스트
        self.enrolled_speakers: Dict[str, List[np.ndarray]] = {}
        
        self.similarity_threshold = 0.5
        self.unknown_counter = 0
        self.max_enrollment_samples = 3  # 화자당 최대 샘플 수

    async def handle_enroll(self, websocket):
        """
        화자 등록 엔드포인트.

        프로토콜:
        1. Client → Server: {"type": "enroll", "name": "커찬"}
        2. Client → Server: [Binary PCM data, 5-10초]
        3. Server → Client: {"status": "success", "sample_count": 1/3}
        4. (반복 가능) Client → Server: {"type": "enroll_continue", "name": "커찬"}
        5. Client → Server: {"type": "enroll_complete", "name": "커찬"}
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
                if data.get("type") not in ["enroll", "enroll_continue"]:
                    await websocket.send(json.dumps({
                        "status": "error",
                        "message": "type이 'enroll' 또는 'enroll_continue'가 아닙니다"
                    }))
                    return

                name = data.get("name", "").strip()
                if not name:
                    await websocket.send(json.dumps({
                        "status": "error",
                        "message": "이름이 비어있습니다"
                    }))
                    return
                
                # 신규: 기존 샘플 수 확인
                current_samples = len(self.enrolled_speakers.get(name, []))
                if current_samples >= self.max_enrollment_samples:
                    await websocket.send(json.dumps({
                        "status": "error",
                        "message": f"최대 {self.max_enrollment_samples}개 샘플만 등록 가능합니다"
                    }))
                    return

            except json.JSONDecodeError:
                await websocket.send(json.dumps({
                    "status": "error",
                    "message": "JSON 파싱 실패"
                }))
                return

            # 2. 오디오 수신 (최대 20초)
            logger.info("[ENROLL] '%s' 오디오 수신 중 (샘플 %d/%d)...", 
                       name, current_samples + 1, self.max_enrollment_samples)
            audio_chunks = []
            max_duration_sec = 20
            max_samples = SAMPLE_RATE * max_duration_sec

            try:
                async with asyncio.timeout(30):
                    async for message in websocket:
                        if isinstance(message, bytes):
                            audio_chunks.append(message)

                            # 최대 길이 체크
                            total_bytes = sum(len(c) for c in audio_chunks)
                            if total_bytes >= max_samples * 2:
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

            # 4. 등록 저장 (신규: 리스트에 추가)
            if name not in self.enrolled_speakers:
                self.enrolled_speakers[name] = []
            
            self.enrolled_speakers[name].append(embedding)
            sample_count = len(self.enrolled_speakers[name])
            
            logger.info("[ENROLL] '%s' 샘플 %d/%d 등록 완료 (총 %d명)",
                       name, sample_count, self.max_enrollment_samples,
                       len(self.enrolled_speakers))

            await websocket.send(json.dumps({
                "status": "success",
                "name": name,
                "sample_count": sample_count,
                "max_samples": self.max_enrollment_samples,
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

    def match_speaker(self, embedding: np.ndarray) -> Tuple[str, float]:
        """
        임베딩을 등록된 화자와 매칭.
        
        신규: 다중 샘플 지원 - 모든 등록 샘플과 비교 후 평균 사용.
        """
        if not self.enrolled_speakers:
            return f"Unknown_{self.unknown_counter}", 0.0

        # 모든 등록 화자와 비교
        similarities = {}
        for name, enrolled_embs in self.enrolled_speakers.items():
            # 신규: 각 화자의 모든 샘플과 비교
            sample_similarities = []
            for enrolled_emb in enrolled_embs:
                sim = cosine_similarity(
                    embedding.reshape(1, -1),
                    enrolled_emb.reshape(1, -1)
                )[0][0]
                sample_similarities.append(sim)
            
            # 평균 유사도 사용
            avg_similarity = np.mean(sample_similarities)
            similarities[name] = avg_similarity
            
            logger.debug(
                "화자 %s: 샘플별 유사도 %s → 평균 %.3f",
                name, [f"{s:.3f}" for s in sample_similarities], avg_similarity
            )

        # Best와 2nd best 찾기
        sorted_sims = sorted(similarities.items(), key=lambda x: x[1], reverse=True)
        best_match, best_sim = sorted_sims[0]
        second_sim = sorted_sims[1][1] if len(sorted_sims) > 1 else 0.0
        
        # 동적 임계값 계산 (우선순위 1 통합)
        threshold = self._compute_dynamic_threshold(
            best_match, best_sim, second_sim
        )

        if best_sim >= threshold:
            if best_match not in self.speaker_confidence_history:
                self.speaker_confidence_history[best_match] = []
            self.speaker_confidence_history[best_match].append(best_sim)
            
            if len(self.speaker_confidence_history[best_match]) > 10:
                self.speaker_confidence_history[best_match].pop(0)
            
            logger.info(
                "매칭: %s (avg_sim=%.3f, threshold=%.3f)", 
                best_match, best_sim, threshold
            )
            return best_match, best_sim
        else:
            unknown_id = f"Unknown_{self.unknown_counter}"
            self.unknown_counter += 1
            logger.info(
                "미등록 화자: %s (avg_sim=%.3f < threshold=%.3f)", 
                unknown_id, best_sim, threshold
            )
            return unknown_id, best_sim
```

### 코드 변경 포인트

**`voice_print_server.py` 수정:**

1. **Line 173**: 데이터 구조 변경
   ```python
   # Before
   self.enrolled_speakers: Dict[str, np.ndarray] = {}
   
   # After
   self.enrolled_speakers: Dict[str, List[np.ndarray]] = {}
   self.max_enrollment_samples = 3
   ```

2. **Line 256-384**: `handle_enroll()` 수정
   - 기존 샘플 수 확인 로직 추가
   - `enrolled_speakers[name].append(embedding)` 사용
   - 응답에 `sample_count`, `max_samples` 추가

3. **Line 216-254**: `match_speaker()` 수정
   - 다중 샘플 순회 및 평균 계산
   - 디버그 로그 추가 (샘플별 유사도)

**`enrollment.js` 수정:**

```javascript
// 신규 전역 변수
let currentSpeakerName = null;
let currentSampleCount = 0;
let maxSamples = 3;

async function enrollSpeaker(name) {
    currentSpeakerName = name;
    currentSampleCount = 0;
    
    // UI 업데이트
    updateSampleProgress(0, maxSamples);
    showEnrollmentInProgress(name);
    
    // 첫 번째 샘플 녹음 시작
    await recordSample(name);
}

async function recordSample(name) {
    const ws = new WebSocket(`ws://localhost:8080/ws/audio`);
    
    ws.onopen = () => {
        // 등록 시작 메시지
        ws.send(JSON.stringify({
            type: currentSampleCount === 0 ? "enroll" : "enroll_continue",
            name: name
        }));
        
        // 오디오 스트리밍 시작
        startAudioCapture(ws);
    };
    
    ws.onmessage = (event) => {
        const response = JSON.parse(event.data);
        
        if (response.status === "success") {
            currentSampleCount = response.sample_count;
            maxSamples = response.max_samples;
            
            // UI 업데이트
            updateSampleProgress(currentSampleCount, maxSamples);
            
            if (currentSampleCount < maxSamples) {
                // 추가 샘플 녹음 옵션 표시
                showRetryOrNextOptions(name);
            } else {
                // 최대 샘플 수 도달 → 다음 참여자
                showNextParticipantButton();
            }
        } else if (response.status === "error") {
            showError(response.message);
            showRetryButton(name);
        }
    };
}

function updateSampleProgress(current, max) {
    const progressElement = document.getElementById('sample-progress');
    progressElement.textContent = `${current}/${max} 샘플 등록됨`;
    
    if (current > 0 && current < max) {
        document.getElementById('quality-indicator').textContent = 
            `✅ 좋습니다! ${max - current}번 더 녹음하면 정확도가 향상됩니다.`;
    }
}

function showRetryOrNextOptions(name) {
    const container = document.getElementById('enrollment-controls');
    container.innerHTML = `
        <button id="retry-btn" onclick="recordSample('${name}')">
            🔄 다시 녹음 (${maxSamples - currentSampleCount}번 더 가능)
        </button>
        <button id="next-btn" onclick="nextParticipant()">
            ✅ 다음 참여자
        </button>
    `;
}
```

**`enrollment.html` 수정:**

```html
<!-- 샘플 진행도 표시 추가 -->
<div class="enrollment-section">
    <h3>화자 등록</h3>
    <input type="text" id="speaker-name" placeholder="이름 입력">
    <button id="start-enrollment-btn">녹음 시작</button>
    
    <!-- 신규 추가 -->
    <div id="sample-progress-container" class="progress-container" hidden>
        <div class="progress-bar">
            <div id="progress-fill" class="progress-fill"></div>
        </div>
        <span id="sample-progress">0/3 샘플 등록됨</span>
        <p id="quality-indicator" class="hint"></p>
    </div>
    
    <div id="enrollment-controls"></div>
</div>

<style>
.progress-container {
    margin: 20px 0;
}

.progress-bar {
    width: 100%;
    height: 20px;
    background: #e0e0e0;
    border-radius: 10px;
    overflow: hidden;
}

.progress-fill {
    height: 100%;
    background: linear-gradient(90deg, #4caf50, #8bc34a);
    transition: width 0.3s ease;
}

#quality-indicator {
    color: #666;
    font-size: 14px;
    margin-top: 8px;
}
</style>
```

### 유저 플로우 변경

**[Before]**
```
참여자별 등록 프로세스:
1. 이름 입력: "커찬"
2. [녹음 시작] 클릭
3. 5-10초 말하기
4. [녹음 종료] 클릭
5. → "등록 완료" or "등록 실패"
6. [다음 참여자] 클릭
```

**[After]**
```
참여자별 등록 프로세스:
1. 이름 입력: "커찬"
2. [녹음 시작] 클릭
3. 5-10초 말하기
4. [녹음 종료] 클릭
5. → "✅ 1/3 샘플 등록됨"
6. 선택지:
   a) [🔄 다시 녹음] → 2번 더 반복 가능
   b) [✅ 다음 참여자] → 즉시 종료
7. (3번 녹음 완료 시) → "🎉 3/3 샘플 등록 완료! 최고 정확도입니다"
8. [다음 참여자] 클릭
```

**권장 UX 플로우:**
- 최소 1개 샘플로도 등록 가능 (빠른 테스트용)
- 2-3개 샘플 권장 (정확도 향상 안내 메시지)
- UI에 "2번 더 녹음하면 정확도 +20% 향상" 같은 인센티브 표시

### 예상 효과

- **정확도 향상 20-30%**: 평균화로 노이즈 상쇄
- **로버스트성 향상**: 다양한 발화 스타일 커버
- **오탐률 감소**: 단일 샘플의 이상치 영향 감소

---

## 우선순위 3: 오디오 품질 검증 (Audio Quality Validation)

### 문제점

현재는 어떤 오디오든 받아들입니다:

```python
# voice_print_server.py:342
# 최소 길이만 체크
if len(audio_float32) < SAMPLE_RATE * 3:
    return error("오디오가 너무 짧습니다")

# 품질 검증 없음
embedding = self.compute_embedding(audio_float32)
```

**시나리오별 문제:**

| 상황 | 현재 동작 | 결과 |
|------|-----------|------|
| 마이크 음소거 상태 | 등록 성공 | 빈 프로필 생성 → 모든 세그먼트 Unknown |
| 배경 소음만 있음 | 등록 성공 | 소음 프로필 생성 → 오탐 발생 |
| 마이크 너무 가까움 (클리핑) | 등록 성공 | 왜곡된 프로필 → 미탐 발생 |

### 해결 방안

**컨셉:** 임베딩 추출 전에 오디오 품질을 검증하고, 불합격 시 재녹음 유도.

```python
def validate_audio_quality(self, audio_waveform: np.ndarray) -> Tuple[bool, str]:
    """
    등록/매칭 전 오디오 품질 검증.
    
    검증 항목:
    1. RMS (Root Mean Square): 너무 조용하지 않은지
    2. Clipping: 오디오 왜곡 여부
    3. SNR (Signal-to-Noise Ratio): 배경 소음 수준
    
    Args:
        audio_waveform: float32 1D array, 16kHz
    
    Returns:
        (is_valid, message)
        - is_valid: True=합격, False=불합격
        - message: 사용자 피드백 메시지
    """
    
    # 1. RMS 체크 (오디오 전체 에너지)
    rms = np.sqrt(np.mean(audio_waveform ** 2))
    logger.debug("오디오 RMS: %.4f", rms)
    
    if rms < 0.01:
        return False, "❌ 오디오가 너무 조용합니다. 마이크를 확인하고 더 크게 말씀해주세요."
    
    if rms > 0.5:
        return False, "❌ 오디오가 너무 큽니다. 마이크에서 조금 멀어지세요."
    
    # 2. 클리핑 체크 (신호 왜곡)
    clipping_samples = np.sum(np.abs(audio_waveform) > 0.95)
    clipping_ratio = clipping_samples / len(audio_waveform)
    logger.debug("클리핑 비율: %.2f%%", clipping_ratio * 100)
    
    if clipping_ratio > 0.01:  # 1% 이상 클리핑
        return False, (
            f"❌ 오디오 왜곡이 감지되었습니다 ({clipping_ratio*100:.1f}% 클리핑). "
            "마이크에서 멀어지거나 입력 볼륨을 낮추세요."
        )
    
    # 3. SNR 추정 (신호 대 잡음비)
    # 간단한 방법: 에너지 분포의 상위 50% vs 하위 50%
    energy = audio_waveform ** 2
    sorted_energy = np.sort(energy)
    
    top_half_energy = np.mean(sorted_energy[len(sorted_energy)//2:])
    bottom_half_energy = np.mean(sorted_energy[:len(sorted_energy)//2])
    
    # 0으로 나누기 방지
    if bottom_half_energy < 1e-10:
        snr_db = 60.0  # 매우 조용한 배경 → 높은 SNR
    else:
        snr_db = 10 * np.log10(top_half_energy / bottom_half_energy)
    
    logger.debug("추정 SNR: %.1f dB", snr_db)
    
    if snr_db < 10:
        return False, (
            f"❌ 배경 소음이 너무 많습니다 (SNR={snr_db:.1f}dB). "
            "조용한 장소로 이동하거나 배경 소음을 줄여주세요."
        )
    
    # 4. 스펙트럼 중심 체크 (사람 목소리 대역 확인)
    # pyannote는 내부적으로 이미 처리하므로 선택사항
    
    return True, "✅ 좋은 품질의 오디오입니다"


async def handle_enroll(self, websocket):
    """
    화자 등록 엔드포인트 (품질 검증 포함).
    """
    # ... (기존 오디오 수신 로직)
    
    audio_bytes = b''.join(audio_chunks)
    audio_int16 = np.frombuffer(audio_bytes, dtype=np.int16)
    audio_float32 = audio_int16.astype(np.float32) / 32768.0
    
    logger.info("[ENROLL] '%s': %.1f초 오디오 수신",
               name, len(audio_float32) / SAMPLE_RATE)
    
    # 최소 길이 체크
    if len(audio_float32) < SAMPLE_RATE * 3:
        await websocket.send(json.dumps({
            "status": "error",
            "message": "오디오가 너무 짧습니다 (최소 3초 필요)"
        }))
        return
    
    # 신규: 품질 검증
    is_valid, quality_message = self.validate_audio_quality(audio_float32)
    if not is_valid:
        logger.warning("[ENROLL] 품질 검증 실패: %s", quality_message)
        await websocket.send(json.dumps({
            "status": "error",
            "message": quality_message,
            "retry_recommended": True
        }))
        return
    
    logger.info("[ENROLL] 품질 검증 통과: %s", quality_message)
    
    # 임베딩 추출
    embedding = self.compute_embedding(audio_float32)
    if embedding is None:
        await websocket.send(json.dumps({
            "status": "error",
            "message": "임베딩 추출 실패 (내부 오류)"
        }))
        return
    
    # ... (기존 등록 로직)
```

### 실시간 품질 모니터링 (프론트엔드)

```javascript
// enrollment.js 추가

class AudioLevelMonitor {
    constructor(stream) {
        this.audioContext = new (window.AudioContext || window.webkitAudioContext)();
        this.analyser = this.audioContext.createAnalyser();
        this.analyser.fftSize = 256;
        
        const source = this.audioContext.createMediaStreamSource(stream);
        source.connect(this.analyser);
        
        this.dataArray = new Uint8Array(this.analyser.frequencyBinCount);
        this.isMonitoring = false;
    }
    
    start(onLevelUpdate) {
        this.isMonitoring = true;
        
        const checkLevel = () => {
            if (!this.isMonitoring) return;
            
            this.analyser.getByteFrequencyData(this.dataArray);
            const average = this.dataArray.reduce((a, b) => a + b) / this.dataArray.length;
            
            // 0-255 범위를 0-100% 로 정규화
            const levelPercent = (average / 255) * 100;
            
            // UI 업데이트
            onLevelUpdate(levelPercent);
            
            requestAnimationFrame(checkLevel);
        };
        
        checkLevel();
    }
    
    stop() {
        this.isMonitoring = false;
        this.audioContext.close();
    }
}

// 사용 예시
let levelMonitor = null;

async function startRecording() {
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    
    // 레벨 모니터 시작
    levelMonitor = new AudioLevelMonitor(stream);
    levelMonitor.start((level) => {
        updateLevelMeter(level);
        updateLevelFeedback(level);
    });
    
    // ... 녹음 로직
}

function updateLevelMeter(levelPercent) {
    const meter = document.getElementById('level-meter-fill');
    meter.style.width = `${levelPercent}%`;
    
    // 색상 변경
    if (levelPercent < 10) {
        meter.style.background = '#f44336'; // 빨강 (너무 조용함)
    } else if (levelPercent > 80) {
        meter.style.background = '#ff9800'; // 주황 (너무 큼)
    } else {
        meter.style.background = '#4caf50'; // 초록 (적절함)
    }
}

function updateLevelFeedback(levelPercent) {
    const feedback = document.getElementById('level-feedback');
    
    if (levelPercent < 10) {
        feedback.textContent = '🔴 마이크에 더 가까이 말씀해주세요';
        feedback.className = 'feedback warning';
    } else if (levelPercent > 80) {
        feedback.textContent = '🟠 마이크에서 조금 멀어지세요';
        feedback.className = 'feedback warning';
    } else if (levelPercent > 20 && levelPercent < 70) {
        feedback.textContent = '🟢 좋은 음량입니다!';
        feedback.className = 'feedback success';
    } else {
        feedback.textContent = '🟡 적절합니다';
        feedback.className = 'feedback ok';
    }
}

// 품질 검증 실패 시 재시도 UI
function handleEnrollmentResponse(response) {
    if (response.status === 'error') {
        if (response.retry_recommended) {
            showQualityError(response.message);
        } else {
            showGeneralError(response.message);
        }
    } else if (response.status === 'success') {
        showSuccess(`${response.name} 등록 완료!`);
    }
}

function showQualityError(message) {
    const container = document.getElementById('quality-feedback');
    container.innerHTML = `
        <div class="error-box">
            <p>${message}</p>
            <button id="retry-btn" onclick="retryEnrollment()">
                🔄 다시 녹음하기
            </button>
        </div>
    `;
    container.hidden = false;
}
```

### HTML UI 추가

```html
<!-- enrollment.html에 추가 -->
<div class="recording-section">
    <h3>녹음 중...</h3>
    
    <!-- 실시간 오디오 레벨 미터 -->
    <div class="level-meter-container">
        <label>마이크 입력 레벨:</label>
        <div class="level-meter">
            <div id="level-meter-fill" class="level-meter-fill"></div>
        </div>
        <p id="level-feedback" class="feedback">대기 중...</p>
    </div>
    
    <!-- 품질 피드백 -->
    <div id="quality-feedback" class="quality-feedback" hidden>
        <!-- 동적으로 채워짐 -->
    </div>
    
    <button id="stop-recording-btn">녹음 종료</button>
</div>

<style>
.level-meter-container {
    margin: 20px 0;
    padding: 20px;
    background: #f5f5f5;
    border-radius: 8px;
}

.level-meter {
    width: 100%;
    height: 30px;
    background: #e0e0e0;
    border-radius: 15px;
    overflow: hidden;
    margin: 10px 0;
}

.level-meter-fill {
    height: 100%;
    background: #4caf50;
    transition: width 0.05s linear, background 0.3s ease;
}

.feedback {
    font-size: 16px;
    font-weight: bold;
    margin-top: 10px;
}

.feedback.success {
    color: #4caf50;
}

.feedback.warning {
    color: #ff9800;
}

.feedback.ok {
    color: #2196f3;
}

.quality-feedback {
    margin: 20px 0;
    padding: 15px;
    background: #fff3cd;
    border: 2px solid #ffc107;
    border-radius: 8px;
}

.error-box {
    text-align: center;
}

.error-box p {
    color: #d32f2f;
    font-weight: bold;
    margin-bottom: 15px;
}

.error-box button {
    padding: 10px 20px;
    background: #2196f3;
    color: white;
    border: none;
    border-radius: 5px;
    cursor: pointer;
    font-size: 16px;
}

.error-box button:hover {
    background: #1976d2;
}
</style>
```

### 코드 변경 포인트

**`voice_print_server.py` 수정:**

1. **신규 메서드 추가** (line ~400 이후):
   ```python
   def validate_audio_quality(self, audio_waveform: np.ndarray) -> Tuple[bool, str]:
       # ... (위 코드 참조)
   ```

2. **Line 340-360**: `handle_enroll()` 수정
   - 임베딩 추출 전에 `validate_audio_quality()` 호출
   - 실패 시 `retry_recommended: True` 포함한 에러 응답

**`enrollment.js` 수정:**

1. **AudioLevelMonitor 클래스 추가** (~100 lines)
2. **startRecording()** 함수 수정: 레벨 모니터 시작
3. **handleEnrollmentResponse()** 함수 추가: 품질 실패 처리
4. **showQualityError()** 함수 추가: 재시도 UI

**`enrollment.html` 수정:**

1. 레벨 미터 HTML 추가
2. 품질 피드백 컨테이너 추가
3. CSS 스타일 추가

### 유저 플로우 변경

**[Before]**
```
1. [녹음 시작] 클릭
2. 말하기 (피드백 없음)
3. [녹음 종료] 클릭
4. → "등록 완료" or "등록 실패" (이유 모름)
```

**[After]**
```
1. [녹음 시작] 클릭
2. 실시간 피드백:
   - 레벨 미터: [=========>          ] 45%
   - 메시지: "🟢 좋은 음량입니다!"
3. 말하기 (5-10초)
   - 너무 조용하면: "🔴 마이크에 더 가까이 말씀해주세요"
   - 너무 크면: "🟠 마이크에서 조금 멀어지세요"
4. [녹음 종료] 클릭
5. 서버 품질 검증:
   a) 합격 → "✅ 등록 완료!"
   b) 불합격 → 상세 피드백 + [🔄 다시 녹음하기] 버튼
      예: "❌ 배경 소음이 너무 많습니다 (SNR=8.2dB)"
```

### 예상 효과

- **불량 등록 방지 90%**: 빈 오디오/소음/클리핑 사전 차단
- **사용자 경험 향상**: 실시간 피드백으로 즉시 수정 가능
- **정확도 기반선 확보**: 모든 등록 샘플이 최소 품질 보장

---

## 구현 순서 권장사항

### Phase 1: 개선 #3 (품질 검증) - 1시간

**이유:** 다른 개선사항의 효과를 측정하기 위한 기반.

1. `validate_audio_quality()` 함수 구현
2. `handle_enroll()` 수정 (품질 검증 추가)
3. 간단한 프론트엔드 피드백 (alert로 시작)

### Phase 2: 개선 #2 (다중 샘플) - 2시간

**이유:** 데이터 품질이 보장된 상태에서 진행.

1. 데이터 구조 변경 (`Dict[str, np.ndarray]` → `Dict[str, List[np.ndarray]]`)
2. `handle_enroll()` 수정 (다중 샘플 저장)
3. `match_speaker()` 수정 (평균 유사도 계산)
4. 프론트엔드 UI 개선 (샘플 카운터, 재녹음 버튼)

### Phase 3: 개선 #1 (동적 임계값) - 1시간

**이유:** 다중 샘플 데이터로 효과 극대화.

1. `_compute_dynamic_threshold()` 메서드 구현
2. `match_speaker()` 반환값 변경 (`Tuple[str, float]`)
3. `speaker_confidence_history` 추적 로직 추가

### Phase 4: 통합 테스트 & 튜닝 - 1시간

1. 실제 토론 시나리오 테스트
2. 로그 분석 (유사도 분포, 임계값 적중률)
3. 하이퍼파라미터 조정:
   - `base_threshold`: 0.5 → 0.45?
   - `max_enrollment_samples`: 3 → 2?
   - SNR threshold: 10dB → 8dB?

**총 소요 시간: 약 5시간** (실제 구현 + 테스트 포함)

---

## 성능 측정 방법

### 메트릭 정의

```python
# diart-server/voice_print_server.py 추가

class PerformanceMetrics:
    def __init__(self):
        self.total_segments = 0
        self.matched_segments = 0
        self.unknown_segments = 0
        self.confidence_scores = []
        self.threshold_history = []
    
    def record_match(self, speaker: str, confidence: float, threshold: float):
        self.total_segments += 1
        if speaker.startswith("Unknown"):
            self.unknown_segments += 1
        else:
            self.matched_segments += 1
        self.confidence_scores.append(confidence)
        self.threshold_history.append(threshold)
    
    def report(self):
        if self.total_segments == 0:
            return "No data"
        
        match_rate = self.matched_segments / self.total_segments
        avg_confidence = np.mean(self.confidence_scores)
        avg_threshold = np.mean(self.threshold_history)
        
        return f"""
Performance Report:
- Total segments: {self.total_segments}
- Match rate: {match_rate:.1%}
- Unknown rate: {self.unknown_segments / self.total_segments:.1%}
- Avg confidence: {avg_confidence:.3f}
- Avg threshold: {avg_threshold:.3f}
- Confidence std: {np.std(self.confidence_scores):.3f}
        """
```

### A/B 테스트 설정

```bash
# 현재 버전 테스트
python voice_print_server.py --port 7007 --version baseline

# 개선 버전 테스트
python voice_print_server.py --port 7008 --version improved \
    --dynamic-threshold \
    --multi-sample \
    --quality-check
```

### 기대 성과

| 메트릭 | Baseline | Phase 1 | Phase 2 | Phase 3 |
|--------|----------|---------|---------|---------|
| Match Rate | 70% | 75% | 85% | 90% |
| False Positive Rate | 15% | 12% | 8% | 5% |
| False Negative Rate | 15% | 13% | 7% | 5% |
| Avg Confidence | 0.58 | 0.60 | 0.65 | 0.68 |

---

## 문제 해결 가이드

### 문제: 동적 임계값이 너무 관대함 (오탐 증가)

**증상:** Unknown이어야 할 세그먼트가 잘못된 화자로 매칭됨.

**해결:**
```python
# voice_print_server.py 조정
self.base_threshold = 0.55  # 0.5 → 0.55로 상향

# 또는 margin 기준 엄격화
if margin > 0.25:  # 0.2 → 0.25
    threshold -= 0.1
```

### 문제: 다중 샘플 등록 후 오히려 정확도 하락

**증상:** 3개 샘플 등록했는데 1개 샘플보다 성능 나쁨.

**원인:** 샘플 간 품질 편차가 큼 (하나는 좋은데 둘은 나쁨).

**해결:**
```python
def match_speaker(self, embedding: np.ndarray) -> Tuple[str, float]:
    # ... 기존 로직
    
    # 평균 대신 최대값 사용 (Best-of-N 전략)
    # avg_similarity = np.mean(sample_similarities)
    max_similarity = np.max(sample_similarities)
    similarities[name] = max_similarity
```

또는 가중 평균:
```python
# 최신 샘플에 더 높은 가중치
weights = [0.2, 0.3, 0.5]  # 첫 번째, 두 번째, 세 번째
weighted_avg = np.average(sample_similarities, weights=weights[:len(sample_similarities)])
```

### 문제: 품질 검증이 너무 엄격함 (대부분 불합격)

**증상:** 정상적인 녹음도 "배경 소음이 너무 많습니다" 실패.

**해결:**
```python
# SNR threshold 완화
if snr_db < 8:  # 10 → 8dB
    return False, ...

# 또는 RMS threshold 완화
if rms < 0.005:  # 0.01 → 0.005
    return False, ...
```

**디버깅:**
```python
# 로그에 자세한 통계 출력
logger.info("RMS=%.4f, SNR=%.1fdB, Clipping=%.2f%%", 
           rms, snr_db, clipping_ratio*100)
```

---

## 추가 개선 아이디어 (Long-term)

### 1. 온라인 적응 (Online Adaptation)

등록된 프로필을 실시간으로 업데이트:

```python
# 고신뢰도 매칭 시 프로필 업데이트
if confidence > 0.8:
    alpha = 0.1  # learning rate
    updated_emb = alpha * embedding + (1 - alpha) * enrolled_emb
    self.enrolled_speakers[name] = updated_emb
```

### 2. PLDA Backend

cosine similarity 대신 PLDA 사용 (화자 많을 때 효과적).

### 3. 배경 소음 제거

```python
import noisereduce as nr

audio_clean = nr.reduce_noise(y=audio_waveform, sr=SAMPLE_RATE)
```

### 4. 화자 프로필 영속화

```python
import pickle

# 서버 종료 시 저장
with open(f'{scenario}_profiles.pkl', 'wb') as f:
    pickle.dump(self.enrolled_speakers, f)

# 서버 시작 시 로드
with open(f'{scenario}_profiles.pkl', 'rb') as f:
    self.enrolled_speakers = pickle.load(f)
```

---

## 참고 자료

- **pyannote-audio 공식 문서**: https://github.com/pyannote/pyannote-audio
- **Speaker Verification 논문**: "In defence of metric learning for speaker recognition" (Wan et al., 2018)
- **프로젝트 관련 문서**:
  - `diart-server/CLAUDE.md`: 서버 아키텍처
  - `CLAUDE.md`: 전체 시스템 개요
  - `docs/voice-print-research.md`: 벤더 voice enrollment 조사

---

**작성:** Claude Code (claude.ai/code)  
**문의:** CLAUDE.md 파일 또는 GitHub Issues
