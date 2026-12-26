package com.attendance.insightface;

import com.attendance.entity.Employee;
import com.attendance.repository.EmployeeRepository;
import com.attendance.service.insightface.DetectedFace;
import com.attendance.service.insightface.FaceMatcher;
import com.attendance.service.insightface.FaceSampleService;
import com.attendance.service.insightface.InsightFaceClient;
import com.attendance.service.insightface.InsightFaceGallery;
import com.attendance.service.insightface.InsightFaceService;
import com.attendance.service.insightface.InsightFaceSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class InsightFaceServiceTest {

    @Mock InsightFaceClient client;
    @Mock InsightFaceGallery gallery;
    @Mock FaceSampleService sampleService;
    @Mock EmployeeRepository employeeRepository;

    InsightFaceSettings settings;
    InsightFaceService service;

    @BeforeEach
    void setUp() {
        // The tuning knobs moved out of the service into InsightFaceSettings. Use a real settings
        // object (so derived methods like probePolicy()/aggregationMode() work) with the fields set,
        // since @Value defaults are not applied outside a Spring context.
        settings = new InsightFaceSettings();
        ReflectionTestUtils.setField(settings, "enabled", true);
        ReflectionTestUtils.setField(settings, "model", "buffalo_l");
        ReflectionTestUtils.setField(settings, "highThreshold", 0.60);
        ReflectionTestUtils.setField(settings, "lowThreshold", 0.40);
        ReflectionTestUtils.setField(settings, "minMargin", 0.06);
        ReflectionTestUtils.setField(settings, "aggregation", "MAX");
        ReflectionTestUtils.setField(settings, "probeMinDetScore", 0.50);

        service = new InsightFaceService(client, gallery, settings, sampleService, employeeRepository);
    }

    private Employee activeEmployee(long id, String empId) {
        Employee e = new Employee();
        e.setId(id);
        e.setEmployeeId(empId);
        e.setFullName("Test " + empId);
        e.setIsActive(true);
        return e;
    }

    /** A detected probe face with only embedding + detector score (quality fields unknown → not gated). */
    private DetectedFace probeFace(float[] embedding, double detScore) {
        return new DetectedFace(embedding, detScore);
    }

    /** A single-sample gallery mapping one employee db id to one stored vector. */
    private Map<Long, List<FaceMatcher.Sample>> singleSampleGallery(long dbId, float[] vector) {
        return Map.of(dbId, List.of(new FaceMatcher.Sample(1L, vector)));
    }

    @Test
    void disabledReturnsNoMatchWithoutCallingSidecar() {
        ReflectionTestUtils.setField(settings, "enabled", false);
        InsightFaceService.RecognitionResult result = service.recognize(new byte[]{1, 2, 3});
        assertEquals(FaceMatcher.Band.NO_MATCH, result.band());
        verifyNoInteractions(client);
    }

    @Test
    void highConfidenceReturnsCandidate() {
        when(client.isEnabled()).thenReturn(true);
        when(client.embed(any(), any())).thenReturn(List.of(probeFace(new float[]{1f, 0f}, 0.95)));
        when(gallery.snapshot()).thenReturn(singleSampleGallery(7L, new float[]{1f, 0f})); // cosine 1.0
        when(employeeRepository.findById(7L)).thenReturn(Optional.of(activeEmployee(7L, "E7")));

        InsightFaceService.RecognitionResult result = service.recognize(new byte[]{9});
        assertEquals(FaceMatcher.Band.HIGH, result.band());
        assertNotNull(result.candidate());
        assertEquals("E7", result.candidate().getEmployeeId());
        assertTrue(result.score() > 0.9);
    }

    @Test
    void midConfidenceIsUncertain() {
        when(client.isEnabled()).thenReturn(true);
        when(client.embed(any(), any())).thenReturn(List.of(probeFace(new float[]{1f, 0f}, 0.95)));
        // gallery vector [1, 1.732] -> cosine with [1,0] = 0.5 (between 0.4 and 0.6)
        when(gallery.snapshot()).thenReturn(singleSampleGallery(3L, new float[]{1f, 1.7320508f}));
        when(employeeRepository.findById(3L)).thenReturn(Optional.of(activeEmployee(3L, "E3")));

        InsightFaceService.RecognitionResult result = service.recognize(new byte[]{9});
        assertEquals(FaceMatcher.Band.UNCERTAIN, result.band());
        assertEquals("E3", result.candidate().getEmployeeId());
    }

    @Test
    void lowConfidenceIsNoMatchButKeepsBestGuess() {
        when(client.isEnabled()).thenReturn(true);
        when(client.embed(any(), any())).thenReturn(List.of(probeFace(new float[]{1f, 0f}, 0.95)));
        when(gallery.snapshot()).thenReturn(singleSampleGallery(5L, new float[]{1f, 5f})); // cosine ~0.196
        when(employeeRepository.findById(5L)).thenReturn(Optional.of(activeEmployee(5L, "E5")));

        InsightFaceService.RecognitionResult result = service.recognize(new byte[]{9});
        assertEquals(FaceMatcher.Band.NO_MATCH, result.band());
        // Below the low threshold, so nothing is recorded, but the best-scoring (active) employee is
        // kept as a non-binding best guess that is shown on the unknown capture for tuning.
        assertEquals("E5", result.candidate().getEmployeeId());
        assertEquals("BELOW_LOW", result.reason());
    }

    @Test
    void lowConfidenceBestGuessOmitsInactiveEmployee() {
        when(client.isEnabled()).thenReturn(true);
        when(client.embed(any(), any())).thenReturn(List.of(probeFace(new float[]{1f, 0f}, 0.95)));
        when(gallery.snapshot()).thenReturn(singleSampleGallery(5L, new float[]{1f, 5f}));
        when(employeeRepository.findById(5L)).thenReturn(Optional.empty()); // deactivated / removed

        InsightFaceService.RecognitionResult result = service.recognize(new byte[]{9});
        assertEquals(FaceMatcher.Band.NO_MATCH, result.band());
        assertNull(result.candidate());
    }

    @Test
    void lowDetectionScoreIsRejectedBeforeMatching() {
        when(client.isEnabled()).thenReturn(true);
        when(client.embed(any(), any())).thenReturn(List.of(probeFace(new float[]{1f, 0f}, 0.30))); // < 0.50

        InsightFaceService.RecognitionResult result = service.recognize(new byte[]{9});
        assertEquals(FaceMatcher.Band.NO_MATCH, result.band());
        verify(gallery, never()).snapshot();
    }

    @Test
    void noFaceFoundIsNoMatch() {
        when(client.isEnabled()).thenReturn(true);
        when(client.embed(any(), any())).thenReturn(List.of());

        InsightFaceService.RecognitionResult result = service.recognize(new byte[]{9});
        assertEquals(FaceMatcher.Band.NO_MATCH, result.band());
    }
}
