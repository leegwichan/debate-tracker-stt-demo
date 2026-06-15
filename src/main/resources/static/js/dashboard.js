/**
 * 5-시나리오 대시보드 로직
 *
 * 시나리오:
 * 1. Azure (baseline) - 자체 화자 분리
 * 2. Azure + Voice Print
 * 3. Clova + Voice Print (예정)
 * 4. Deepgram + Voice Print
 * 5. Soniox + Voice Print
 */

// WebSocket 연결
let audioWs = null;
let dashboardWs = null;
let audioContext = null;
let mediaStream = null;
let audioWorkletNode = null;

// 상태 관리
let isRecording = false;
let sessionStartTime = null;
let timerInterval = null;
let enrolledParticipants = [];

// 벤더 목록 (5개 시나리오)
const VENDORS = ['azure', 'azure-voiceprint', 'clova-voiceprint', 'deepgram-voiceprint', 'soniox-voiceprint'];

// DOM 요소
const sessionIdInput = document.getElementById('sessionId');
const startBtn = document.getElementById('startBtn');
const stopBtn = document.getElementById('stopBtn');
const statusSpan = document.getElementById('status');
const timerSpan = document.getElementById('timer');
const enrolledInfo = document.getElementById('enrolledInfo');
const enrolledNames = document.getElementById('enrolledNames');

// 초기화
document.addEventListener('DOMContentLoaded', () => {
    loadEnrolledParticipants();
    connectWebSockets();
    setupEventListeners();
});

function loadEnrolledParticipants() {
    const stored = sessionStorage.getItem('enrolledParticipants');
    if (stored) {
        try {
            enrolledParticipants = JSON.parse(stored);
            enrolledNames.textContent = enrolledParticipants.join(', ');
        } catch (e) {
            console.error('Failed to parse enrolled participants:', e);
            enrolledNames.textContent = '없음';
        }
    } else {
        enrolledNames.textContent = '없음 (등록 페이지에서 먼저 등록하세요)';
    }
}

function setupEventListeners() {
    startBtn.addEventListener('click', startSession);
    stopBtn.addEventListener('click', stopSession);
}

function connectWebSockets() {
    const host = window.location.host;

    // 오디오 WebSocket
    audioWs = new WebSocket(`ws://${host}/ws/audio`);
    audioWs.onopen = () => console.log('[Audio WS] 연결됨');
    audioWs.onerror = (error) => console.error('[Audio WS] 에러:', error);
    audioWs.onclose = () => console.log('[Audio WS] 종료됨');

    // 대시보드 WebSocket
    dashboardWs = new WebSocket(`ws://${host}/ws/dashboard`);
    dashboardWs.onopen = () => {
        console.log('[Dashboard WS] 연결됨');
    };
    dashboardWs.onmessage = (event) => {
        try {
            const message = JSON.parse(event.data);
            handleDashboardMessage(message);
        } catch (e) {
            console.error('[Dashboard WS] 파싱 에러:', e);
        }
    };
    dashboardWs.onerror = (error) => console.error('[Dashboard WS] 에러:', error);
    dashboardWs.onclose = () => console.log('[Dashboard WS] 종료됨');
}

function handleDashboardMessage(message) {
    const { type, vendor } = message;

    switch (type) {
        case 'SESSION_START':
            console.log(`[${vendor}] 세션 시작`);
            updateConnectionStatus(vendor, true);
            break;

        case 'FINAL':
            addTranscript(vendor, message);
            break;

        case 'VENDOR_STATUS':
            if (message.status === 'CONNECTED') {
                updateConnectionStatus(vendor, true);
            } else if (message.status === 'ERROR') {
                showError(vendor, message.message);
            }
            break;

        case 'SESSION_END':
            console.log(`[${vendor}] 세션 종료`);
            updateConnectionStatus(vendor, false);
            break;

        default:
            console.log('[Dashboard WS] 알 수 없는 메시지:', type);
    }
}

function addTranscript(vendor, message) {
    const panel = document.querySelector(`.vendor-panel[data-vendor="${vendor}"]`);
    if (!panel) return;

    const transcript = panel.querySelector('.transcript');

    // segment 객체에서 필드 추출
    const seg = message.segment;
    if (!seg) {
        console.warn('[Dashboard] segment 필드 없음:', message);
        return;
    }

    const { start, end, speaker, text } = seg;

    const segment = document.createElement('div');
    segment.className = 'segment';

    const header = document.createElement('div');
    header.className = 'segment-header';

    const speakerSpan = document.createElement('span');
    speakerSpan.className = 'speaker';
    speakerSpan.textContent = speaker || 'Unknown';

    const timestamp = document.createElement('span');
    timestamp.className = 'timestamp';
    timestamp.textContent = formatTime(start) + ' - ' + formatTime(end);

    header.appendChild(speakerSpan);
    header.appendChild(timestamp);

    const textDiv = document.createElement('div');
    textDiv.className = 'text';
    textDiv.textContent = text || '(empty)';

    segment.appendChild(header);
    segment.appendChild(textDiv);

    transcript.appendChild(segment);
    transcript.scrollTop = transcript.scrollHeight;
}

function updateConnectionStatus(vendor, connected) {
    const panel = document.querySelector(`.vendor-panel[data-vendor="${vendor}"]`);
    if (!panel) return;

    const status = panel.querySelector('.conn-status');
    if (connected) {
        status.classList.add('connected');
        status.title = '연결됨';
    } else {
        status.classList.remove('connected');
        status.title = '연결 안됨';
    }
}

function showError(vendor, errorMessage) {
    const panel = document.querySelector(`.vendor-panel[data-vendor="${vendor}"]`);
    if (!panel) return;

    const errorArea = panel.querySelector('.error-area');
    errorArea.textContent = errorMessage;
    errorArea.classList.add('visible');

    setTimeout(() => {
        errorArea.classList.remove('visible');
    }, 5000);
}

function clearAllTranscripts() {
    VENDORS.forEach(vendor => {
        const panel = document.querySelector(`.vendor-panel[data-vendor="${vendor}"]`);
        if (panel) {
            panel.querySelector('.transcript').innerHTML = '';
            panel.querySelector('.error-area').classList.remove('visible');
        }
    });
}

async function startSession() {
    const sessionId = sessionIdInput.value.trim();
    if (!sessionId) {
        alert('세션 ID를 입력하세요');
        return;
    }

    if (enrolledParticipants.length === 0) {
        const proceed = confirm('등록된 참가자가 없습니다. 계속하시겠습니까?\n(보이스 프린트 시나리오는 동작하지 않습니다)');
        if (!proceed) return;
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
        sendControlMessage('START', { session_id: sessionId });

        // UI 업데이트
        isRecording = true;
        sessionStartTime = Date.now();
        startBtn.disabled = true;
        stopBtn.disabled = false;
        sessionIdInput.disabled = true;
        statusSpan.textContent = '녹음 중';
        statusSpan.className = 'status status-recording';

        clearAllTranscripts();
        startTimer();

        console.log('세션 시작:', sessionId);

    } catch (error) {
        console.error('세션 시작 에러:', error);
        alert('마이크 접근 실패: ' + error.message);
    }
}

function stopSession() {
    if (!isRecording) return;

    const sessionId = sessionIdInput.value.trim();

    // STOP 메시지 전송
    sendControlMessage('STOP', { session_id: sessionId });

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
    sessionStartTime = null;
    startBtn.disabled = false;
    stopBtn.disabled = true;
    sessionIdInput.disabled = false;
    statusSpan.textContent = '대기 중';
    statusSpan.className = 'status status-idle';

    stopTimer();

    console.log('세션 종료:', sessionId);
}

function sendControlMessage(type, data) {
    if (audioWs && audioWs.readyState === WebSocket.OPEN) {
        const message = JSON.stringify({ type, ...data });
        audioWs.send(message);
        console.log('[Audio WS] 전송:', message);
    } else {
        console.error('[Audio WS] 연결 안됨');
    }
}

function startTimer() {
    timerInterval = setInterval(() => {
        if (sessionStartTime) {
            const elapsed = Math.floor((Date.now() - sessionStartTime) / 1000);
            const minutes = Math.floor(elapsed / 60);
            const seconds = elapsed % 60;
            timerSpan.textContent =
                String(minutes).padStart(2, '0') + ':' + String(seconds).padStart(2, '0');
        }
    }, 1000);
}

function stopTimer() {
    if (timerInterval) {
        clearInterval(timerInterval);
        timerInterval = null;
    }
    timerSpan.textContent = '00:00';
}

function formatTime(seconds) {
    const mins = Math.floor(seconds / 60);
    const secs = Math.floor(seconds % 60);
    return String(mins).padStart(2, '0') + ':' + String(secs).padStart(2, '0');
}

// 페이지 언로드 시 세션 정리
window.addEventListener('beforeunload', () => {
    if (isRecording) {
        stopSession();
    }
});
