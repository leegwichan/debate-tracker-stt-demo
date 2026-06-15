# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with the ASR evaluation pipeline.

## Pipeline Overview

**asr-eval** — Multi-vendor STT transcription evaluation pipeline for Korean debate audio.

**Purpose:** Convert vendor transcription outputs to standardized formats and compute WER, CER, DER, JER, cpWER, and cpCER metrics against ground truth transcriptions.

**Stack:** Python 3.10+, jiwer (WER/CER), pyannote-metrics (DER/JER), meeteval (cpWER/cpCER)

## Quick Start

```bash
cd asr-eval

# Setup (first time only)
python -m venv .venv
source .venv/bin/activate  # Windows: .venv\Scripts\activate
pip install -r requirements.txt

# Full evaluation pipeline
.venv/bin/python build_groundtruth.py master.json --outdir ./groundtruth
.venv/bin/python convert_vendor.py test_set/*.json --outdir ./vendor_hyp --session-id debate_001
.venv/bin/python evaluate_cer.py --ref groundtruth/debate_001.ref.txt --hyp vendor_hyp/*.hyp.txt
.venv/bin/python evaluate_diarization.py --ref groundtruth/debate_001.rttm --hyp vendor_hyp/*.rttm --collar 0.25 --outdir ./results
.venv/bin/python evaluate_meeteval.py --ref groundtruth/debate_001.seglst.json --hyp vendor_hyp/*.seglst.json --mode word
```

## Evaluation Metrics

### Text Accuracy Metrics

| Metric | Full Name | What It Measures | Good Value | Use Case |
|--------|-----------|------------------|------------|----------|
| **CER** | Character Error Rate | Character-level errors (Korean chars) | < 5% | Fine-grained accuracy |
| **WER** | Word Error Rate | Word-level errors (space-separated) | < 10% | Coarse accuracy |
| **cpCER** | Concatenated Minimum-Permutation CER | Multi-speaker CER (optimal assignment) | < 8% | Speaker-agnostic accuracy |
| **cpWER** | Concatenated Minimum-Permutation WER | Multi-speaker WER (optimal assignment) | < 15% | Speaker-agnostic word accuracy |

### Speaker Diarization Metrics

| Metric | Full Name | What It Measures | Good Value | Use Case |
|--------|-----------|------------------|------------|----------|
| **DER** | Diarization Error Rate | Who spoke when (miss + false alarm + confusion) | < 15% | Overall diarization quality |
| **JER** | Jaccard Error Rate | Speaker overlap accuracy | < 20% | Frame-level precision |

**Key Insight:** CER/WER ignore speaker labels (pure transcription accuracy). DER/JER ignore text (pure speaker accuracy). cpCER/cpWER bridge the gap by optimally matching speakers before computing text errors.

## Pipeline Workflow

### Step 0: Prepare Ground Truth

**Input:** `master.json` (manually curated reference transcription)

```json
{
  "session_id": "debate_001",
  "audio_file": "debate_001.wav",
  "duration": 600.0,
  "segments": [
    {"start": 272.0, "end": 281.0, "speaker": "S1_moderator", "text": "..."}
  ]
}
```

**Command:**

```bash
.venv/bin/python build_groundtruth.py master.json --outdir ./groundtruth
```

**Outputs (5 files):**
- `{session_id}.rttm` — Speaker timeline (NIST RTTM format)
- `{session_id}.seglst.json` — Word-segmented JSON for meeteval
- `{session_id}.seglst.syl.json` — Syllable-segmented JSON for meeteval
- `{session_id}.ref.txt` — Plain text reference (character-level)
- `{session_id}.ref.syl.txt` — Syllable-separated text reference

**Why 5 formats?** Different evaluation tools require different input formats. RTTM for pyannote-metrics, SegLST for meeteval, plain text for jiwer.

### Step 1: Convert Vendor Outputs

**Input:** Vendor JSON files from harness `output/` directory (e.g., `debate_001_deepgram.json`)

**Command:**

```bash
.venv/bin/python convert_vendor.py test_set/*.json --outdir ./vendor_hyp --session-id debate_001
```

**What it does:**
1. Parses vendor JSON schema (different per vendor)
2. Normalizes speaker labels (`Guest_1` → `S0`, `Speaker_0` → `S0`)
3. Applies text normalization (lowercase, remove punctuation, whitespace collapse)
4. Generates 5 output formats matching ground truth structure

**Outputs per vendor:**
- `{vendor}.rttm`
- `{vendor}.seglst.json`
- `{vendor}.seglst.syl.json`
- `{vendor}.hyp.txt`
- `{vendor}.hyp.syl.txt`

### Step 2: Evaluate CER (Character Error Rate)

**Command:**

```bash
# Character-level CER
.venv/bin/python evaluate_cer.py --ref groundtruth/debate_001.ref.txt --hyp vendor_hyp/*.hyp.txt

# Syllable-level CER (Korean-specific)
.venv/bin/python evaluate_cer.py --ref groundtruth/debate_001.ref.syl.txt --hyp vendor_hyp/*.hyp.syl.txt --syllable
```

**Output format:**

```
Vendor: deepgram
CER: 3.45%
Hits: 12450
Substitutions: 234
Deletions: 89
Insertions: 67
```

**Korean-specific:** Syllable-level CER is more meaningful for Korean than character-level because Korean syllables are semantic units (e.g., "안녕" = 2 syllables, 4 chars).

### Step 3: Evaluate DER (Diarization Error Rate)

**Command:**

```bash
.venv/bin/python evaluate_diarization.py --ref groundtruth/debate_001.rttm --hyp vendor_hyp/*.rttm --collar 0.25 --outdir ./results
```

**Parameters:**
- `--collar 0.25` — Forgiveness window (250ms). Boundaries within ±250ms are not penalized.
- `--outdir ./results` — Where to save dashboard PNG

**Outputs:**
- Console: DER/JER per vendor + per-speaker breakdown
- `results/{session_id}_diarization_dashboard.png` — Visual timeline comparison

**Dashboard sections:**
- Reference speakers (ground truth)
- Each vendor's speaker predictions
- Confusion matrix (which speakers got mixed up)

### Step 4: Evaluate cpWER/cpCER (Concatenated Minimum-Permutation)

**Command:**

```bash
# Syllable-level cpCER (recommended for Korean)
.venv/bin/python evaluate_meeteval.py --ref groundtruth/debate_001.seglst.syl.json --hyp vendor_hyp/*.seglst.syl.json --mode syllable

# Word-level cpWER
.venv/bin/python evaluate_meeteval.py --ref groundtruth/debate_001.seglst.json --hyp vendor_hyp/*.seglst.json --mode word
```

**What cpCER/cpWER measures:**
- Optimal speaker assignment: If vendor calls speaker "Speaker_0" but ground truth calls them "S1_moderator", the algorithm finds the best mapping.
- Multi-speaker transcription quality: Combined text accuracy + speaker consistency.

**Output format:**

```
Vendor: azure
cpCER: 5.67%
Speaker Mapping: {Speaker_0: S1_moderator, Speaker_1: S2_panelist_A}
Per-Speaker cpCER:
  S1_moderator: 4.23%
  S2_panelist_A: 7.11%
```

### Step 5: Generate Report.md

**Manual task** (can be automated with scripting):

Parse outputs from Steps 2-4 and compile into `Report.md` with:
1. **Metrics Summary** — Table explaining each metric
2. **CER Results** — Ranked by character CER + syllable CER
3. **Diarization Results** — DER/JER rankings + dashboard image embed
4. **cpWER/cpCER Results** — Speaker-aware transcription rankings
5. **Vendor Comparison** — Strengths/weaknesses (e.g., "Deepgram: best CER, weak DER")
6. **Recommendations** — Which vendor for which use case

## File Organization

```
asr-eval/
├── CLAUDE.md                  # This file
├── commands/asr-eval.md       # Detailed workflow documentation
├── requirements.txt           # Python dependencies
├── build_groundtruth.py       # master.json → 5 ground truth formats
├── convert_vendor.py          # Vendor JSON → 5 hypothesis formats
├── evaluate_cer.py            # CER evaluation (jiwer)
├── evaluate_diarization.py    # DER/JER evaluation (pyannote-metrics)
├── evaluate_meeteval.py       # cpWER/cpCER evaluation (meeteval)
├── master.json                # [Input] Curated reference transcription
├── groundtruth/               # [Generated] 5 reference files
│   ├── debate_001.rttm
│   ├── debate_001.seglst.json
│   ├── debate_001.ref.txt
│   └── ...
├── test_set/                  # [Input] Vendor outputs from main harness
│   ├── debate_001_deepgram.json
│   ├── debate_001_azure.json
│   └── ...
├── vendor_hyp/                # [Generated] Normalized vendor hypotheses
│   ├── deepgram.rttm
│   ├── azure.hyp.txt
│   └── ...
└── results/                   # [Generated] Evaluation outputs
    ├── Report.md
    └── debate_001_diarization_dashboard.png
```

## Common Development Tasks

### Adding a New Vendor

1. **Check vendor JSON schema:** Read output from `../output/{session_id}_{vendor}.json`
2. **Update `convert_vendor.py`:** Add parser for new vendor format in `parse_vendor_json()`
3. **Test conversion:**
   ```bash
   .venv/bin/python convert_vendor.py test_set/debate_001_newvendor.json --outdir ./vendor_hyp --session-id debate_001
   ```
4. **Run full pipeline:** New vendor automatically included in all evaluation steps

### Debugging Evaluation Mismatches

**Symptom:** Vendor shows unexpectedly high CER despite good perceived quality.

**Debug steps:**

1. **Check text normalization:**
   ```bash
   cat vendor_hyp/deepgram.hyp.txt
   cat groundtruth/debate_001.ref.txt
   # Should both be lowercase, no punctuation, collapsed whitespace
   ```

2. **Check speaker mapping:**
   ```bash
   .venv/bin/python evaluate_meeteval.py --ref groundtruth/debate_001.seglst.json --hyp vendor_hyp/deepgram.seglst.json --mode word --verbose
   # Shows optimal speaker assignment
   ```

3. **Check RTTM timeline:**
   ```bash
   cat vendor_hyp/deepgram.rttm
   # Format: SPEAKER debate_001 1 272.0 9.0 <NA> <NA> S0 <NA> <NA>
   # Columns: type, session_id, channel, start, duration, ..., speaker_id
   ```

### Tuning Evaluation Parameters

Edit evaluation scripts or pass flags:

- **DER collar:** `--collar 0.5` (more forgiving for boundary errors)
- **Syllable tokenization:** Modify `build_groundtruth.py` line ~45 for Korean syllable splitting rules
- **Text normalization:** Edit `convert_vendor.py` `normalize_text()` function

### Batch Evaluation Across Multiple Sessions

```bash
# Loop over all master.json files
for master in master_*.json; do
    session_id=$(jq -r .session_id "$master")
    .venv/bin/python build_groundtruth.py "$master" --outdir ./groundtruth
    .venv/bin/python convert_vendor.py test_set/${session_id}_*.json --outdir ./vendor_hyp --session-id "$session_id"
    # ... run all evaluation steps
done
```

## Known Issues

### 1. Korean Syllable Tokenization Accuracy

**Issue:** Syllable splitting for Korean may not handle edge cases (foreign words, numbers, mixed scripts).

**Workaround:** Manual review of `.syl.txt` files. Adjust tokenizer in `build_groundtruth.py` if systemic errors found.

### 2. Speaker Label Inconsistency

**Issue:** Vendors use different speaker naming conventions (`Guest_1`, `Speaker_0`, `SPEAKER_00`).

**Fix:** Already normalized in `convert_vendor.py` to `S0`, `S1`, etc. If new vendor has different convention, add mapping.

### 3. Timestamp Misalignment

**Issue:** Vendor timestamps may not align perfectly with ground truth due to processing delays or buffering.

**Impact:** Affects DER more than CER. Use larger `--collar` value to compensate.

### 4. cpCER/cpWER Hangs on Large Files

**Issue:** meeteval's permutation optimization is O(n!). Large number of segments or speakers causes exponential slowdown.

**Workaround:** Split evaluation into smaller time windows or reduce segment granularity.

## Reference Data Included

This folder contains sample evaluation data for `debate_006`:

- `debate_006.ref.txt` — Character-level reference (13.9 KB)
- `debate_006.ref.syl.txt` — Syllable-level reference (16.6 KB)
- `debate_006.rttm` — Speaker timeline (2.2 KB)
- `debate_006.seglst.json` — Word-segmented JSON (18.4 KB)
- `debate_006.seglst.syl.json` — Syllable-segmented JSON (21.2 KB)
- `debate_006_diarization_dashboard.png` — Example dashboard (98 KB)

**Use as template:** When creating new ground truth, refer to these files for correct format.

## Evaluation Best Practices

1. **Always use syllable-level metrics for Korean:** More linguistically meaningful than character-level.
2. **Report both DER and cpCER:** DER shows pure diarization quality, cpCER shows combined quality.
3. **Use 0.25s collar for DER:** Standard in literature, balances strictness vs. forgiveness.
4. **Normalize text consistently:** Lowercase, remove punctuation, collapse whitespace. Do NOT remove spaces (breaks word boundaries).
5. **Manual review top errors:** Sort by error type (substitutions, deletions, insertions) and spot patterns.
6. **Test on multiple sessions:** Single-session evaluation may not generalize. Aim for 5+ diverse debates.

## Related Documentation

- **Project root CLAUDE.md:** Main harness architecture
- **commands/asr-eval.md:** Detailed step-by-step workflow
- **../SETUP_GUIDE.md:** Vendor API setup and cost information
- **../docs/voice-print-research.md:** Speaker enrollment investigation

## Last Updated

2026-06-11 — Initial CLAUDE.md for asr-eval pipeline.
