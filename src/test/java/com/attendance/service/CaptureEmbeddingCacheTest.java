package com.attendance.service;

import com.attendance.entity.CameraPhoto;
import com.attendance.repository.CameraPhotoRepository;
import com.attendance.service.insightface.EmbeddingCodec;
import com.attendance.service.insightface.InsightFaceService;
import com.attendance.service.insightface.InsightFaceSettings;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The cache must analyse a capture with the sidecar only once: a stored embedding (same model) is
 * reused without any sidecar call, and a miss embeds once and writes the vector back.
 */
class CaptureEmbeddingCacheTest {

    private final CameraPhotoService photos = mock(CameraPhotoService.class);
    private final CameraPhotoRepository repository = mock(CameraPhotoRepository.class);
    private final InsightFaceService insightFace = mock(InsightFaceService.class);
    private final InsightFaceSettings settings = mock(InsightFaceSettings.class);
    private final CaptureEmbeddingCache cache =
            new CaptureEmbeddingCache(photos, repository, insightFace, settings);

    @Test
    void cacheHitReusesStoredEmbeddingAndCallsNoSidecar() {
        when(settings.getModel()).thenReturn("buffalo_l");
        float[] vector = {0.1f, 0.2f, 0.3f};
        CameraPhoto photo = CameraPhoto.builder()
                .id(7L).embedding(EmbeddingCodec.toBytes(vector)).embeddingModel("buffalo_l").build();

        float[] got = cache.probeVector(photo);

        assertNotNull(got);
        assertArrayEquals(vector, got, 1e-6f);
        verify(photos, never()).readSnapshotBytes(any());
        verify(insightFace, never()).probeVectorBulk(any());
        verify(repository, never()).updateEmbedding(any(), any(), any());
    }

    @Test
    void cacheMissEmbedsOnceAndStoresTheResult() {
        when(settings.getModel()).thenReturn("buffalo_l");
        CameraPhoto photo = CameraPhoto.builder().id(9L).build(); // no stored embedding
        byte[] jpeg = {1, 2, 3};
        float[] vector = {0.4f, 0.5f};
        when(photos.readSnapshotBytes(9L)).thenReturn(Optional.of(jpeg));
        when(insightFace.probeVectorBulk(jpeg)).thenReturn(vector);

        float[] got = cache.probeVector(photo);

        assertArrayEquals(vector, got, 1e-6f);
        verify(repository).updateEmbedding(eq(9L), any(byte[].class), eq("buffalo_l"));
    }

    @Test
    void differentModelIsTreatedAsAMiss() {
        when(settings.getModel()).thenReturn("buffalo_l");
        float[] old = {0.9f};
        CameraPhoto photo = CameraPhoto.builder()
                .id(5L).embedding(EmbeddingCodec.toBytes(old)).embeddingModel("antelopev2").build();

        assertNull(cache.cachedVector(photo));
    }
}
