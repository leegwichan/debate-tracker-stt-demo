#!/bin/bash
# STT 하네스 실행 스크립트

echo "🚀 STT 벤더 비교 하네스 시작..."
echo ""

# API 키 확인
if [ -f .env ]; then
    echo "✅ .env 파일 발견"
    source .env
else
    echo "⚠️  .env 파일 없음 - 환경변수 사용"
fi

# Azure 키 확인 (현재 활성화된 유일한 벤더)
if [ -z "$AZURE_SUBSCRIPTION_KEY" ]; then
    echo "❌ AZURE_SUBSCRIPTION_KEY 환경변수가 설정되지 않았습니다!"
    echo ""
    echo "다음 중 하나를 선택하세요:"
    echo "1. .env 파일 생성: cp .env.example .env (그 후 편집)"
    echo "2. 환경변수 설정: export AZURE_SUBSCRIPTION_KEY='your_key'"
    echo ""
    exit 1
fi

echo "✅ Azure Speech API 키 확인됨"
echo ""
echo "🔧 Gradle 빌드 및 실행..."
echo ""

./gradlew bootRun
