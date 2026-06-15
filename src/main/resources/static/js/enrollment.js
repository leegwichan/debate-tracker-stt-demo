/**
 * 화자 등록 UI 로직
 *
 * 흐름:
 * 1. 사용자가 이름 입력 → [녹음 시작] 클릭
 * 2. 5-10초 녹음 (CircularAudioBuffer에 자동 저장됨)
 * 3. [다음 참여자] 클릭 → ENROLL 메시지 전송
 * 4. 서버가 최근 오디오로 화자 등록 수행 → 성공/실패 응답
 * 5. 등록 완료 후 다음 참가자 입력 준비
 */

// WebSocket 연결
let audioWs = null;
let audioContext = null;
let mediaStream = null;
let audioWorkletNode = null;

// 상태 관리
let isRecording = false;
let enrolledParticipants = [];
let currentSessionId = `enrollment_${Date.now()}`;

// DOM 요소
const participantNameInput = document.getElementById('participantName');
const startRecordingBtn = document.getElementById('startRecordingBtn');
const stopRecordingBtn = document.getElementById('stopRecordingBtn');
const nextParticipantBtn = document.getElementById('nextParticipantBtn');
const retryBtn = document.getElementById('retryBtn');
const startDebateBtn = document.getElementById('startDebateBtn');
const statusMessage = document.getElementById('statusMessage');
const recordingIndicator = document.getElementById('recordingIndicator');
const enrolledListContainer = document.getElementById('enrolledListContainer');
const enrolledCount = document.getElementById('enrolledCount');

// 초기화
document.addEventListener('DOMContentLoaded', () => {
    connectWebSocket();
    setupEventListeners();
});

function setupEventListeners() {
    startRecordingBtn.addEventListener('click', startRecording);
    stopRecordingBtn.addEventListener('click', stopRecording);
    nextParticipantBtn.addEventListener('click', enrollCurrentParticipant);
    retryBtn.addEventListener('click', retryEnrollment);
    startDebateBtn.addEventListener('click', goToDebate);
}

function connectWebSocket() {
    const wsUrl = `ws://${window.location.host}/ws/audio`;
    audioWs = new WebSocket(wsUrl);

    audioWs.onopen = () => {
        console.log('[WS] 오디오 WebSocket 연결 성공');
        showStatus('WebSocket 연결됨', 'success');
    };

    audioWs.onmessage = (event) => {
        try {
            const message = JSON.parse(event.data);
            handleServerMessage(message);
        } catch (e) {
            console.error('[WS] 메시지 파싱 에러:', e);
        }
    };

    audioWs.onerror = (error) => {
        console.error('[WS] 에러:', error);
        showStatus('WebSocket 연결 에러', 'error');
    };

    audioWs.onclose = () => {
        console.log('[WS] WebSocket 연결 종료');
        showStatus('WebSocket 연결 끊김', 'error');
    };
}

function handleServerMessage(message) {
    console.log('[WS] 서버 메시지:', message);

    switch (message.type) {
        case 'ENROLL_SUCCESS':
            onEnrollmentSuccess(message.name);
            break;
        case 'ENROLL_FAILURE':
            onEnrollmentFailure(message.name, message.reason);
            break;
        case 'ENROLL_MULTI_SPEAKER':
            onMultiSpeakerWarning(message.name, message.speakerCount);
            break;
        default:
            console.log('[WS] 알 수 없는 메시지 타입:', message.type);
    }
}

async function startRecording() {
    const name = participantNameInput.value.trim();
    if (!name) {
        showStatus('참가자 이름을 입력해주세요', 'error');
        return;
    }

    try {
        // 마이크 권한 요청
        mediaStream = await navigator.mediaDevices.getUserMedia({
            audio: {
                channelCount: 1,
                sampleRate: 48000,
                echoCancellation: true,
                noiseSuppression: true,
                autoGainControl: true
            }
        });

        // AudioContext 생성 (48kHz)
        audioContext = new AudioContext({ sampleRate: 48000 });
        const source = audioContext.createMediaStreamSource(mediaStream);

        // AudioWorklet으로 16kHz 다운샘플링
        await audioContext.audioWorklet.addModule('js/audio-processor.js');
        audioWorkletNode = new AudioWorkletNode(audioContext, 'audio-processor');

        audioWorkletNode.port.onmessage = (event) => {
            if (audioWs && audioWs.readyState === WebSocket.OPEN) {
                audioWs.send(event.data); // PCM 16kHz 전송
            }
        };

        source.connect(audioWorkletNode);
        audioWorkletNode.connect(audioContext.destination);

        // START 메시지 전송
        sendControlMessage('START', { session_id: currentSessionId });

        // UI 업데이트
        isRecording = true;
        recordingIndicator.classList.add('active');
        startRecordingBtn.disabled = true;
        stopRecordingBtn.disabled = false;
        nextParticipantBtn.disabled = false;
        participantNameInput.disabled = true;

        showStatus(`${name}님의 목소리를 녹음 중입니다. 자기소개를 말씀해주세요 (5-10초)`, 'info');

    } catch (error) {
        console.error('[Audio] 마이크 접근 에러:', error);
        showStatus('마이크 접근 실패: ' + error.message, 'error');
    }
}

function stopRecording() {
    if (!isRecording) return;

    // 오디오 스트림 정지
    if (mediaStream) {
        mediaStream.getTracks().forEach(track => track.stop());
        mediaStream = null;
    }

    if (audioWorkletNode) {
        audioWorkletNode.disconnect();
        audioWorkletNode = null;
    }

    if (audioContext) {
        audioContext.close();
        audioContext = null;
    }

    // UI 업데이트
    isRecording = false;
    recordingIndicator.classList.remove('active');
    stopRecordingBtn.disabled = true;

    showStatus('녹음이 중지되었습니다. [다음 참여자] 버튼을 눌러 등록하세요.', 'info');
}

function enrollCurrentParticipant() {
    const name = participantNameInput.value.trim();
    if (!name) {
        showStatus('참가자 이름을 입력해주세요', 'error');
        return;
    }

    // 녹음 중이면 먼저 중지
    if (isRecording) {
        stopRecording();
    }

    // ENROLL 메시지 전송
    sendControlMessage('ENROLL', {
        session_id: currentSessionId,
        name: name,
        duration_sec: 10  // 최근 10초 오디오 사용
    });

    // UI 업데이트
    nextParticipantBtn.disabled = true;
    showStatus(`${name}님 등록 중...`, 'info');
}

function onEnrollmentSuccess(name) {
    // 등록 성공
    enrolledParticipants.push(name);
    updateEnrolledList();

    showStatus(`✅ ${name}님이 성공적으로 등록되었습니다!`, 'success');

    // 다음 참가자 입력 준비
    setTimeout(() => {
        resetForNextParticipant();
    }, 1500);
}

function onEnrollmentFailure(name, reason) {
    // 등록 실패
    showStatus(`❌ ${name}님 등록 실패: ${reason}`, 'error');

    // 재시도 버튼 표시
    retryBtn.style.display = 'inline-block';
    nextParticipantBtn.disabled = true;
}

function onMultiSpeakerWarning(name, speakerCount) {
    // 다중 화자 경고
    showStatus(
        `⚠️ 경고: ${speakerCount}명의 화자가 감지되었습니다. ` +
        `한 사람만 말하도록 해주세요. 재시도하시겠습니까?`,
        'warning'
    );

    // 재시도 버튼 표시
    retryBtn.style.display = 'inline-block';
    nextParticipantBtn.disabled = true;
}

function retryEnrollment() {
    // 재시도: 녹음 재시작
    retryBtn.style.display = 'none';
    startRecordingBtn.disabled = false;
    nextParticipantBtn.disabled = true;
    participantNameInput.disabled = false;
    showStatus('재시도: 녹음을 다시 시작하세요', 'info');
}

function resetForNextParticipant() {
    // 다음 참가자 입력 준비
    participantNameInput.value = '';
    participantNameInput.disabled = false;
    startRecordingBtn.disabled = false;
    stopRecordingBtn.disabled = true;
    nextParticipantBtn.disabled = true;
    retryBtn.style.display = 'none';
    statusMessage.className = 'status-message';
    statusMessage.style.display = 'none';

    // 참가자 수에 따라 토론 시작 버튼 활성화
    if (enrolledParticipants.length >= 2) {
        startDebateBtn.disabled = false;
    }
}

function updateEnrolledList() {
    enrolledCount.textContent = enrolledParticipants.length;

    if (enrolledParticipants.length === 0) {
        enrolledListContainer.innerHTML = '<p style="color: #888; font-style: italic;">아직 등록된 참가자가 없습니다.</p>';
    } else {
        enrolledListContainer.innerHTML = enrolledParticipants.map((name, index) => `
            <div class="enrolled-item">
                <span class="name">${index + 1}. ${name}</span>
                <span class="badge">등록 완료</span>
            </div>
        `).join('');
    }
}

function goToDebate() {
    if (enrolledParticipants.length < 2) {
        showStatus('최소 2명 이상의 참가자를 등록해야 합니다', 'error');
        return;
    }

    // STOP 메시지 전송 (등록 세션 종료)
    sendControlMessage('STOP', { session_id: currentSessionId });

    // 등록된 참가자 정보를 세션 스토리지에 저장
    sessionStorage.setItem('enrolledParticipants', JSON.stringify(enrolledParticipants));
    sessionStorage.setItem('enrollmentSessionId', currentSessionId);

    // 대시보드로 이동
    setTimeout(() => {
        window.location.href = 'dashboard.html';
    }, 500);
}

function sendControlMessage(type, data) {
    if (audioWs && audioWs.readyState === WebSocket.OPEN) {
        const message = JSON.stringify({ type, ...data });
        audioWs.send(message);
        console.log('[WS] 전송:', message);
    } else {
        console.error('[WS] WebSocket 연결 안됨');
        showStatus('WebSocket 연결이 끊어졌습니다', 'error');
    }
}

function showStatus(message, type) {
    statusMessage.textContent = message;
    statusMessage.className = `status-message ${type}`;
}
