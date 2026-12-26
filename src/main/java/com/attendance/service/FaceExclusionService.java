package com.attendance.service;

import com.attendance.dto.FaceExclusionPersonDTO;
import com.attendance.dto.FaceExclusionSampleDTO;
import com.attendance.entity.CameraPhoto;
import com.attendance.entity.FaceExclusionHit;
import com.attendance.entity.FaceExclusionPerson;
import com.attendance.entity.FaceExclusionSample;
import com.attendance.repository.FaceExclusionHitRepository;
import com.attendance.repository.FaceExclusionPersonRepository;
import com.attendance.repository.FaceExclusionSampleRepository;
import com.attendance.security.SecurityAuditService;
import com.attendance.service.insightface.DetectedFace;
import com.attendance.service.insightface.EmbeddingCodec;
import com.attendance.service.insightface.FaceExclusionGallery;
import com.attendance.service.insightface.FaceMatcher;
import com.attendance.service.insightface.FaceQuality;
import com.attendance.service.insightface.InsightFaceClient;
import com.attendance.service.insightface.InsightFaceSettings;
import com.attendance.service.insightface.JpegUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * The exclusion library: people who work in front of the cameras (security guards and the like)
 * whose faces must never fill the face library, be matched to an employee, or be learned.
 *
 * <p>Mirrors {@link com.attendance.service.insightface.FaceSampleService} for storage and quality,
 * but keeps a wholly separate {@link FaceExclusionGallery}. {@link FaceEventProcessor} asks
 * {@link #matchExcluded} for each captured face the camera and InsightFace could not place; a match
 * at or above {@code insightface.exclusion.threshold} drops the capture and bumps a per-day counter.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FaceExclusionService {

    private final FaceExclusionPersonRepository personRepository;
    private final FaceExclusionSampleRepository sampleRepository;
    private final FaceExclusionHitRepository hitRepository;
    private final FaceExclusionGallery gallery;
    private final InsightFaceClient client;
    private final InsightFaceSettings settings;
    private final CameraPhotoService cameraPhotoService;
    private final SecurityAuditService audit;

    @Value("${attendance.face-storage-dir:faces}")
    private String faceStorageDir;

    /** Cap on how many archived photos "remove similar now" re-embeds in one request. */
    @Value("${insightface.exclusion.remove-similar-max-scan:800}")
    private int removeSimilarMaxScan;

    /** Result of adding one photo: accepted (with the new sample) or rejected with a reason code. */
    public record AddOutcome(boolean accepted, String code, String message, FaceExclusionSampleDTO sample) {
        static AddOutcome ok(FaceExclusionSampleDTO sample) {
            return new AddOutcome(true, "OK", "Photo added", sample);
        }

        static AddOutcome reject(String code, String message) {
            return new AddOutcome(false, code, message, null);
        }
    }

    public boolean isEnabled() {
        return settings.isEnabled() && client.isEnabled();
    }

    // ---- People ---------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<FaceExclusionPersonDTO> listPersons() {
        LocalDate today = LocalDate.now();
        LocalDate weekAgo = today.minusDays(6); // today + 6 previous days = last 7 days
        return personRepository.findAllByOrderByLabelAsc().stream()
                .map(p -> toDTO(p, true, today, weekAgo))
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public FaceExclusionPersonDTO getPerson(Long personId) {
        FaceExclusionPerson person = personRepository.findById(personId)
                .orElseThrow(() -> new IllegalArgumentException("Excluded person not found"));
        LocalDate today = LocalDate.now();
        return toDTO(person, true, today, today.minusDays(6));
    }

    @Transactional
    public FaceExclusionPersonDTO createPerson(String label, String note, String username) {
        String cleanLabel = requireLabel(label);
        FaceExclusionPerson person = personRepository.save(FaceExclusionPerson.builder()
                .label(cleanLabel)
                .note(trimToLength(note, 1000))
                .createdBy(username)
                .build());
        audit.record("FACE_EXCLUSION_PERSON_CREATED", "#" + person.getId(), "label=" + cleanLabel, true);
        return toDTO(person, false, LocalDate.now(), LocalDate.now().minusDays(6));
    }

    @Transactional
    public FaceExclusionPersonDTO updatePerson(Long personId, String label, String note, String username) {
        FaceExclusionPerson person = personRepository.findById(personId)
                .orElseThrow(() -> new IllegalArgumentException("Excluded person not found"));
        person.setLabel(requireLabel(label));
        person.setNote(trimToLength(note, 1000));
        personRepository.save(person);
        audit.record("FACE_EXCLUSION_PERSON_UPDATED", "#" + personId, "label=" + person.getLabel(), true);
        LocalDate today = LocalDate.now();
        return toDTO(person, true, today, today.minusDays(6));
    }

    @Transactional
    public void deletePerson(Long personId) {
        FaceExclusionPerson person = personRepository.findById(personId)
                .orElseThrow(() -> new IllegalArgumentException("Excluded person not found"));
        int sampleCount = sampleRepository.findByPersonIdOrderByCreatedAtAsc(personId).size();
        sampleRepository.deleteByPersonId(personId);
        hitRepository.deleteByPersonId(personId);
        personRepository.delete(person);
        deletePersonDirectoryQuietly(personId);
        afterCommit(() -> gallery.evict(personId));
        audit.record("FACE_EXCLUSION_PERSON_DELETED", "#" + personId,
                "label=" + person.getLabel() + ", photos=" + sampleCount, true);
    }

    // ---- Samples --------------------------------------------------------------------------------

    /** Add one uploaded photo to an excluded person (quality-checked, de-duplicated). */
    @Transactional
    public AddOutcome addUploadedSample(Long personId, byte[] rawPhoto, String username) {
        return addSample(personId, rawPhoto, FaceExclusionSample.Source.UPLOADED, null, username);
    }

    /**
     * Add a camera capture (Camera Photos archive id) as a FROM_CAPTURE sample of an excluded person.
     * Used by the "Exclude" button on an unknown capture card.
     */
    @Transactional
    public AddOutcome addFromCapture(Long personId, Long photoId, String username) {
        byte[] bytes = cameraPhotoService.readSnapshotBytes(photoId).orElse(null);
        if (bytes == null || bytes.length == 0) {
            return AddOutcome.reject("NO_IMAGE", "The photo file is missing on the server");
        }
        return addSample(personId, bytes, FaceExclusionSample.Source.FROM_CAPTURE, photoId, username);
    }

    private AddOutcome addSample(Long personId, byte[] rawPhoto, FaceExclusionSample.Source source,
                                 Long sourceCaptureId, String username) {
        if (!isEnabled()) {
            return AddOutcome.reject("DISABLED", "InsightFace is disabled (set insightface.enabled=true)");
        }
        FaceExclusionPerson person = personRepository.findById(personId)
                .orElseThrow(() -> new IllegalArgumentException("Excluded person not found"));

        byte[] jpeg;
        try {
            jpeg = JpegUtil.toJpeg(rawPhoto, settings.getMaxImageSide());
        } catch (IllegalArgumentException e) {
            return AddOutcome.reject("INVALID_IMAGE", e.getMessage());
        }

        List<FaceExclusionSample> existing = sampleRepository.findByPersonIdOrderByCreatedAtAsc(personId);
        if (existing.size() >= settings.getExclusionMaxPerPerson()) {
            return AddOutcome.reject("LIMIT_REACHED", "This person already has " + existing.size()
                    + " photos (limit " + settings.getExclusionMaxPerPerson() + "). Delete one first.");
        }

        List<DetectedFace> faces = client.embed(jpeg);
        if (faces.isEmpty() && !client.isAvailable()) {
            return AddOutcome.reject("SERVICE_UNAVAILABLE", "The InsightFace service is not reachable");
        }
        FaceQuality.Assessment assessment = FaceQuality.assessEnrollment(faces, settings.samplePolicy());
        if (!assessment.ok()) {
            return AddOutcome.reject(assessment.issue().name(), assessment.detail());
        }
        DetectedFace face = FaceQuality.primaryFace(faces, settings.getSampleMinDetScore());
        float[] vector = EmbeddingCodec.normalize(face.embedding());

        double duplicate = FaceMatcher.maxSimilarity(vector, toSamples(existing));
        if (duplicate >= settings.getDuplicateSimilarity()) {
            return AddOutcome.reject("DUPLICATE", String.format(
                    "Almost identical to a photo this person already has (similarity %.2f). "
                            + "Use a different angle, lighting or expression.", duplicate));
        }

        String imageUrl;
        try {
            imageUrl = writeSampleFile(personId, jpeg);
        } catch (IOException e) {
            log.warn("Could not store exclusion sample for person #{}: {}", personId, e.getMessage());
            return AddOutcome.reject("STORAGE_ERROR", "Could not save the photo: " + e.getMessage());
        }

        FaceExclusionSample saved = sampleRepository.save(FaceExclusionSample.builder()
                .personId(personId)
                .source(source)
                .imageUrl(imageUrl)
                .embedding(EmbeddingCodec.toBytes(vector))
                .dim(vector.length)
                .model(settings.getModel())
                .detScore(face.detScore())
                .qualityScore(assessment.score())
                .sourceCaptureId(sourceCaptureId)
                .createdBy(username)
                .build());
        refreshAfterCommit(personId);
        audit.record("FACE_EXCLUSION_SAMPLE_ADDED", "person #" + personId,
                "sample #" + saved.getId() + ", source=" + source + ", label=" + person.getLabel(), true);
        return AddOutcome.ok(toDTO(saved));
    }

    @Transactional
    public void deleteSample(Long personId, Long sampleId) {
        FaceExclusionSample sample = sampleRepository.findById(sampleId)
                .filter(s -> s.getPersonId().equals(personId))
                .orElseThrow(() -> new IllegalArgumentException("Exclusion photo not found"));
        sampleRepository.delete(sample);
        deleteSampleFileQuietly(sample.getImageUrl());
        refreshAfterCommit(personId);
        audit.record("FACE_EXCLUSION_SAMPLE_DELETED", "person #" + personId, "sample #" + sampleId, true);
    }

    // ---- Matching (called by FaceEventProcessor) ------------------------------------------------

    /** Best excluded person for a probe, with the score, so the caller can apply the margin rule. */
    public record ExclusionMatch(Long personId, double score) {
    }

    /**
     * Best excluded person whose samples match the probe, with the cosine score, or empty when the
     * gallery is empty or there is no probe. Does NOT apply the threshold or the margin — the caller
     * ({@link FaceEventProcessor} via {@link ExclusionDecision}) decides, so a face that looks almost
     * equally like an employee is sent to review instead of being dropped. Pure in-memory: reuses the
     * probe embedding the recognition step already computed, so no extra sidecar call is made.
     */
    public Optional<ExclusionMatch> matchExcluded(float[] probe) {
        if (probe == null || probe.length == 0 || gallery.isEmpty()) {
            return Optional.empty();
        }
        return gallery.bestMatch(probe, settings.aggregationMode())
                // here the candidate's "employee db id" slot carries the excluded person id
                .map(c -> new ExclusionMatch(c.employeeDbId(), c.score()));
    }

    /** Total captured faces dropped as any excluded person today (authoritative, from the hit table). */
    @Transactional(readOnly = true)
    public long excludedToday() {
        return hitRepository.sumForDay(LocalDate.now());
    }

    /** Record that one captured face was dropped as this excluded person (per-day counter). Best effort. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordHit(Long personId) {
        if (personId == null) {
            return;
        }
        try {
            LocalDate today = LocalDate.now();
            if (hitRepository.increment(personId, today, 1) == 0) {
                try {
                    hitRepository.save(FaceExclusionHit.builder()
                            .personId(personId).hitDay(today).hitCount(1).build());
                } catch (DataIntegrityViolationException raced) {
                    hitRepository.increment(personId, today, 1); // another thread inserted it first
                }
            }
        } catch (RuntimeException e) {
            log.debug("Could not record exclusion hit for person #{}: {}", personId, e.getMessage());
        }
    }

    // ---- Remove similar captures ----------------------------------------------------------------

    /**
     * Re-embed recent unknown captures and delete those that match this excluded person at or above
     * the threshold. User-initiated, bounded by {@code remove-similar-max-scan}. Returns how many
     * captures were removed.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int removeSimilarCaptures(Long personId, int days) {
        if (!isEnabled()) {
            return 0;
        }
        List<FaceMatcher.Sample> personSamples = gallery.samplesOf(personId);
        if (personSamples.isEmpty()) {
            return 0;
        }
        int lookback = days > 0 ? days : settings.getExclusionRemoveSimilarDays();
        LocalDateTime from = LocalDateTime.now().minusDays(lookback);
        List<CameraPhoto> candidates = cameraPhotoService.unknownSince(from, removeSimilarMaxScan);
        double threshold = settings.getExclusionThreshold();
        int removed = 0;
        for (CameraPhoto photo : candidates) {
            byte[] bytes = cameraPhotoService.readSnapshotBytes(photo.getId()).orElse(null);
            if (bytes == null) {
                continue;
            }
            float[] vector = embedProbe(bytes);
            if (vector == null) {
                continue;
            }
            if (FaceMatcher.maxSimilarity(vector, personSamples) >= threshold
                    && cameraPhotoService.deleteUnknownPhoto(photo.getId())) {
                removed++;
            }
        }
        if (removed > 0) {
            audit.record("FACE_EXCLUSION_CAPTURES_REMOVED", "person #" + personId,
                    "removed=" + removed + ", days=" + lookback, true);
        }
        log.info("Exclusion cleanup for person #{}: removed {} of {} scanned capture(s) from the last {} day(s)",
                personId, removed, candidates.size(), lookback);
        return removed;
    }

    /** Embed one image and apply the probe quality gate; null when no usable face. */
    private float[] embedProbe(byte[] jpeg) {
        try {
            List<DetectedFace> faces = client.embed(jpeg);
            DetectedFace face = FaceQuality.primaryFace(faces, settings.getProbeMinDetScore());
            if (face == null) {
                return null;
            }
            FaceQuality.Assessment quality = FaceQuality.assess(face, settings.probePolicy());
            return quality.ok() ? EmbeddingCodec.normalize(face.embedding()) : null;
        } catch (RuntimeException e) {
            log.debug("Could not embed a capture during exclusion cleanup: {}", e.getMessage());
            return null;
        }
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private FaceExclusionPersonDTO toDTO(FaceExclusionPerson p, boolean withSamples, LocalDate today, LocalDate weekAgo) {
        List<FaceExclusionSampleDTO> samples = withSamples
                ? sampleRepository.findByPersonIdOrderByCreatedAtAsc(p.getId()).stream()
                        .map(FaceExclusionService::toDTO).collect(Collectors.toList())
                : List.of();
        return FaceExclusionPersonDTO.builder()
                .id(p.getId())
                .label(p.getLabel())
                .note(p.getNote())
                .createdBy(p.getCreatedBy())
                .createdAt(p.getCreatedAt() != null ? p.getCreatedAt().toString() : null)
                .sampleCount(withSamples ? samples.size() : (int) sampleRepository.countByPersonId(p.getId()))
                .excludedToday(hitRepository.sumForPersonSince(p.getId(), today))
                .excludedLast7Days(hitRepository.sumForPersonSince(p.getId(), weekAgo))
                .samples(samples)
                .build();
    }

    private static FaceExclusionSampleDTO toDTO(FaceExclusionSample s) {
        return FaceExclusionSampleDTO.builder()
                .id(s.getId())
                .personId(s.getPersonId())
                .source(s.getSource() != null ? s.getSource().name() : null)
                .imageUrl(s.getImageUrl())
                .qualityScore(s.getQualityScore())
                .detScore(s.getDetScore())
                .createdBy(s.getCreatedBy())
                .createdAt(s.getCreatedAt() != null ? s.getCreatedAt().toString() : null)
                .build();
    }

    private static List<FaceMatcher.Sample> toSamples(List<FaceExclusionSample> rows) {
        return rows.stream()
                .filter(r -> r.getEmbedding() != null)
                .map(r -> new FaceMatcher.Sample(r.getId(), EmbeddingCodec.toFloats(r.getEmbedding())))
                .collect(Collectors.toList());
    }

    private static String requireLabel(String label) {
        if (label == null || label.trim().isEmpty()) {
            throw new IllegalArgumentException("A label is required");
        }
        return trimToLength(label.trim(), 160);
    }

    private static String trimToLength(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    private String writeSampleFile(Long personId, byte[] jpeg) throws IOException {
        Path dir = Paths.get(faceStorageDir, "excluded", "person_" + personId);
        Files.createDirectories(dir);
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"));
        String filename = "sample_" + ts + "_" + ThreadLocalRandom.current().nextInt(10000) + ".jpg";
        Files.write(dir.resolve(filename), jpeg);
        return "/faces/excluded/person_" + personId + "/" + filename;
    }

    private void deleteSampleFileQuietly(String imageUrl) {
        if (imageUrl == null || !imageUrl.startsWith("/faces/excluded/")) {
            return;
        }
        try {
            Path base = Paths.get(faceStorageDir, "excluded").toAbsolutePath().normalize();
            Path file = Paths.get(faceStorageDir).toAbsolutePath().normalize()
                    .resolve(imageUrl.substring("/faces/".length())).normalize();
            if (file.startsWith(base)) {
                Files.deleteIfExists(file);
            }
        } catch (Exception e) {
            log.warn("Could not delete exclusion sample file {}: {}", imageUrl, e.getMessage());
        }
    }

    private void deletePersonDirectoryQuietly(Long personId) {
        Path dir = Paths.get(faceStorageDir, "excluded", "person_" + personId);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path f : files) {
                Files.deleteIfExists(f);
            }
            Files.deleteIfExists(dir);
        } catch (IOException e) {
            log.warn("Could not delete exclusion photos of person #{}: {}", personId, e.getMessage());
        }
    }

    private void refreshAfterCommit(Long personId) {
        afterCommit(() -> gallery.refreshPerson(personId));
    }

    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
