package com.stt.harness.audio;

/**
 * 순환 버퍼 - 최근 N초의 오디오를 유지한다.
 *
 * 보이스 프린트 등록을 위해 "최근 10초 오디오"를 추출할 때 사용한다.
 * 고정 크기 버퍼를 순환하며 오래된 데이터를 자동으로 덮어쓴다.
 */
public class CircularAudioBuffer {

    private final byte[] buffer;
    private final int capacity;
    private int writePos = 0;
    private int availableBytes = 0;

    /**
     * 순환 버퍼 생성.
     *
     * @param capacity 버퍼 용량 (바이트)
     *                 예: 60초 @ 16kHz 16bit mono = 16000 * 2 * 60 = 1,920,000 bytes
     */
    public CircularAudioBuffer(int capacity) {
        this.capacity = capacity;
        this.buffer = new byte[capacity];
    }

    /**
     * 오디오 데이터를 버퍼에 추가한다.
     * 버퍼가 가득 차면 가장 오래된 데이터부터 덮어쓴다.
     *
     * @param data PCM 오디오 바이트 배열
     */
    public synchronized void write(byte[] data) {
        int remaining = data.length;
        int offset = 0;

        while (remaining > 0) {
            int toWrite = Math.min(remaining, capacity - writePos);
            System.arraycopy(data, offset, buffer, writePos, toWrite);

            writePos = (writePos + toWrite) % capacity;
            offset += toWrite;
            remaining -= toWrite;

            // 사용 가능한 바이트 수 업데이트 (최대 capacity)
            availableBytes = Math.min(availableBytes + toWrite, capacity);
        }
    }

    /**
     * 최근 N바이트를 추출한다.
     * 요청한 바이트 수보다 버퍼에 적게 있으면 가능한 만큼만 반환한다.
     *
     * @param bytes 추출할 바이트 수
     * @return PCM 오디오 바이트 배열 (최근 데이터)
     */
    public synchronized byte[] getRecent(int bytes) {
        int toRead = Math.min(bytes, availableBytes);
        byte[] result = new byte[toRead];

        // 읽기 시작 위치 계산 (writePos로부터 toRead 바이트 이전)
        int readPos = (writePos - toRead + capacity) % capacity;

        // 연속 영역인지 확인
        if (readPos + toRead <= capacity) {
            // 연속 영역: 한 번에 복사
            System.arraycopy(buffer, readPos, result, 0, toRead);
        } else {
            // 래핑된 영역: 두 번에 나눠 복사
            int firstPart = capacity - readPos;
            System.arraycopy(buffer, readPos, result, 0, firstPart);
            System.arraycopy(buffer, 0, result, firstPart, toRead - firstPart);
        }

        return result;
    }

    /**
     * 현재 버퍼에 저장된 바이트 수를 반환한다.
     *
     * @return 사용 가능한 바이트 수
     */
    public synchronized int getAvailableBytes() {
        return availableBytes;
    }

    /**
     * 버퍼를 초기화한다.
     */
    public synchronized void clear() {
        writePos = 0;
        availableBytes = 0;
    }
}
