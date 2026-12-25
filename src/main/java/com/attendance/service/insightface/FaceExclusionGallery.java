package com.attendance.service.insightface;

import com.attendance.entity.FaceExclusionSample;
import com.attendance.repository.FaceExclusionSampleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * In-memory gallery of excluded people's face samples, kept in sync with the
 * {@code face_exclusion_samples} table. Mirrors {@link InsightFaceGallery} but serves a different
 * purpose: a captured face similar enough to any excluded person is dropped before it reaches the
 * face library. Excluded faces are never matched to employees or learned.
 *
 * <p>Each person maps to an immutable list of {@link FaceMatcher.Sample}s; changes replace the whole
 * list, so readers never see a half-updated person. Vectors are L2-normalized.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FaceExclusionGallery {

    private final FaceExclusionSampleRepository sampleRepository;

    @Value("${insightface.enabled:false}")
    private boolean enabled;

    /** Embeddings produced by other models are not comparable and are skipped. */
    @Value("${insightface.model:buffalo_l}")
    private String model;

    /** excluded person id -> that person's samples. */
    private final Map<Long, List<FaceMatcher.Sample>> samples = new ConcurrentHashMap<>();

    @PostConstruct
    public void loadAtStartup() {
        if (!enabled) {
            return;
        }
        try {
            reloadAll();
        } catch (Exception e) {
            log.warn("Could not load the face exclusion gallery at startup: {}", e.getMessage());
        }
    }

    /** Rebuild the whole exclusion gallery from the database. */
    public synchronized void reloadAll() {
        List<FaceExclusionSample> rows = sampleRepository.findAll();
        Map<Long, List<FaceMatcher.Sample>> newSamples = new HashMap<>();
        int skippedModel = 0;
        for (FaceExclusionSample row : rows) {
            if (row.getPersonId() == null || row.getEmbedding() == null) {
                continue;
            }
            if (!sameModel(row.getModel())) {
                skippedModel++;
                continue;
            }
            newSamples.computeIfAbsent(row.getPersonId(), k -> new ArrayList<>())
                    .add(new FaceMatcher.Sample(row.getId(), EmbeddingCodec.toFloats(row.getEmbedding())));
        }
        samples.clear();
        newSamples.forEach((id, list) -> samples.put(id, Collections.unmodifiableList(list)));
        log.info("Face exclusion gallery loaded: {} person(s), {} sample(s){}", samples.size(), sampleCount(),
                skippedModel > 0 ? " (" + skippedModel + " sample(s) from another model skipped)" : "");
    }

    /** Reload one person's samples from the database (after samples were added or removed). */
    public void refreshPerson(Long personId) {
        if (personId == null) {
            return;
        }
        List<FaceMatcher.Sample> list = sampleRepository.findByPersonIdOrderByCreatedAtAsc(personId).stream()
                .filter(r -> r.getEmbedding() != null && sameModel(r.getModel()))
                .map(r -> new FaceMatcher.Sample(r.getId(), EmbeddingCodec.toFloats(r.getEmbedding())))
                .collect(Collectors.toList());
        if (list.isEmpty()) {
            evict(personId);
            return;
        }
        samples.put(personId, Collections.unmodifiableList(list));
    }

    /** Remove one person from the live gallery. */
    public void evict(Long personId) {
        if (personId != null) {
            samples.remove(personId);
        }
    }

    public int size() {
        return samples.size();
    }

    public int sampleCount() {
        return samples.values().stream().mapToInt(List::size).sum();
    }

    public boolean isEmpty() {
        return samples.isEmpty();
    }

    /** A point-in-time copy for matching (the per-person lists are immutable). */
    public Map<Long, List<FaceMatcher.Sample>> snapshot() {
        return new HashMap<>(samples);
    }

    /** One person's samples (empty when not in the gallery). */
    public List<FaceMatcher.Sample> samplesOf(Long personId) {
        List<FaceMatcher.Sample> list = personId == null ? null : samples.get(personId);
        return list != null ? list : List.of();
    }

    /**
     * Best-matching excluded person for a probe embedding, or empty when the gallery is empty or the
     * probe is unusable. The caller decides whether the score clears the exclusion threshold.
     */
    public Optional<FaceMatcher.Candidate> bestMatch(float[] probe, FaceMatcher.Aggregation aggregation) {
        if (probe == null || probe.length == 0 || samples.isEmpty()) {
            return Optional.empty();
        }
        List<FaceMatcher.Candidate> ranked = FaceMatcher.rank(probe, snapshot(), aggregation, 1);
        return ranked.isEmpty() ? Optional.empty() : Optional.of(ranked.get(0));
    }

    private boolean sameModel(String rowModel) {
        return rowModel == null || rowModel.isBlank() || rowModel.equalsIgnoreCase(model);
    }
}
