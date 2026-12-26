package com.attendance.service;

import com.attendance.repository.FaceExclusionHitRepository;
import com.attendance.repository.FaceExclusionPersonRepository;
import com.attendance.repository.FaceExclusionSampleRepository;
import com.attendance.security.SecurityAuditService;
import com.attendance.service.insightface.FaceExclusionGallery;
import com.attendance.service.insightface.InsightFaceClient;
import com.attendance.service.insightface.InsightFaceSettings;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The "Exclude" button sends the Camera Photos archive id (camera_photos.id), and the service must
 * read the image with exactly that id via CameraPhotoService.readSnapshotBytes — not a face_captures
 * id. Guards against a future mix-up of the two capture stores.
 */
class FaceExclusionCaptureIdTest {

    @Test
    void excludeFromCaptureReadsTheArchiveIdItWasGiven() {
        FaceExclusionPersonRepository persons = mock(FaceExclusionPersonRepository.class);
        FaceExclusionSampleRepository samples = mock(FaceExclusionSampleRepository.class);
        FaceExclusionHitRepository hits = mock(FaceExclusionHitRepository.class);
        FaceExclusionGallery gallery = mock(FaceExclusionGallery.class);
        InsightFaceClient client = mock(InsightFaceClient.class);
        InsightFaceSettings settings = mock(InsightFaceSettings.class);
        CameraPhotoService cameraPhotoService = mock(CameraPhotoService.class);
        CaptureEmbeddingCache captureEmbeddingCache = mock(CaptureEmbeddingCache.class);
        SecurityAuditService audit = mock(SecurityAuditService.class);

        FaceExclusionService service = new FaceExclusionService(
                persons, samples, hits, gallery, client, settings, cameraPhotoService,
                captureEmbeddingCache, audit);

        long archiveId = 4242L;
        when(cameraPhotoService.readSnapshotBytes(archiveId)).thenReturn(Optional.empty());

        FaceExclusionService.CaptureExclusion result =
                service.excludeFromCapture(archiveId, null, "Police", null, "tester");

        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        verify(cameraPhotoService).readSnapshotBytes(idCaptor.capture());
        assertEquals(archiveId, idCaptor.getValue(),
                "exclude must read the capture by the Camera Photos archive id the card sent");

        // No image for that id -> a clean NO_IMAGE rejection, and no person created.
        assertFalse(result.outcome().accepted());
        assertEquals("NO_IMAGE", result.outcome().code());
    }
}
