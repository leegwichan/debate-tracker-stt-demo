/**
 * AudioWorklet 프로세서: 48kHz → 16kHz 다운샘플링 + Float32 → Int16 변환
 *
 * 브라우저 마이크는 48kHz로 캡처되지만, STT 벤더들은 16kHz를 요구한다.
 * 이 프로세서는 3:1 다운샘플링과 PCM 인코딩을 수행한다.
 */

class AudioProcessor extends AudioWorkletProcessor {
    constructor() {
        super();
        this.sampleBuffer = [];
        this.downsampleRatio = 3; // 48kHz / 16kHz = 3
    }

    process(inputs, outputs, parameters) {
        const input = inputs[0];
        if (!input || !input[0]) {
            return true;
        }

        const samples = input[0]; // Float32Array, -1.0 ~ 1.0

        // 3:1 다운샘플링 (매 3번째 샘플만 취함)
        for (let i = 0; i < samples.length; i += this.downsampleRatio) {
            this.sampleBuffer.push(samples[i]);
        }

        // 버퍼가 충분히 쌓이면 Int16으로 변환 후 전송
        // 128 samples (16kHz 8ms) 단위로 전송
        if (this.sampleBuffer.length >= 128) {
            const downsampled = this.sampleBuffer.splice(0, 128);
            const pcmData = this.float32ToInt16(downsampled);
            this.port.postMessage(pcmData);
        }

        return true;
    }

    /**
     * Float32 (-1.0 ~ 1.0) → Int16 (-32768 ~ 32767) 변환
     */
    float32ToInt16(float32Array) {
        const int16Array = new Int16Array(float32Array.length);
        for (let i = 0; i < float32Array.length; i++) {
            let val = float32Array[i];
            // 클리핑
            if (val > 1.0) val = 1.0;
            if (val < -1.0) val = -1.0;
            // Int16 범위로 변환
            int16Array[i] = val < 0 ? val * 32768 : val * 32767;
        }
        return int16Array.buffer; // ArrayBuffer로 전송
    }
}

registerProcessor('audio-processor', AudioProcessor);
