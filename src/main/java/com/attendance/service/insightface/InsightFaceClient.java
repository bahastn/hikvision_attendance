package com.attendance.service.insightface;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;

/**
 * Thin HTTP client for the InsightFace sidecar (see the {@code insightface-service/} folder).
 *
 * <p>Modeled on {@link com.attendance.service.CentralSyncService}: a JDK {@link HttpClient},
 * Jackson for JSON, a {@code @Value} feature toggle, and every call wrapped so a failure returns
 * an empty result instead of throwing. When {@code insightface.enabled=false} it short-circuits
 * and makes no network calls at all, so the rest of the app behaves exactly as before.
 *
 * <p>A lightweight scheduled {@code /health} probe keeps an {@code available} flag so that, when
 * the sidecar is known to be down, per-event {@link #embed} calls return immediately instead of
 * waiting for a connection timeout on every camera event.
 */
@Component
@Slf4j
public class InsightFaceClient {

    private final ObjectMapper json = new ObjectMapper();
    // Force HTTP/1.1: the default (HTTP/2) sends an h2c upgrade header that uvicorn rejects and logs
    // as "Unsupported upgrade request" on every call. The sidecar only speaks HTTP/1.1 anyway.
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @Value("${insightface.enabled:false}")
    private boolean enabled;

    @Value("${insightface.base-url:http://127.0.0.1:8099}")
    private String baseUrl;

    @Value("${insightface.timeout-ms:4000}")
    private long timeoutMs;

    /** Pause between consecutive BULK calls, to leave the CPU gaps for live camera events. */
    @Value("${insightface.bulk.pause-ms:50}")
    private long bulkPauseMs;

    /**
     * Priority of a sidecar call. LIVE (camera events, verification) always goes straight through.
     * BULK (backfill, remove-similar, find-others, diagnostics, learning) is serialized to one call
     * at a time with a short pause between calls, so a big job never starves live recognition.
     */
    public enum Priority {LIVE, BULK}

    /** At most one BULK call in flight; LIVE calls never wait on this. */
    private final Semaphore bulkGate = new Semaphore(1, true);

    /** Set by the health probe; starts optimistic so the first event can try even before a probe. */
    private volatile boolean available = true;

    public boolean isEnabled() {
        return enabled;
    }

    /** Last known health of the sidecar (only meaningful when {@link #isEnabled()}). */
    public boolean isAvailable() {
        return enabled && available;
    }

    /**
     * Detect faces in a JPEG and return their embeddings, most-confident first.
     * Returns an empty list when disabled, when the sidecar is unreachable, or when no face is
     * found — never throws.
     */
    public List<DetectedFace> embed(byte[] jpeg) {
        return embed(jpeg, Priority.LIVE);
    }

    /**
     * Detect faces, with a priority (see {@link Priority}). BULK calls are serialized and paused so
     * a bulk job yields the CPU to live camera events. Returns an empty list on any failure.
     */
    public List<DetectedFace> embed(byte[] jpeg, Priority priority) {
        if (!enabled || jpeg == null || jpeg.length == 0) {
            return List.of();
        }
        if (!available) {
            // Known-down: skip the per-event connection timeout. The health probe will flip this
            // back as soon as the sidecar answers again.
            return List.of();
        }
        if (priority != Priority.BULK) {
            return doEmbed(jpeg);
        }
        // BULK: at most one at a time, with a pause afterwards so live events get CPU gaps.
        try {
            bulkGate.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
        try {
            return doEmbed(jpeg);
        } finally {
            if (bulkPauseMs > 0) {
                try {
                    Thread.sleep(bulkPauseMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            bulkGate.release();
        }
    }

    private List<DetectedFace> doEmbed(byte[] jpeg) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(trimTrailingSlash(baseUrl) + "/embed"))
                    .timeout(Duration.ofMillis(Math.max(500, timeoutMs)))
                    .header("Content-Type", "image/jpeg")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(jpeg))
                    .build();

            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            int code = response.statusCode();
            if (code < 200 || code >= 300) {
                log.warn("InsightFace /embed returned HTTP {}", code);
                return List.of();
            }
            return parse(response.body());
        } catch (Exception e) {
            // Mark unavailable so we don't pay the timeout on every subsequent event until the
            // next successful health probe.
            available = false;
            log.debug("InsightFace /embed failed, marking sidecar unavailable: {}", e.toString());
            return List.of();
        }
    }

    private List<DetectedFace> parse(byte[] body) throws Exception {
        JsonNode root = json.readTree(body);
        JsonNode faces = root.path("faces");
        if (!faces.isArray()) {
            return List.of();
        }
        List<DetectedFace> out = new ArrayList<>(faces.size());
        for (JsonNode face : faces) {
            JsonNode embNode = face.path("embedding");
            if (!embNode.isArray() || embNode.isEmpty()) {
                continue;
            }
            float[] vector = new float[embNode.size()];
            for (int i = 0; i < embNode.size(); i++) {
                vector[i] = (float) embNode.get(i).asDouble();
            }
            double detScore = face.path("det_score").asDouble(0.0);
            float[] bbox = null;
            JsonNode bboxNode = face.path("bbox");
            if (bboxNode.isArray() && bboxNode.size() >= 4) {
                bbox = new float[4];
                for (int i = 0; i < 4; i++) {
                    bbox[i] = (float) bboxNode.get(i).asDouble();
                }
            }
            Double yaw = null;
            Double pitch = null;
            JsonNode pose = face.path("pose");
            if (pose.isArray() && pose.size() >= 2) {
                pitch = pose.get(0).asDouble();
                yaw = pose.get(1).asDouble();
                // A keypoint-based estimate only gives yaw; its pitch is a placeholder 0.
                if ("kps".equals(face.path("pose_source").asText(""))) {
                    pitch = null;
                }
            }
            out.add(new DetectedFace(vector, detScore, bbox, optionalDouble(face, "face_size"),
                    yaw, pitch, optionalDouble(face, "blur")));
        }
        return out;
    }

    private static Double optionalDouble(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v == null || v.isNull() || !v.isNumber()) ? null : v.asDouble();
    }

    /** The single best (most confident) face in a JPEG, or empty when none. */
    public Optional<DetectedFace> embedBestFace(byte[] jpeg) {
        List<DetectedFace> faces = embed(jpeg);
        return faces.isEmpty() ? Optional.empty() : Optional.of(faces.get(0));
    }

    @Scheduled(fixedDelayString = "${insightface.health-check-interval-ms:30000}",
            initialDelayString = "${insightface.health-check-interval-ms:30000}")
    public void probeHealth() {
        if (!enabled) {
            return;
        }
        boolean ok = checkHealth();
        if (ok != available) {
            log.info("InsightFace sidecar is now {}", ok ? "available" : "unavailable");
        }
        available = ok;
    }

    /** One-shot health check against the sidecar. */
    public boolean checkHealth() {
        if (!enabled) {
            return false;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(trimTrailingSlash(baseUrl) + "/health"))
                    .timeout(Duration.ofMillis(Math.max(500, timeoutMs)))
                    .GET()
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception e) {
            return false;
        }
    }

    private static String trimTrailingSlash(String url) {
        if (url == null || url.isBlank()) {
            return "http://127.0.0.1:8099";
        }
        String trimmed = url.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }
}
