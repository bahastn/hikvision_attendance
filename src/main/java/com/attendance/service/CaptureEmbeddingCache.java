package com.attendance.service;

import com.attendance.entity.CameraPhoto;
import com.attendance.repository.CameraPhotoRepository;
import com.attendance.service.insightface.EmbeddingCodec;
import com.attendance.service.insightface.InsightFaceService;
import com.attendance.service.insightface.InsightFaceSettings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Caches each unknown capture's probe embedding on its {@link CameraPhoto} row, so the bulk jobs
 * ("remove similar captures", "find other captures", diagnostics) analyse a photo with the sidecar
 * only once. The embedding is the L2-normalized probe vector; a capture with no usable face is not
 * cached (it has no vector) and is re-checked on the next run.
 *
 * <p>Deliberately not transactional at the class level: the sidecar call must not run inside a
 * database transaction (it would hold a connection for the whole embed). The read of the photo bytes
 * and the write-back each use their own short transaction.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CaptureEmbeddingCache {

    private final CameraPhotoService cameraPhotoService;
    private final CameraPhotoRepository repository;
    private final InsightFaceService insightFaceService;
    private final InsightFaceSettings settings;

    /** The stored probe vector if this capture was already embedded with the current model, else null. */
    public float[] cachedVector(CameraPhoto photo) {
        if (photo == null) {
            return null;
        }
        byte[] stored = photo.getEmbedding();
        if (stored != null && stored.length > 0 && settings.getModel().equals(photo.getEmbeddingModel())) {
            return EmbeddingCodec.toFloats(stored);
        }
        return null;
    }

    /** Persist a capture's probe vector for reuse (best-effort; never throws into the caller). */
    public void store(Long photoId, float[] vector) {
        if (photoId == null || vector == null || vector.length == 0) {
            return;
        }
        try {
            repository.updateEmbedding(photoId, EmbeddingCodec.toBytes(vector), settings.getModel());
        } catch (Exception e) {
            log.debug("Could not cache embedding for capture #{}: {}", photoId, e.getMessage());
        }
    }

    /**
     * Probe vector for a capture: the cached one if present, otherwise embed the photo via the sidecar
     * (BULK priority) and cache the result. Null when the photo is missing or has no usable face.
     */
    public float[] probeVector(CameraPhoto photo) {
        float[] cached = cachedVector(photo);
        if (cached != null) {
            return cached;
        }
        byte[] bytes = cameraPhotoService.readSnapshotBytes(photo.getId()).orElse(null);
        if (bytes == null) {
            return null;
        }
        float[] vector = insightFaceService.probeVectorBulk(bytes);
        if (vector != null) {
            store(photo.getId(), vector);
        }
        return vector;
    }
}
