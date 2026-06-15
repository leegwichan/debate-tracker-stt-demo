#!/bin/bash
# 모든 voice_print_server 인스턴스 중지 스크립트

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PIDS_DIR="$SCRIPT_DIR/pids"

echo "🛑 보이스 프린트 서버 중지 중..."
echo ""

if [ ! -d "$PIDS_DIR" ]; then
    echo "⚠️  PID 디렉토리가 없습니다. 실행 중인 인스턴스가 없는 것으로 보입니다."
    exit 0
fi

STOPPED_COUNT=0
NOT_RUNNING_COUNT=0

# PID 파일 순회
for pid_file in "$PIDS_DIR"/*.pid; do
    if [ ! -f "$pid_file" ]; then
        continue
    fi

    SCENARIO=$(basename "$pid_file" .pid)
    PID=$(cat "$pid_file")

    echo "▶️  중지: $SCENARIO (PID: $PID)"

    # 프로세스 존재 여부 확인
    if kill -0 "$PID" 2>/dev/null; then
        # SIGTERM 전송
        kill "$PID"

        # 종료 대기 (최대 5초)
        for i in {1..50}; do
            if ! kill -0 "$PID" 2>/dev/null; then
                echo "   ✅ 정상 종료됨"
                STOPPED_COUNT=$((STOPPED_COUNT + 1))
                break
            fi
            sleep 0.1
        done

        # 여전히 실행 중이면 SIGKILL
        if kill -0 "$PID" 2>/dev/null; then
            echo "   ⚠️  강제 종료 중..."
            kill -9 "$PID" 2>/dev/null || true
            echo "   ✅ 강제 종료됨"
            STOPPED_COUNT=$((STOPPED_COUNT + 1))
        fi
    else
        echo "   ⚠️  이미 중지됨"
        NOT_RUNNING_COUNT=$((NOT_RUNNING_COUNT + 1))
    fi

    # PID 파일 삭제
    rm "$pid_file"
done

echo ""
echo "✅ 중지 완료!"
echo "   중지됨: $STOPPED_COUNT"
echo "   이미 중지됨: $NOT_RUNNING_COUNT"
echo ""

# 남아있는 프로세스 확인
REMAINING=$(ps aux | grep "voice_print_server.py" | grep -v grep | wc -l)
if [ "$REMAINING" -gt 0 ]; then
    echo "⚠️  경고: 여전히 $REMAINING 개의 voice_print_server 프로세스가 실행 중입니다:"
    ps aux | grep "voice_print_server.py" | grep -v grep
    echo ""
    echo "수동으로 종료하려면:"
    echo "   pkill -f voice_print_server.py"
else
    echo "✅ 모든 voice_print_server 프로세스가 종료되었습니다."
fi
