package com.attendance.service;

import com.attendance.entity.AppSetting;
import com.attendance.repository.AppSettingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Face-recognition settings that can be changed live from the Settings page. Today that is the
 * camera similarity threshold: camera matches below it are ignored (no attendance recorded).
 * The saved value lives in {@code app_settings}; without one, attendance.similarity.threshold applies.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RecognitionSettingsService {

    public static final String SIMILARITY_THRESHOLD_KEY = "attendance.similarity.threshold";
    public static final double MIN_THRESHOLD = 50;
    public static final double MAX_THRESHOLD = 100;

    private final AppSettingRepository repository;

    @Value("${attendance.similarity.threshold:85}")
    private double defaultSimilarityThreshold;

    /** Cached current value; null until first read (the face pipeline calls this for every event). */
    private volatile Double cachedThreshold;

    /** Guards the first DB read against a concurrent save (so a slow read cannot overwrite a newer value). */
    private final Object lock = new Object();

    /** Camera similarity threshold in percent (0–100). */
    public double getSimilarityThreshold() {
        Double cached = cachedThreshold;
        if (cached != null) {
            return cached;
        }
        synchronized (lock) {
            if (cachedThreshold != null) {
                return cachedThreshold;
            }
            try {
                double value = repository.findById(SIMILARITY_THRESHOLD_KEY)
                        .map(AppSetting::getValue)
                        .map(Double::parseDouble)
                        .orElse(defaultSimilarityThreshold);
                cachedThreshold = value; // cache only after a successful read
                return value;
            } catch (NumberFormatException e) {
                log.warn("Saved similarity threshold is not a number, using default {}%", defaultSimilarityThreshold);
                cachedThreshold = defaultSimilarityThreshold;
                return defaultSimilarityThreshold;
            } catch (Exception e) {
                // Database hiccup: use the default for now and try again on the next call.
                log.warn("Could not read saved similarity threshold, using default {}% for now: {}",
                        defaultSimilarityThreshold, e.getMessage());
                return defaultSimilarityThreshold;
            }
        }
    }

    /** The application.properties default, shown on the Settings page. */
    public double getDefaultSimilarityThreshold() {
        return defaultSimilarityThreshold;
    }

    @Transactional
    public double setSimilarityThreshold(double percent, String username) {
        if (Double.isNaN(percent) || percent < MIN_THRESHOLD || percent > MAX_THRESHOLD) {
            throw new IllegalArgumentException("Similarity threshold must be between "
                    + (int) MIN_THRESHOLD + " and " + (int) MAX_THRESHOLD + "%");
        }
        AppSetting setting = repository.findById(SIMILARITY_THRESHOLD_KEY)
                .orElseGet(() -> AppSetting.builder().key(SIMILARITY_THRESHOLD_KEY).build());
        setting.setValue(String.valueOf(percent));
        setting.setUpdatedBy(username);
        repository.save(setting);
        // Apply only once the value is really stored (a rolled-back save must not change the live value).
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    synchronized (lock) {
                        cachedThreshold = percent;
                    }
                }
            });
        } else {
            synchronized (lock) {
                cachedThreshold = percent;
            }
        }
        log.info("Face similarity threshold set to {}% by {}", percent, username);
        return percent;
    }
}
