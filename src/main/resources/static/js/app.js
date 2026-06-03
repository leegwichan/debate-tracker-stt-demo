/**
 * STT Streaming Dashboard — app.js
 *
 * Microphone capture (WebAudio API, PCM 16kHz mono Int16)
 * + dual WebSocket communication (audio send / dashboard receive)
 * + real-time transcript rendering for 4 vendors.
 */

(function () {
    'use strict';

    // ===== DOM References =====
    const sessionIdInput = document.getElementById('sessionId');
    const startBtn       = document.getElementById('startBtn');
    const stopBtn        = document.getElementById('stopBtn');
    const statusEl       = document.getElementById('status');
    const timerEl        = document.getElementById('timer');
    const micModal       = document.getElementById('micModal');
    const micModalClose  = document.getElementById('micModalClose');

    // ===== Constants =====
    const TARGET_SAMPLE_RATE = 16000;
    const VENDORS = ['soniox', 'deepgram', 'azure', 'rtzr-diart'];
    const SPEAKER_COLORS = {
        Speaker_0: 'speaker-0',
        Speaker_1: 'speaker-1',
        Speaker_2: 'speaker-2',
        Speaker_3: 'speaker-3',
        Speaker_4: 'speaker-4',
        Speaker_5: 'speaker-5',
        Speaker_6: 'speaker-6',
        Speaker_7: 'speaker-7',
    };
    const WS_RECONNECT_INTERVAL = 3000;
    const WS_MAX_RECONNECT = 5;

    // ===== State =====
    let audioWs        = null;
    let dashboardWs    = null;
    let audioContext    = null;
    let mediaStream    = null;
    let scriptNode     = null;
    let timerInterval  = null;
    let startTime      = null;
    let dashboardReconnectCount = 0;
    let isRecording    = false;

    // Track user-scroll per panel
    const autoScrollFlags = {};
    VENDORS.forEach(v => { autoScrollFlags[v] = true; });

    // ===== Helpers =====

    function wsUrl(path) {
        const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
        return proto + '//' + location.host + path;
    }

    function setStatus(state) {
        statusEl.className = 'status';
        if (state === 'idle') {
            statusEl.textContent = '대기 중';
            statusEl.classList.add('status-idle');
        } else if (state === 'recording') {
            statusEl.textContent = '녹음 중';
            statusEl.classList.add('status-recording');
        } else if (state === 'done') {
            statusEl.textContent = '완료';
            statusEl.classList.add('status-done');
        }
    }

    function formatTime(seconds) {
        const m = String(Math.floor(seconds / 60)).padStart(2, '0');
        const s = String(Math.floor(seconds % 60)).padStart(2, '0');
        return m + ':' + s;
    }

    function startTimer() {
        startTime = Date.now();
        timerEl.textContent = '00:00';
        timerInterval = setInterval(function () {
            var elapsed = (Date.now() - startTime) / 1000;
            timerEl.textContent = formatTime(elapsed);
        }, 500);
    }

    function stopTimer() {
        if (timerInterval) {
            clearInterval(timerInterval);
            timerInterval = null;
        }
    }

    function getSpeakerClass(speaker) {
        return SPEAKER_COLORS[speaker] || 'speaker-0';
    }

    function getPanel(vendor) {
        var el = document.querySelector('.vendor-panel[data-vendor="' + vendor + '"]');
        return el;
    }

    function getTranscript(vendor) {
        var panel = getPanel(vendor);
        return panel ? panel.querySelector('.transcript') : null;
    }

    function getErrorArea(vendor) {
        var panel = getPanel(vendor);
        return panel ? panel.querySelector('.error-area') : null;
    }

    function showPanelError(vendor, message) {
        var area = getErrorArea(vendor);
        if (area) { area.textContent = message; }
    }

    function clearPanelError(vendor) {
        var area = getErrorArea(vendor);
        if (area) { area.textContent = ''; }
    }

    // ===== Auto-scroll logic =====

    function setupAutoScroll(vendor) {
        var transcript = getTranscript(vendor);
        if (!transcript) return;
        transcript.addEventListener('scroll', function () {
            var atBottom = transcript.scrollHeight - transcript.scrollTop - transcript.clientHeight < 30;
            autoScrollFlags[vendor] = atBottom;
        });
    }

    function scrollToBottom(vendor) {
        if (!autoScrollFlags[vendor]) return;
        var transcript = getTranscript(vendor);
        if (transcript) {
            transcript.scrollTop = transcript.scrollHeight;
        }
    }

    // ===== Vendor Status =====

    function setVendorStatus(vendor, status) {
        var panel = getPanel(vendor);
        if (!panel) return;
        var dot = panel.querySelector('.conn-status');
        dot.className = 'conn-status';
        if (status === 'connected' || status === 'CONNECTED') {
            dot.classList.add('connected');
            dot.title = '연결됨';
        } else if (status === 'error' || status === 'ERROR') {
            dot.classList.add('error');
            dot.title = '에러';
        } else {
            dot.classList.add('disconnected');
            dot.title = '연결 안됨';
        }
    }

    // ===== Transcript Rendering =====

    function createSegmentEl(segment, isPartial) {
        var div = document.createElement('div');
        div.className = 'segment' + (isPartial ? ' partial' : '');

        var ts = document.createElement('span');
        ts.className = 'timestamp';
        var startT = segment.start != null ? segment.start.toFixed(1) : '?';
        var endT   = segment.end   != null ? segment.end.toFixed(1)   : '?';
        ts.textContent = '[' + startT + 's - ' + endT + 's]';

        var sp = document.createElement('span');
        sp.className = 'speaker ' + getSpeakerClass(segment.speaker);
        sp.textContent = segment.speaker || '';

        var tx = document.createElement('span');
        tx.className = 'text';
        tx.textContent = segment.text || '';

        div.appendChild(ts);
        div.appendChild(sp);
        div.appendChild(tx);
        return div;
    }

    function updatePartial(vendor, segment) {
        var transcript = getTranscript(vendor);
        if (!transcript) return;

        var existing = transcript.querySelector('.segment.partial');
        if (existing) {
            existing.querySelector('.timestamp').textContent =
                '[' + (segment.start != null ? segment.start.toFixed(1) : '?') + 's - ' +
                (segment.end != null ? segment.end.toFixed(1) : '?') + 's]';
            existing.querySelector('.speaker').className = 'speaker ' + getSpeakerClass(segment.speaker);
            existing.querySelector('.speaker').textContent = segment.speaker || '';
            existing.querySelector('.text').textContent = segment.text || '';
        } else {
            transcript.appendChild(createSegmentEl(segment, true));
        }
        scrollToBottom(vendor);
    }

    function finalizeSegment(vendor, segment) {
        var transcript = getTranscript(vendor);
        if (!transcript) return;

        // Remove existing partial
        var partial = transcript.querySelector('.segment.partial');
        if (partial) { partial.remove(); }

        transcript.appendChild(createSegmentEl(segment, false));
        scrollToBottom(vendor);
    }

    function clearAllPanels() {
        VENDORS.forEach(function (v) {
            var t = getTranscript(v);
            if (t) { t.innerHTML = ''; }
            clearPanelError(v);
            setVendorStatus(v, 'disconnected');
            autoScrollFlags[v] = true;
        });
    }

    // ===== Audio Capture =====

    function downsample(buffer, fromRate, toRate) {
        if (fromRate === toRate) {
            var out = new Int16Array(buffer.length);
            for (var i = 0; i < buffer.length; i++) {
                out[i] = Math.max(-32768, Math.min(32767, Math.round(buffer[i] * 32767)));
            }
            return out;
        }
        var ratio = fromRate / toRate;
        var newLength = Math.round(buffer.length / ratio);
        var result = new Int16Array(newLength);
        for (var i = 0; i < newLength; i++) {
            var index = Math.round(i * ratio);
            if (index >= buffer.length) index = buffer.length - 1;
            result[i] = Math.max(-32768, Math.min(32767, Math.round(buffer[index] * 32767)));
        }
        return result;
    }

    async function startAudioCapture() {
        try {
            mediaStream = await navigator.mediaDevices.getUserMedia({
                audio: {
                    channelCount: 1,
                    echoCancellation: true,
                    noiseSuppression: true
                }
            });
        } catch (err) {
            console.error('Microphone access denied:', err);
            micModal.classList.remove('hidden');
            throw err;
        }

        audioContext = new AudioContext();
        var nativeSampleRate = audioContext.sampleRate;
        var source = audioContext.createMediaStreamSource(mediaStream);

        // bufferSize 4096 at native rate gives roughly suitable chunks
        scriptNode = audioContext.createScriptProcessor(4096, 1, 1);

        scriptNode.onaudioprocess = function (e) {
            if (!isRecording) return;
            if (!audioWs || audioWs.readyState !== WebSocket.OPEN) return;

            var inputData = e.inputBuffer.getChannelData(0);
            var pcm16 = downsample(inputData, nativeSampleRate, TARGET_SAMPLE_RATE);
            audioWs.send(pcm16.buffer);
        };

        source.connect(scriptNode);
        scriptNode.connect(audioContext.destination);
    }

    function stopAudioCapture() {
        if (scriptNode) {
            scriptNode.disconnect();
            scriptNode = null;
        }
        if (audioContext) {
            audioContext.close();
            audioContext = null;
        }
        if (mediaStream) {
            mediaStream.getTracks().forEach(function (t) { t.stop(); });
            mediaStream = null;
        }
    }

    // ===== WebSocket — Audio =====

    function connectAudioWs() {
        audioWs = new WebSocket(wsUrl('/ws/audio'));
        audioWs.binaryType = 'arraybuffer';

        audioWs.onopen = function () {
            console.log('[AudioWS] connected');
            // Send START command
            var sessionId = sessionIdInput.value.trim() || 'debate_001';
            audioWs.send(JSON.stringify({ type: 'START', session_id: sessionId }));
        };

        audioWs.onclose = function () {
            console.log('[AudioWS] closed');
        };

        audioWs.onerror = function (err) {
            console.error('[AudioWS] error', err);
        };
    }

    function disconnectAudioWs() {
        if (audioWs && audioWs.readyState === WebSocket.OPEN) {
            var sessionId = sessionIdInput.value.trim() || 'debate_001';
            audioWs.send(JSON.stringify({ type: 'STOP', session_id: sessionId }));
            audioWs.close();
        }
        audioWs = null;
    }

    // ===== WebSocket — Dashboard =====

    function connectDashboardWs() {
        // 기존 연결이 열려있으면 닫고 새로 연결 (중복 수신 방지)
        if (dashboardWs && dashboardWs.readyState !== WebSocket.CLOSED) {
            dashboardWs.onclose = null; // 재연결 시도 방지
            dashboardWs.close();
        }
        dashboardWs = new WebSocket(wsUrl('/ws/dashboard'));

        dashboardWs.onopen = function () {
            console.log('[DashboardWS] connected');
            dashboardReconnectCount = 0;
        };

        dashboardWs.onmessage = function (event) {
            try {
                var msg = JSON.parse(event.data);
                handleDashboardMessage(msg);
            } catch (e) {
                console.warn('[DashboardWS] parse error', e);
            }
        };

        dashboardWs.onclose = function () {
            console.log('[DashboardWS] closed');
            attemptDashboardReconnect();
        };

        dashboardWs.onerror = function (err) {
            console.error('[DashboardWS] error', err);
        };
    }

    function attemptDashboardReconnect() {
        if (dashboardReconnectCount >= WS_MAX_RECONNECT) {
            console.warn('[DashboardWS] max reconnect attempts reached');
            return;
        }
        dashboardReconnectCount++;
        console.log('[DashboardWS] reconnecting in ' + WS_RECONNECT_INTERVAL + 'ms (attempt ' + dashboardReconnectCount + ')');
        setTimeout(function () {
            if (!dashboardWs || dashboardWs.readyState === WebSocket.CLOSED) {
                connectDashboardWs();
            }
        }, WS_RECONNECT_INTERVAL);
    }

    function handleDashboardMessage(msg) {
        var vendor = msg.vendor || msg.vendor_name;
        var type   = msg.type;

        switch (type) {
            case 'PARTIAL':
                if (vendor && msg.segment) {
                    updatePartial(vendor, msg.segment);
                }
                break;

            case 'FINAL':
                if (vendor && msg.segment) {
                    finalizeSegment(vendor, msg.segment);
                }
                break;

            case 'VENDOR_STATUS':
                if (vendor) {
                    var status = msg.status || msg.connection_status || 'disconnected';
                    setVendorStatus(vendor, status);
                    if (status === 'error' || status === 'ERROR') {
                        showPanelError(vendor, msg.message || msg.error_message || '연결 오류');
                    } else {
                        clearPanelError(vendor);
                    }
                }
                break;

            case 'SESSION_START':
                clearAllPanels();
                setStatus('recording');
                break;

            case 'SESSION_END':
                setStatus('done');
                break;

            default:
                console.log('[DashboardWS] unknown message type:', type, msg);
        }
    }

    // ===== Session Control =====

    async function handleStart() {
        if (isRecording) return;

        startBtn.disabled  = true;
        stopBtn.disabled   = false;
        sessionIdInput.disabled = true;
        isRecording = true;

        clearAllPanels();
        setStatus('recording');
        startTimer();

        // Connect dashboard WS first, then audio WS + mic capture
        connectDashboardWs();

        try {
            await startAudioCapture();
            connectAudioWs();
        } catch (err) {
            // Mic denied — revert
            handleStop();
        }
    }

    function handleStop() {
        isRecording = false;

        stopTimer();
        stopAudioCapture();
        disconnectAudioWs();

        // Don't close dashboard WS immediately — might still receive final segments
        // It will close or reconnect as needed

        startBtn.disabled  = false;
        stopBtn.disabled   = true;
        sessionIdInput.disabled = false;

        if (statusEl.classList.contains('status-recording')) {
            setStatus('done');
        }
    }

    // ===== Init =====

    function init() {
        startBtn.addEventListener('click', handleStart);
        stopBtn.addEventListener('click', handleStop);
        micModalClose.addEventListener('click', function () {
            micModal.classList.add('hidden');
        });

        VENDORS.forEach(setupAutoScroll);

        setStatus('idle');
    }

    init();
})();
