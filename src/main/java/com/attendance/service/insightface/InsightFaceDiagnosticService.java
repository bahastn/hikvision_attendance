package com.attendance.service.insightface;

import com.attendance.dto.FaceSampleDTO;
import com.attendance.entity.CameraPhoto;
import com.attendance.entity.Employee;
import com.attendance.repository.EmployeeRepository;
import com.attendance.service.CameraPhotoService;
import com.attendance.service.CaptureEmbeddingCache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Read-only "why is this employee not recognized?" report. Gathers InsightFace status, the
 * employee's gallery membership and sample quality, and runs recent unknown captures back through
 * recognition to show the best score and the reason each did not match. Produces plain-language
 * recommendations that favour better reference photos over simply lowering thresholds.
 *
 * <p>Never throws: a capture that cannot be read or embedded is skipped and counted. Bounded by
 * {@code maxCaptures} so it stays cheap even with a busy archive.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InsightFaceDiagnosticService {

    private final EmployeeRepository employeeRepository;
    private final InsightFaceService insightFaceService;
    private final InsightFaceClient client;
    private final InsightFaceGallery gallery;
    private final FaceSampleService faceSampleService;
    private final CameraPhotoService cameraPhotoService;
    private final CaptureEmbeddingCache captureEmbeddingCache;
    private final InsightFaceSettings settings;

    public Map<String, Object> diagnose(String employeeId, int hours, int maxCaptures) {
        Map<String, Object> out = new LinkedHashMap<>();
        Optional<Employee> found = employeeRepository.findByEmployeeId(employeeId);
        if (found.isEmpty()) {
            out.put("found", false);
            out.put("message", "No employee with id " + employeeId);
            return out;
        }
        Employee employee = found.get();
        Long dbId = employee.getId();
        out.put("found", true);

        Map<String, Object> emp = new LinkedHashMap<>();
        emp.put("employeeId", employee.getEmployeeId());
        emp.put("dbId", dbId);
        emp.put("fullName", employee.getFullName());
        emp.put("fullNameKurdish", employee.getFullNameKurdish());
        emp.put("active", Boolean.TRUE.equals(employee.getIsActive()));
        out.put("employee", emp);

        boolean enabled = insightFaceService.isEnabled();
        boolean available = enabled && client.checkHealth();
        double high = settings.getHighThreshold();
        double low = settings.getLowThreshold();
        Map<String, Object> inf = new LinkedHashMap<>();
        inf.put("enabled", enabled);
        inf.put("available", available);
        inf.put("model", settings.getModel());
        inf.put("highThreshold", high);
        inf.put("lowThreshold", low);
        inf.put("minMargin", settings.getMinMargin());
        out.put("insightface", inf);

        // Gallery membership and reference photos.
        List<FaceMatcher.Sample> gallerySamples = gallery.samplesOf(dbId);
        List<FaceSampleDTO> samples = faceSampleService.listSamples(dbId);
        boolean hasEnrollment = faceSampleService.hasEnrolledSample(dbId);
        Map<String, Object> gal = new LinkedHashMap<>();
        gal.put("inGallery", gallerySamples != null && !gallerySamples.isEmpty());
        gal.put("gallerySamples", gallerySamples != null ? gallerySamples.size() : 0);
        gal.put("dbSamples", faceSampleService.countSamples(dbId));
        gal.put("maxPerEmployee", faceSampleService.maxPerEmployee());
        gal.put("hasEnrollment", hasEnrollment);
        out.put("gallery", gal);

        List<Map<String, Object>> sampleInfo = new ArrayList<>();
        FaceSampleDTO enrollment = null;
        for (FaceSampleDTO s : samples) {
            if (s.isPrimary() && enrollment == null) {
                enrollment = s;
            }
            Map<String, Object> si = new LinkedHashMap<>();
            si.put("id", s.getId());
            si.put("source", s.getSource());
            si.put("primary", s.isPrimary());
            si.put("pose", s.getPose());
            si.put("qualityScore", s.getQualityScore());
            si.put("detScore", s.getDetScore());
            si.put("faceSize", s.getFaceSize());
            si.put("yaw", s.getYaw());
            si.put("pitch", s.getPitch());
            si.put("blur", s.getBlur());
            sampleInfo.add(si);
        }
        out.put("samples", sampleInfo);

        // Replay recent unknown captures through recognition.
        Map<String, Object> cap = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, Integer> reasonCounts = new TreeMap<>();
        List<Double> scoresForEmployee = new ArrayList<>();
        int scanned = 0, unreadable = 0, withFace = 0, matchedHigh = 0, inUncertain = 0;
        double bestForEmployee = 0.0;

        if (enabled && available) {
            LocalDateTime from = LocalDateTime.now().minusHours(Math.max(1, hours));
            List<CameraPhoto> unknowns = cameraPhotoService.unknownSince(from, Math.max(1, maxCaptures));
            for (CameraPhoto photo : unknowns) {
                scanned++;
                InsightFaceService.RecognitionResult r;
                float[] cached = captureEmbeddingCache.cachedVector(photo);
                if (cached != null) {
                    // Already embedded on a previous scan: rank the stored vector, no sidecar call.
                    r = insightFaceService.matchProbe(cached);
                } else {
                    Optional<byte[]> bytes = cameraPhotoService.readSnapshotBytes(photo.getId());
                    if (bytes.isEmpty()) {
                        unreadable++;
                        continue;
                    }
                    try {
                        r = insightFaceService.recognizeBulk(bytes.get());
                    } catch (RuntimeException e) {
                        unreadable++;
                        continue;
                    }
                    if (r.probe() != null) {
                        captureEmbeddingCache.store(photo.getId(), r.probe());
                    }
                }
                String reason = r.reason() != null ? r.reason().split(":")[0] : r.band().name();
                reasonCounts.merge(reason, 1, Integer::sum);

                Double scoreForThis = null;
                if (r.probe() != null) {
                    withFace++;
                    scoreForThis = insightFaceService.scoreFor(dbId, r.probe()).orElse(null);
                    if (scoreForThis != null) {
                        scoresForEmployee.add(scoreForThis);
                        bestForEmployee = Math.max(bestForEmployee, scoreForThis);
                        if (scoreForThis >= high) matchedHigh++;
                        else if (scoreForThis >= low) inUncertain++;
                    }
                }
                if (items.size() < 25) {
                    Map<String, Object> it = new LinkedHashMap<>();
                    it.put("photoId", photo.getId());
                    it.put("captureTime", photo.getCaptureTime() != null ? photo.getCaptureTime().toString() : null);
                    it.put("band", r.band().name());
                    it.put("reason", r.reason());
                    it.put("topScore", round(r.score()));
                    it.put("topCandidate", r.candidate() != null ? r.candidate().getEmployeeId() : null);
                    it.put("scoreForEmployee", scoreForThis != null ? round(scoreForThis) : null);
                    items.add(it);
                }
            }
        }
        cap.put("scanned", scanned);
        cap.put("unreadable", unreadable);
        cap.put("withUsableFace", withFace);
        cap.put("matchedThisEmployeeAtHigh", matchedHigh);
        cap.put("inUncertainBandForEmployee", inUncertain);
        cap.put("bestScoreForEmployee", round(bestForEmployee));
        cap.put("medianScoreForEmployee", round(median(scoresForEmployee)));
        cap.put("reasonHistogram", reasonCounts);
        cap.put("items", items);
        out.put("captures", cap);

        out.put("recommendations", recommend(enabled, available, employee, gal, enrollment,
                scanned, withFace, matchedHigh, bestForEmployee, median(scoresForEmployee), reasonCounts,
                high, low));
        return out;
    }

    private List<String> recommend(boolean enabled, boolean available, Employee employee,
                                   Map<String, Object> gal, FaceSampleDTO enrollment,
                                   int scanned, int withFace, int matchedHigh,
                                   double bestForEmployee, double medianForEmployee,
                                   Map<String, Integer> reasons, double high, double low) {
        List<String> recs = new ArrayList<>();
        if (!Boolean.TRUE.equals(employee.getIsActive())) {
            recs.add("Employee is inactive, so InsightFace never records attendance for them. Reactivate if this is wrong.");
        }
        if (!enabled) {
            recs.add("InsightFace is disabled. Set insightface.enabled=true and restart to use the fallback layer.");
            return recs;
        }
        if (!available) {
            recs.add("The InsightFace sidecar is not reachable. Start the Python service (default :8099) and retry.");
            return recs;
        }
        long dbSamples = ((Number) gal.getOrDefault("dbSamples", 0L)).longValue();
        boolean inGallery = Boolean.TRUE.equals(gal.get("inGallery"));
        if (dbSamples == 0 || !inGallery) {
            recs.add("This employee has no face embeddings in the gallery. Add face photos, or run "
                    + "POST /api/insightface/backfill if an enrolled photo exists, then re-check.");
            return recs;
        }
        if (!Boolean.TRUE.equals(gal.get("hasEnrollment"))) {
            recs.add("No enrollment photo on file. Add a sharp frontal enrollment photo so the camera and InsightFace agree.");
        }
        if (enrollment != null) {
            if (enrollment.getDetScore() != null && enrollment.getDetScore() < 0.6) {
                recs.add("The enrollment photo has a low face-detection score (" + round(enrollment.getDetScore())
                        + "). Re-enroll with a clearer, well-lit frontal photo.");
            }
            if (enrollment.getYaw() != null && Math.abs(enrollment.getYaw()) > 20) {
                recs.add("The enrollment photo is turned (yaw " + round(enrollment.getYaw())
                        + "°). Re-enroll looking straight at the camera.");
            }
        }
        if (scanned == 0) {
            recs.add("No unknown captures were found in the window to analyse. Try a longer window, or capture a few live frames first.");
            return recs;
        }
        if (withFace == 0) {
            recs.add("None of the recent unknown captures had a usable face (too small / blurred / turned away). "
                    + "The problem is capture quality, not the threshold: improve camera placement or lighting.");
            return recs;
        }
        int ambiguous = reasons.getOrDefault("AMBIGUOUS", 0);
        if (matchedHigh > 0 && matchedHigh >= withFace - 1) {
            recs.add("InsightFace already scores this person at or above the high threshold on recent captures. "
                    + "If attendance still misses them, look at the camera-match path and the per-person cooldown, not the thresholds.");
        } else if (bestForEmployee >= high) {
            recs.add("Some captures reach the threshold and some fall just short. Add 3–5 more face photos at the "
                    + "angles and lighting where it fails — this fixes the misses without raising false accepts.");
        } else if (medianForEmployee >= low) {
            recs.add("Scores sit in the uncertain band (median " + round(medianForEmployee) + ", high " + round(high)
                    + "). Add varied reference photos (angles, lighting, glasses on/off). Only lower the high threshold "
                    + "as a last resort, and check /api/insightface/calibration for the false-accept cost first.");
        } else {
            recs.add("Scores are well below the threshold (median " + round(medianForEmployee) + ", low " + round(low)
                    + "). The recent unknown captures may not actually be this person, or the embeddings are stale. "
                    + "Verify identity on a few captures, then rebuild embeddings with POST /api/insightface/backfill.");
        }
        if (ambiguous > 0) {
            recs.add(ambiguous + " capture(s) were ambiguous between two people. Increase insightface.min-margin, or add "
                    + "distinguishing photos, so the runner-up no longer competes.");
        }
        return recs;
    }

    private static double median(List<Double> values) {
        if (values.isEmpty()) return 0.0;
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0;
    }

    private static Double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
