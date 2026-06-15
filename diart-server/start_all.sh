#!/bin/bash
# 5개 독립 voice_print_server 인스턴스 시작 스크립트
# 각 시나리오별로 별도 포트에서 실행

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

# 로그 디렉토리 생성
LOGS_DIR="$SCRIPT_DIR/logs"
mkdir -p "$LOGS_DIR"

# PID 파일 디렉토리
PIDS_DIR="$SCRIPT_DIR/pids"
mkdir -p "$PIDS_DIR"

# HF_TOKEN 체크
if [ -z "$HF_TOKEN" ]; then
    echo "⚠️  경고: HF_TOKEN 환경변수가 설정되지 않았습니다."
    echo "    더미 모드로 실행됩니다. pyannote 모델을 사용하려면:"
    echo "    export HF_TOKEN=hf_xxxxxxxxxxxxx"
    echo ""
fi

# Python 가상환경 체크
if [ ! -d "venv" ]; then
    echo "❌ 오류: venv 디렉토리가 없습니다."
    echo "   먼저 가상환경을 생성하세요:"
    echo "   python -m venv venv"
    echo "   source venv/bin/activate"
    echo "   pip install -r requirements.txt"
    exit 1
fi

# 가상환경 활성화
source venv/bin/activate

echo "🚀 보이스 프린트 서버 5개 인스턴스 시작..."
echo ""

# 시나리오 정의: (포트, 시나리오명)
declare -a SCENARIOS=(
    "7007:azure-voiceprint"
    "7008:clova-voiceprint"
    "7009:deepgram-voiceprint"
    "7010:soniox-voiceprint"
)

# 각 인스턴스 시작
for scenario_config in "${SCENARIOS[@]}"; do
    IFS=':' read -r port scenario <<< "$scenario_config"

    LOG_FILE="$LOGS_DIR/${scenario}.log"
    PID_FILE="$PIDS_DIR/${scenario}.pid"

    echo "▶️  시작: $scenario (포트 $port)"

    # 이미 실행 중인지 체크
    if [ -f "$PID_FILE" ]; then
        OLD_PID=$(cat "$PID_FILE")
        if kill -0 "$OLD_PID" 2>/dev/null; then
            echo "   ⚠️  이미 실행 중 (PID: $OLD_PID)"
            continue
        else
            # PID 파일은 있지만 프로세스가 없음 - 정리
            rm "$PID_FILE"
        fi
    fi

    # 백그라운드로 실행
    nohup python voice_print_server.py \
        --port "$port" \
        --scenario "$scenario" \
        > "$LOG_FILE" 2>&1 &

    SERVER_PID=$!
    echo "$SERVER_PID" > "$PID_FILE"

    echo "   ✅ 시작됨 (PID: $SERVER_PID, 로그: $LOG_FILE)"

    # 잠시 대기 (포트 바인딩 시간 확보)
    sleep 0.5
done

echo ""
echo "✅ 모든 인스턴스 시작 완료!"
echo ""
echo "📊 상태 확인:"
ps aux | grep "voice_print_server.py" | grep -v grep || echo "   실행 중인 프로세스 없음"
echo ""
echo "📝 로그 확인:"
echo "   tail -f $LOGS_DIR/*.log"
echo ""
echo "🛑 중지:"
echo "   ./stop_all.sh"
