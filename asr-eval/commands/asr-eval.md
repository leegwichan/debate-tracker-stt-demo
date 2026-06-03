# ASR 벤더 평가 파이프라인

test_set/ 내 벤더별 전사 JSON 파일을 변환하고, CER/DER/JER/cpWER/cpCER 지표를 측정하여 Report.md로 종합 리포트를 작성한다.

## 실행 흐름

아래 단계를 순서대로 수행한다. 각 단계의 출력을 파싱하여 최종 Report.md에 반영한다.
모든 Python 명령은 `.venv/bin/python`을 직접 사용한다 (venv activate 불필요).

### Step 0: 사전 확인

1. `master.json`을 Read하여 session_id를 확인한다.
2. `groundtruth/` 디렉토리에 5개 정답 파일이 있는지 Glob으로 확인한다:
   - `{session_id}.rttm`, `{session_id}.seglst.json`, `{session_id}.seglst.syl.json`, `{session_id}.ref.txt`, `{session_id}.ref.syl.txt`
3. 없으면 생성:
   ```bash
   .venv/bin/python build_groundtruth.py master.json --outdir ./groundtruth
   ```
4. `test_set/` 내 벤더 JSON 파일 목록을 Glob(`test_set/*.json`)으로 파악한다.
   파일명 패턴: `{prefix}_{vendor}.json` — 마지막 `_` 뒤가 벤더명.

### Step 1: 벤더 파일 변환

```bash
.venv/bin/python convert_vendor.py test_set/*.json --outdir ./vendor_hyp --session-id {session_id}
```

산출물 (벤더당 5개): `{vendor}.rttm`, `{vendor}.seglst.json`, `{vendor}.seglst.syl.json`, `{vendor}.hyp.txt`, `{vendor}.hyp.syl.txt`

### Step 2: CER 평가 (문자 + 음절)

```bash
# 문자 CER
.venv/bin/python evaluate_cer.py --ref groundtruth/{session_id}.ref.txt --hyp vendor_hyp/*.hyp.txt

# 음절 CER
.venv/bin/python evaluate_cer.py --ref groundtruth/{session_id}.ref.syl.txt --hyp vendor_hyp/*.hyp.syl.txt --syllable
```

### Step 3: 다이어리제이션 평가 (DER/JER + pyannote 대시보드)

```bash
.venv/bin/python evaluate_diarization.py --ref groundtruth/{session_id}.rttm --hyp vendor_hyp/*.rttm --collar 0.25 --outdir ./results
```

대시보드 PNG: `results/{session_id}_diarization_dashboard.png`

### Step 4: MeetEval 평가 (cpWER + cpCER)

```bash
# cpCER (음절, 권장)
.venv/bin/python evaluate_meeteval.py --ref groundtruth/{session_id}.seglst.syl.json --hyp vendor_hyp/*.seglst.syl.json --mode syllable

# cpWER (어절)
.venv/bin/python evaluate_meeteval.py --ref groundtruth/{session_id}.seglst.json --hyp vendor_hyp/*.seglst.json --mode word
```

### Step 5: Report.md 작성

모든 평가 출력을 파싱하여 Report.md를 작성한다. 반드시 포함할 섹션:

1. **평가 지표 요약** — 각 지표(CER/DER/JER/cpWER/cpCER) 설명
2. **CER 평가 결과** — 문자 CER + 음절 CER 순위 테이블 (Hits/Sub/Del/Ins 포함)
3. **화자분리 평가 결과** — DER/JER 전체 순위 + 화자별 DER + 대시보드 이미지 `![Dashboard](results/{session_id}_diarization_dashboard.png)`
4. **cpWER/cpCER 평가 결과** — 종합 순위 + 화자별 cpCER + 화자 매핑 테이블
5. **종합 비교** — 전 지표를 한 테이블로 비교, 벤더별 강점/약점
6. **결론** — 용도별 추천 (순수 전사 vs 화자 구분 필요 vs 종합)
7. **부록** — 평가 환경, collar 값, 정규화 방식

## 주의사항

- **session_id 불일치**: 벤더 JSON의 session_id와 master.json이 다를 수 있다. 항상 `--session-id`로 master.json 값을 지정.
- **벤더명**: 파일명의 마지막 `_` 뒤 문자열 (예: `debate_001_azure.json` → `azure`).
- **벤더 수 유동적**: 2개든 10개든 동일한 파이프라인. 테이블 컬럼이 벤더 수에 맞게 동적으로 생성.
- **새 master.json**: 제공되면 먼저 `build_groundtruth.py`로 정답 파일 갱신.
