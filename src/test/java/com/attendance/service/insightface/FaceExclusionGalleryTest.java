package com.attendance.service.insightface;

import com.attendance.entity.FaceExclusionSample;
import com.attendance.repository.FaceExclusionSampleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Exclusion decision: a probe is excluded when its best match in the exclusion gallery reaches the
 * threshold. Drives the real {@link FaceExclusionGallery} ranking with in-memory samples.
 */
class FaceExclusionGalleryTest {

    private static final double THRESHOLD = 0.55;

    private FaceExclusionSampleRepository sampleRepository;
    private FaceExclusionGallery gallery;

    @BeforeEach
    void setUp() {
        sampleRepository = mock(FaceExclusionSampleRepository.class);
        gallery = new FaceExclusionGallery(sampleRepository);
        ReflectionTestUtils.setField(gallery, "enabled", true);
        ReflectionTestUtils.setField(gallery, "model", "buffalo_l");
    }

    private FaceExclusionSample sample(Long id, Long personId, float[] vector) {
        return FaceExclusionSample.builder()
                .id(id).personId(personId)
                .embedding(EmbeddingCodec.toBytes(EmbeddingCodec.normalize(vector)))
                .build();
    }

    private void load(Long personId, List<FaceExclusionSample> rows) {
        when(sampleRepository.findByPersonIdOrderByCreatedAtAsc(personId)).thenReturn(rows);
        gallery.refreshPerson(personId);
    }

    @Test
    void emptyGalleryMatchesNothing() {
        assertTrue(gallery.isEmpty());
        assertTrue(gallery.bestMatch(new float[]{1f, 0f}, FaceMatcher.Aggregation.MAX).isEmpty());
    }

    @Test
    void probeIsExcludedWhenItMatchesAPersonAboveThreshold() {
        load(100L, List.of(sample(1L, 100L, new float[]{1f, 0f})));
        load(200L, List.of(sample(2L, 200L, new float[]{0f, 1f})));

        // Probe close to person 100's face.
        Optional<FaceMatcher.Candidate> best =
                gallery.bestMatch(new float[]{1f, 0.08f}, FaceMatcher.Aggregation.MAX);
        assertTrue(best.isPresent());
        assertEquals(100L, best.get().employeeDbId()); // bestMatch reuses the db-id slot for person id
        assertTrue(best.get().score() >= THRESHOLD, "expected an exclusion match, got " + best.get().score());
    }

    @Test
    void differentFaceStaysBelowThreshold() {
        load(100L, List.of(sample(1L, 100L, new float[]{1f, 0f})));

        // Probe roughly orthogonal to the only excluded face: well below threshold -> not excluded.
        Optional<FaceMatcher.Candidate> best =
                gallery.bestMatch(new float[]{0.1f, 1f}, FaceMatcher.Aggregation.MAX);
        assertTrue(best.isPresent());
        assertTrue(best.get().score() < THRESHOLD, "expected below threshold, got " + best.get().score());
    }

    @Test
    void picksTheClosestPersonAcrossSamples() {
        load(100L, List.of(sample(1L, 100L, new float[]{1f, 0f}), sample(2L, 100L, new float[]{0.9f, 0.3f})));
        load(200L, List.of(sample(3L, 200L, new float[]{0f, 1f})));

        Optional<FaceMatcher.Candidate> best =
                gallery.bestMatch(new float[]{0f, 1f}, FaceMatcher.Aggregation.MAX);
        assertTrue(best.isPresent());
        assertEquals(200L, best.get().employeeDbId());
    }
}
