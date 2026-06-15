package com.stt.harness.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.stt.harness.audio.AudioStreamDistributor;
import com.stt.harness.model.TranscriptionSegment;
import com.stt.harness.model.TranscriptionSession;
import com.stt.harness.model.WebSocketMessage;
import com.stt.harness.vendor.VendorAdapter;
import com.stt.harness.websocket.DashboardWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 세션 생성/종료, 벤더별 결과 수집, JSON 출력을 관리한다.
 * 세션 시작/종료 제어 로직을 통합하여 AudioWebSocketHandler와 DashboardWebSocketHandler 양쪽에서 호출 가능.
 */
@Component
public class SessionManager {

    private static final Logger log = LoggerFactory.getLogger(SessionManager.class);

    @Value("${stt.output.directory:output}")
    private String outputDirectory;

    /** sessionId -> (vendorName -> segments) */
    private final Map<String, Map<String, List<TranscriptionSegment>>> sessionData = new ConcurrentHashMap<>();

    /** sessionId -> 세션 시작 시각 */
    private final Map<String, Instant> sessionStartTimes = new ConcurrentHashMap<>();

    /** sessionId -> 수신 순서대로 버퍼링된 raw 세그먼트 목록 */
    private final Map<String, List<RawSegmentEntry>> rawSegmentBuffer = new ConcurrentHashMap<>();

    /** 현재 활성 세션 ID (단일 세션 모드) */
    private volatile String activeSessionId;

    /** raw 세그먼트 버퍼 엔트리: 수신 시각, 벤더명, 세그먼트 */
    private record RawSegmentEntry(Instant receivedAt, String vendorName, TranscriptionSegment segment) {}

    private final ObjectMapper objectMapper;

    public SessionManager() {
        this.objectMapper = new ObjectMapper();
        this.objectMapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        this.objectMapper.enable(SerializationFeature.INDENT_OUTPUT);
    }

    /**
     * 새 세션을 생성한다.
     *
     * @param sessionId 세션 식별자
     */
    public void createSession(String sessionId) {
        sessionData.put(sessionId, new ConcurrentHashMap<>());
        sessionStartTimes.put(sessionId, Instant.now());
        rawSegmentBuffer.put(sessionId, new CopyOnWriteArrayList<>());
        activeSessionId = sessionId;
        log.info("Session created: {}", sessionId);
    }

    /**
     * 세션을 시작한다. 세션 생성, 벤더 스트리밍 시작, distributor에 어댑터 등록,
     * 대시보드에 SESSION_START 및 벤더 상태 알림을 통합 처리한다.
     *
     * @param sessionId 세션 식별자
     * @param adapters  사용할 벤더 어댑터 목록
     * @param distributor 오디오 분배기
     * @param dashboard 대시보드 핸들러
     */
    public void startSession(String sessionId, List<VendorAdapter> adapters,
                             AudioStreamDistributor distributor, DashboardWebSocketHandler dashboard) {
        createSession(sessionId);

        // enrollment 세션 체크: enrollment_ 접두사로 시작하는 세션은 STT 벤더 연결 안 함
        boolean isEnrollmentSession = sessionId.startsWith("enrollment_");

        if (isEnrollmentSession) {
            log.info("Enrollment session detected: {} - registering VoicePrint adapters only", sessionId);
            // enrollment는 VoicePrintAdapterBase만 등록 (STT는 시작하지 않음)
            // 단순히 distributor에 등록만 해서 AudioStreamDistributor.enrollSpeaker()에서 찾을 수 있게 함
            for (VendorAdapter adapter : adapters) {
                if (adapter instanceof com.stt.harness.vendor.voiceprint.VoicePrintAdapterBase) {
                    distributor.register(adapter);
                    log.info("Registered VoicePrint adapter for enrollment: {}", adapter.getVendorName());
                }
            }
            return;
        }

        // 대시보드에 세션 시작 알림
        dashboard.broadcast(WebSocketMessage.ofSession(sessionId, WebSocketMessage.TYPE_SESSION_START));

        // 각 벤더 어댑터 시작 및 distributor에 등록
        for (VendorAdapter adapter : adapters) {
            try {
                adapter.startStreaming(sessionId, segment -> {
                    // 벤더로부터 세그먼트 수신 시 세션에 추가하고 대시보드에 브로드캐스트
                    addSegment(sessionId, adapter.getVendorName(), segment);
                    dashboard.broadcast(WebSocketMessage.ofSegment(
                            adapter.getVendorName(), sessionId, WebSocketMessage.TYPE_FINAL, segment));
                });
                distributor.register(adapter);
                // 벤더 연결 성공 알림
                dashboard.broadcast(WebSocketMessage.ofVendorStatus(
                        adapter.getVendorName(), sessionId, "connected"));
                log.info("Vendor {} started streaming for session {}", adapter.getVendorName(), sessionId);
            } catch (Exception e) {
                log.error("Failed to start vendor {}: {}", adapter.getVendorName(), e.getMessage(), e);
                // 벤더 연결 실패 알림 (나머지 벤더는 계속 진행)
                dashboard.broadcast(WebSocketMessage.ofVendorStatus(
                        adapter.getVendorName(), sessionId, "error: " + e.getMessage()));
            }
        }
    }

    /**
     * 세션을 종료한다. 벤더 스트리밍 중지, JSON 출력, distributor 정리,
     * 대시보드에 SESSION_END 알림을 통합 처리한다.
     *
     * @param sessionId   세션 식별자
     * @param adapters    사용 중인 벤더 어댑터 목록
     * @param distributor 오디오 분배기
     * @param dashboard   대시보드 핸들러
     */
    public void stopSession(String sessionId, List<VendorAdapter> adapters,
                            AudioStreamDistributor distributor, DashboardWebSocketHandler dashboard) {
        // 모든 벤더 스트리밍 중지
        for (VendorAdapter adapter : adapters) {
            try {
                adapter.stopStreaming();
                log.info("Vendor {} stopped streaming for session {}", adapter.getVendorName(), sessionId);
            } catch (Exception e) {
                log.error("Failed to stop vendor {}: {}", adapter.getVendorName(), e.getMessage(), e);
            }
        }

        // 오디오 데이터를 PCM 파일로 저장
        saveAudioCapture(sessionId, distributor);

        // distributor 정리
        distributor.clear();

        // 세션 결과 파일 출력
        finalizeSession(sessionId);

        // 대시보드에 세션 종료 알림
        dashboard.broadcast(WebSocketMessage.ofSession(sessionId, WebSocketMessage.TYPE_SESSION_END));

        activeSessionId = null;
    }

    /**
     * 벤더의 전사 세그먼트를 세션에 추가한다.
     *
     * @param sessionId  세션 식별자
     * @param vendorName 벤더 이름
     * @param segment    전사 세그먼트
     */
    public void addSegment(String sessionId, String vendorName, TranscriptionSegment segment) {
        sessionData.computeIfAbsent(sessionId, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(vendorName, k -> new CopyOnWriteArrayList<>())
                .add(segment);

        // raw 버퍼에 수신 순서대로 기록
        rawSegmentBuffer.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>())
                .add(new RawSegmentEntry(Instant.now(), vendorName, segment));
    }

    /**
     * 세션을 종료하고 벤더별 JSON 파일을 출력한다.
     * TranscriptionSession 객체를 직접 직렬화하여 지정된 JSON 형식으로 출력.
     *
     * @param sessionId 세션 식별자
     */
    public void finalizeSession(String sessionId) {
        Map<String, List<TranscriptionSegment>> vendorSegments = sessionData.get(sessionId);
        if (vendorSegments == null) {
            log.warn("Session not found: {}", sessionId);
            return;
        }

        // 실제 녹음 시간 계산 (세션 시작부터 현재까지)
        Instant startTime = sessionStartTimes.get(sessionId);
        double realDuration = 0.0;
        if (startTime != null) {
            realDuration = java.time.Duration.between(startTime, Instant.now()).toMillis() / 1000.0;
        }

        Path outputDir = Path.of(outputDirectory);
        try {
            Files.createDirectories(outputDir);

            String audioFile = sessionId + ".wav";

            for (Map.Entry<String, List<TranscriptionSegment>> entry : vendorSegments.entrySet()) {
                String vendorName = entry.getKey();
                List<TranscriptionSegment> segments = entry.getValue().stream()
                        .sorted(Comparator.comparingDouble(TranscriptionSegment::start))
                        .toList();

                // segments의 마지막 end 값으로 duration 계산, 없으면 실제 경과 시간 사용
                double duration = segments.isEmpty()
                        ? realDuration
                        : segments.stream().mapToDouble(TranscriptionSegment::end).max().orElse(realDuration);

                TranscriptionSession session = new TranscriptionSession(
                        sessionId, audioFile, duration, segments
                );

                Path outputFile = outputDir.resolve(sessionId + "_" + vendorName + ".json");
                objectMapper.writeValue(outputFile.toFile(), session);
                log.info("Written result file: {}", outputFile);
            }
        } catch (IOException e) {
            log.error("Failed to write session results for: {}", sessionId, e);
        }

        // raw.md 출력 (수신 순서 그대로)
        writeRawMarkdown(sessionId, outputDir, startTime);

        sessionData.remove(sessionId);
        sessionStartTimes.remove(sessionId);
        rawSegmentBuffer.remove(sessionId);
        log.info("Session finalized: {}", sessionId);
    }

    /**
     * 세션 동안 축적된 오디오 데이터를 PCM 파일로 저장한다.
     * 포맷: PCM 16-bit LE, 16kHz, mono
     */
    private void saveAudioCapture(String sessionId, AudioStreamDistributor distributor) {
        byte[] audioData = distributor.drainAudioBuffer();
        if (audioData.length == 0) {
            log.warn("No audio data captured for session: {}", sessionId);
            return;
        }

        Path outputDir = Path.of(outputDirectory);
        try {
            Files.createDirectories(outputDir);
            Path pcmFile = outputDir.resolve(sessionId + "_test-audio.pcm");
            Files.write(pcmFile, audioData);
            log.info("Audio capture saved: {} ({} bytes, ~{}s)",
                    pcmFile, audioData.length,
                    String.format("%.1f", audioData.length / (16000.0 * 2)));
        } catch (IOException e) {
            log.error("Failed to save audio capture for session {}: {}", sessionId, e.getMessage(), e);
        }
    }

    /**
     * raw 세그먼트 버퍼를 수신 순서대로 Markdown 파일로 출력한다.
     * 벤더별로 그룹핑하되, 각 세그먼트의 수신 시각(세션 시작 기준 offset)과 원본 값을 그대로 기록한다.
     */
    private void writeRawMarkdown(String sessionId, Path outputDir, Instant sessionStart) {
        List<RawSegmentEntry> entries = rawSegmentBuffer.get(sessionId);
        if (entries == null || entries.isEmpty()) {
            return;
        }

        DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
                .withZone(ZoneId.systemDefault());

        StringBuilder md = new StringBuilder();
        md.append("# Raw Segments — Session: ").append(sessionId).append("\n\n");
        md.append("> 세그먼트가 서버에 도착한 순서 그대로 기록. 정렬/병합 없음.\n\n");

        if (sessionStart != null) {
            md.append("- **세션 시작**: ").append(timeFmt.format(sessionStart)).append("\n");
            md.append("- **세션 종료**: ").append(timeFmt.format(Instant.now())).append("\n");
            long durationMs = java.time.Duration.between(sessionStart, Instant.now()).toMillis();
            md.append("- **총 시간**: ").append(String.format("%.1f", durationMs / 1000.0)).append("s\n");
        }
        md.append("- **총 세그먼트 수**: ").append(entries.size()).append("\n\n");
        md.append("---\n\n");

        // 수신 순서대로 (chronological) 출력
        md.append("## 수신 순서 (Chronological)\n\n");
        md.append("| # | 수신 시각 | +offset | vendor | speaker | start | end | text |\n");
        md.append("|---|----------|---------|--------|---------|-------|-----|------|\n");

        int idx = 1;
        for (RawSegmentEntry e : entries) {
            String received = timeFmt.format(e.receivedAt());
            String offset = sessionStart != null
                    ? String.format("+%.3fs", java.time.Duration.between(sessionStart, e.receivedAt()).toMillis() / 1000.0)
                    : "-";
            TranscriptionSegment seg = e.segment();
            String escapedText = seg.text().replace("|", "\\|");
            md.append(String.format("| %d | %s | %s | %s | %s | %.3f | %.3f | %s |\n",
                    idx++, received, offset, e.vendorName(),
                    seg.speaker(), seg.start(), seg.end(), escapedText));
        }

        md.append("\n---\n\n");

        // 벤더별 그룹 출력
        md.append("## 벤더별 그룹\n\n");
        Map<String, List<RawSegmentEntry>> byVendor = new java.util.LinkedHashMap<>();
        for (RawSegmentEntry e : entries) {
            byVendor.computeIfAbsent(e.vendorName(), k -> new java.util.ArrayList<>()).add(e);
        }

        for (Map.Entry<String, List<RawSegmentEntry>> vendorGroup : byVendor.entrySet()) {
            md.append("### ").append(vendorGroup.getKey()).append("\n\n");
            md.append("| # | +offset | speaker | start | end | text |\n");
            md.append("|---|---------|---------|-------|-----|------|\n");

            int vIdx = 1;
            for (RawSegmentEntry e : vendorGroup.getValue()) {
                String offset = sessionStart != null
                        ? String.format("+%.3fs", java.time.Duration.between(sessionStart, e.receivedAt()).toMillis() / 1000.0)
                        : "-";
                TranscriptionSegment seg = e.segment();
                String escapedText = seg.text().replace("|", "\\|");
                md.append(String.format("| %d | %s | %s | %.3f | %.3f | %s |\n",
                        vIdx++, offset, seg.speaker(), seg.start(), seg.end(), escapedText));
            }
            md.append("\n");
        }

        Path rawFile = outputDir.resolve(sessionId + "_raw.md");
        try {
            Files.writeString(rawFile, md.toString());
            log.info("Written raw segments file: {}", rawFile);
        } catch (IOException e) {
            log.error("Failed to write raw segments for session {}: {}", sessionId, e.getMessage(), e);
        }
    }

    /**
     * 세션이 존재하는지 확인한다.
     */
    public boolean sessionExists(String sessionId) {
        return sessionData.containsKey(sessionId);
    }

    /**
     * 현재 활성 세션 ID를 반환한다.
     */
    public String getActiveSessionId() {
        return activeSessionId;
    }
}
