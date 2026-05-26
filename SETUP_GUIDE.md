# STT 벤더 비교 하네스 — 설정 가이드

## 목차

1. [필요한 환경](#1-필요한-환경)
2. [벤더별 API 키 발급](#2-벤더별-api-키-발급)
3. [환경변수 설정](#3-환경변수-설정)
4. [application.yml 설정](#4-applicationyml-설정)
5. [실행 전 체크리스트](#5-실행-전-체크리스트)
6. [벤더별 한국어 지원 현황](#6-벤더별-한국어-지원-현황)
7. [비용 참고](#7-비용-참고)

---

## 1. 필요한 환경

| 항목 | 요구사항 |
|------|---------|
| Java | 21 이상 |
| Gradle | 8.x (Wrapper 포함) |
| 브라우저 | Chrome/Edge 권장 (WebAudio API + 마이크 권한) |
| 네트워크 | 4개 벤더 WebSocket 동시 연결 (outbound WSS 443 허용) |
| OS | macOS / Linux / Windows (Azure SDK는 네이티브 라이브러리 포함) |

---

## 2. 벤더별 API 키 발급

### 2-1. Deepgram

**환경변수:** `DEEPGRAM_API_KEY`

1. https://console.deepgram.com 접속
2. 회원가입 (GitHub/Google 로그인 가능)
3. 좌측 메뉴 **API Keys** 클릭
4. **Create a New API Key** 클릭
   - **Tag**: `stt-harness` (식별용)
   - **Permissions**: `Member` (전사 API 사용 가능)
   - **Expiration**: 필요에 따라 설정
5. 생성된 키를 복사 (한 번만 표시됨)

**무료 크레딧:** 신규 가입 시 $200 무료 크레딧 제공 (유효기간 있음)

**한국어 확인:** Deepgram Nova-3는 한국어(`ko`)를 공식 지원한다. 별도 설정 불필요.

---

### 2-2. Soniox

**환경변수:** `SONIOX_API_KEY`

1. https://soniox.com 접속
2. **Get Started** 또는 **Sign Up** 클릭
3. 회원가입 완료
4. 대시보드에서 **API Keys** 섹션으로 이동
5. **Create API Key** 클릭
6. 생성된 키를 복사

**무료 크레딧:** 신규 가입 시 무료 사용량 제공 (벤더 정책에 따라 변동)

**한국어 확인:** Soniox는 한국어 전용 모델(`soniox_ko`)을 제공한다. application.yml에서 `model: soniox_ko`로 설정되어 있다.

---

### 2-3. Azure AI Speech

**환경변수:** `AZURE_SPEECH_KEY`, `AZURE_SPEECH_REGION`

Azure는 다른 벤더와 달리 리소스 생성 과정이 필요하다:

1. https://portal.azure.com 접속 및 로그인
2. **리소스 만들기** 검색 → **Speech** 또는 **음성** 선택
3. Speech 리소스 생성:
   - **구독**: 사용할 Azure 구독 선택
   - **리소스 그룹**: 기존 것 선택 또는 새로 생성
   - **리전**: `Korea Central` (한국 중부) 권장
     - 한국 중부 리전이 한국어 모델 접근성과 레이턴시 모두 최적
     - 리전 코드: `koreacentral`
   - **이름**: `stt-harness-speech` (식별용)
   - **가격 계층**: `Free (F0)` 또는 `Standard (S0)`
4. 리소스 생성 완료 후 **키 및 엔드포인트** 메뉴 클릭
5. **키 1** 또는 **키 2** 복사 → `AZURE_SPEECH_KEY`
6. **위치/지역** 확인 → `AZURE_SPEECH_REGION` (예: `koreacentral`)

**무료 계층 (F0):**
- 월 5시간 무료 전사
- 동시 요청 1개 제한
- 테스트 용도에 충분하지만, 4개 벤더 동시 실행 시 S0 권장

**Standard 계층 (S0):**
- 종량제 과금
- 동시 요청 제한 없음

**한국어 확인:** Azure Speech는 `ko-KR` 로케일을 공식 지원한다. `ConversationTranscriber`에서 화자분리도 한국어에서 동작한다.

---

### 2-4. AssemblyAI (비활성화됨)

> **참고:** AssemblyAI는 한국어 스트리밍 화자분리를 지원하지 않아 비활성화되었다. `application.yml`에서 `enabled: false`로 설정되어 있다.

---

### 2-5. RTZR (리턴제로) — RTZR + diart 어댑터

**환경변수:** `RTZR_CLIENT_ID`, `RTZR_CLIENT_SECRET`

이 어댑터는 RTZR STT + diart(pyannote) 화자분리를 병렬로 실행하고 타임스탬프 기반으로 병합한다.

#### RTZR API 키 발급

1. https://developers.rtzr.ai 접속
2. **회원가입** 또는 **로그인**
3. 로그인 후 **내 애플리케이션** 또는 **My Applications** 메뉴 진입
4. **새 애플리케이션 등록** 클릭
   - **앱 이름**: `stt-harness` (식별용)
   - **사용 API**: `STT (Speech-to-Text)` 선택
5. 생성된 **Client ID**와 **Client Secret**을 복사
   - Client ID → `RTZR_CLIENT_ID`
   - Client Secret → `RTZR_CLIENT_SECRET`

**무료 크레딧:** 신규 가입 시 무료 사용량 제공 (벤더 정책에 따라 변동)

**한국어 확인:** RTZR은 한국 기업(리턴제로)으로, 한국어가 기본 지원 언어이다. 별도 언어 설정 불필요.

**API 문서:** https://developers.rtzr.ai/docs/stt-streaming/websocket/

#### diart (화자분리 사이드카) 설정

diart는 pyannote.audio 모델을 실시간으로 실행하는 Python 서버이다. RTZR이 전사한 텍스트에 화자 레이블을 붙여준다.

1. **Hugging Face 토큰 발급** (pyannote 모델 접근용)
   - https://huggingface.co/pyannote/speaker-diarization-3.1 에서 모델 사용 동의 클릭
   - https://huggingface.co/settings/tokens 에서 토큰 발급
   - 환경변수 설정: `export HF_TOKEN=hf_xxxxx`

2. **diart 서버 설치 및 실행**
   ```bash
   cd diart-server
   python -m venv venv
   source venv/bin/activate
   pip install -r requirements.txt
   python serve.py --port 7007
   ```

3. **diart 없이 실행하기**
   - diart 서버를 띄우지 않아도 RTZR STT는 정상 동작한다
   - 이 경우 모든 세그먼트에 `Speaker_0`이 할당된다 (화자분리 없음)

---

## 3. 환경변수 설정

### 방법 1: .env 파일 (권장)

프로젝트 루트에 `.env` 파일을 생성한다. **이 파일은 .gitignore에 반드시 추가할 것.**

```bash
# .env
DEEPGRAM_API_KEY=your_deepgram_api_key_here
SONIOX_API_KEY=your_soniox_api_key_here
AZURE_SPEECH_KEY=your_azure_speech_key_here
AZURE_SPEECH_REGION=koreacentral
RTZR_CLIENT_ID=your_rtzr_client_id_here
RTZR_CLIENT_SECRET=your_rtzr_client_secret_here
```

### 방법 2: 셸 환경변수 직접 설정

```bash
export DEEPGRAM_API_KEY="your_deepgram_api_key_here"
export SONIOX_API_KEY="your_soniox_api_key_here"
export AZURE_SPEECH_KEY="your_azure_speech_key_here"
export AZURE_SPEECH_REGION="koreacentral"
export RTZR_CLIENT_ID="your_rtzr_client_id_here"
export RTZR_CLIENT_SECRET="your_rtzr_client_secret_here"
```

### 방법 3: Gradle 실행 시 직접 전달

```bash
DEEPGRAM_API_KEY=xxx SONIOX_API_KEY=xxx AZURE_SPEECH_KEY=xxx AZURE_SPEECH_REGION=koreacentral RTZR_CLIENT_ID=xxx RTZR_CLIENT_SECRET=xxx ./gradlew bootRun
```

---

## 4. application.yml 설정

### 필수 입력값

| 항목 | 환경변수 | 기본값 | 설명 |
|------|---------|--------|------|
| Deepgram API Key | `DEEPGRAM_API_KEY` | - | Deepgram 콘솔에서 발급 |
| Soniox API Key | `SONIOX_API_KEY` | - | Soniox 대시보드에서 발급 |
| Azure Speech Key | `AZURE_SPEECH_KEY` | - | Azure Portal에서 발급 |
| Azure Speech Region | `AZURE_SPEECH_REGION` | `koreacentral` | 리소스 생성 리전 |
| RTZR Client ID | `RTZR_CLIENT_ID` | - | RTZR 개발자 포털에서 발급 |
| RTZR Client Secret | `RTZR_CLIENT_SECRET` | - | RTZR 개발자 포털에서 발급 |

### 선택적 설정

| 항목 | application.yml 경로 | 기본값 | 설명 |
|------|---------------------|--------|------|
| 서버 포트 | `server.port` | `8080` | 대시보드 접속 포트 |
| 출력 디렉토리 | `stt.output.directory` | `output` | 벤더별 JSON 저장 경로 |
| 벤더 개별 비활성화 | `stt.vendors.{vendor}.enabled` | `true` | 특정 벤더만 끄고 테스트 가능 |

### 부분 벤더만 실행하기

API 키가 없는 벤더는 자동으로 비활성화된다. 또는 명시적으로 끌 수 있다:

```yaml
stt:
  vendors:
    assemblyai:
      enabled: false  # 이 벤더를 비활성화
```

---

## 5. 실행 전 체크리스트

```
[ ] Java 21 설치됨 (java -version)
[ ] 4개 벤더(Soniox, Deepgram, Azure, RTZR) 중 최소 1개 API 키 준비됨
[ ] 환경변수 설정됨 (.env 또는 export)
[ ] 마이크 사용 가능한 환경 (브라우저에서 마이크 권한 허용)
[ ] 아웃바운드 WSS(443) 연결 가능 (방화벽/프록시 확인)
[ ] Azure 사용 시: Korea Central 리전에 Speech 리소스 생성됨
```

### 빌드 및 실행

```bash
# 빌드
./gradlew build

# 실행
./gradlew bootRun

# 브라우저에서 접속
open http://localhost:8080
```

---

## 6. 벤더별 한국어 지원 현황

| 벤더 | 한국어 모델 | 실시간 지원 | 화자분리 + 한국어 | 비고 |
|------|-----------|-----------|----------------|------|
| **Deepgram Nova-3** | `language=ko` (공식) | WebSocket | 지원 (자동 감지) | 한국어 정확도 높음, `smart_format` 한국어 지원 |
| **Soniox** | `soniox_ko` (전용 모델) | WebSocket | 지원 (`min/max_speakers` 설정) | 한국어 전용 모델 존재 |
| **Azure AI Speech** | `ko-KR` (공식) | SDK (PushStream) | 지원 (`ConversationTranscriber`) | `koreacentral` 리전 최적, 가장 안정적 |
| **RTZR (리턴제로)** | 기본 한국어 | WebSocket | diart로 별도 처리 | 한국어 기본 지원, 화자분리는 pyannote/diart 병렬 |

---

## 7. 비용 참고

10분 오디오 기준 대략적 비용 (4개 벤더 동시 실행):

| 벤더 | 과금 단위 | 10분 예상 비용 | 무료 크레딧 |
|------|----------|---------------|-----------|
| Deepgram | 분당 과금 | ~$0.05 | 신규 $200 |
| Soniox | 분당 과금 | 정책 확인 필요 | 신규 무료 사용량 |
| Azure (S0) | 시간당 과금 | ~$0.017 | F0 월 5시간 무료 |
| RTZR | 분당 과금 | 정책 확인 필요 | 신규 무료 사용량 |
| diart (로컬) | 무료 | $0 | 로컬 GPU/CPU 실행 |

> 실제 비용은 각 벤더의 최신 가격 정책을 확인하라. 위 수치는 2025년 기준 참고용이다.
> 
> **테스트 팁:** 처음에는 1개 벤더만 `enabled: true`로 설정하여 테스트하고, 확인 후 나머지를 켜는 것이 비용 절약에 유리하다.
