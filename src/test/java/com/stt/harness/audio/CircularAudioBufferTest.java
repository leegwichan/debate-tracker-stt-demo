package com.stt.harness.audio;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CircularAudioBufferTest {

    @Test
    void testBasicWriteAndRead() {
        // 10초 버퍼 (16kHz, 16bit = 320KB)
        CircularAudioBuffer buffer = new CircularAudioBuffer(16000 * 10 * 2);

        // 1초 데이터 쓰기
        byte[] oneSecond = new byte[16000 * 2];
        for (int i = 0; i < oneSecond.length; i++) {
            oneSecond[i] = (byte) (i % 256);
        }
        buffer.write(oneSecond);

        // 읽기
        byte[] recent = buffer.getRecent(16000 * 2);
        assertEquals(16000 * 2, recent.length);
        assertArrayEquals(oneSecond, recent);
    }

    @Test
    void testCircularOverwrite() {
        // 작은 버퍼 (100 bytes)
        CircularAudioBuffer buffer = new CircularAudioBuffer(100);

        // 50 bytes 쓰기
        byte[] first = new byte[50];
        for (int i = 0; i < 50; i++) {
            first[i] = (byte) i;
        }
        buffer.write(first);

        // 추가 80 bytes 쓰기 (총 130 bytes, 버퍼 100 bytes 초과)
        byte[] second = new byte[80];
        for (int i = 0; i < 80; i++) {
            second[i] = (byte) (i + 50);
        }
        buffer.write(second);

        // 최근 100 bytes 읽기 (가장 오래된 30 bytes는 덮어씌워짐)
        byte[] recent = buffer.getRecent(100);
        assertEquals(100, recent.length);

        // 최근 데이터 검증: 30번째부터 129번째까지
        for (int i = 0; i < 100; i++) {
            assertEquals((byte) (i + 30), recent[i]);
        }
    }

    @Test
    void testGetRecentWithInsufficientData() {
        CircularAudioBuffer buffer = new CircularAudioBuffer(1000);

        // 50 bytes만 쓰기
        byte[] data = new byte[50];
        buffer.write(data);

        // 100 bytes 요청 (50만 있음)
        byte[] recent = buffer.getRecent(100);
        assertEquals(50, recent.length);
    }

    @Test
    void testEmptyBuffer() {
        CircularAudioBuffer buffer = new CircularAudioBuffer(1000);

        // 아무것도 안 쓴 상태에서 읽기
        byte[] recent = buffer.getRecent(100);
        assertEquals(0, recent.length);
    }

    @Test
    void testClear() {
        CircularAudioBuffer buffer = new CircularAudioBuffer(1000);

        byte[] data = new byte[100];
        buffer.write(data);
        assertEquals(100, buffer.getAvailableBytes());

        buffer.clear();
        assertEquals(0, buffer.getAvailableBytes());
    }
}
