package com.attendance.repository;

import com.attendance.entity.CameraPhoto;
import com.attendance.entity.Employee;
import jakarta.persistence.LockModeType;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Repository
public interface CameraPhotoRepository extends JpaRepository<CameraPhoto, Long>, JpaSpecificationExecutor<CameraPhoto> {

    boolean existsBySourceKey(String sourceKey);

    /** Row-locked read, so two "add as employee" requests for the same photo cannot both proceed. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from CameraPhoto p where p.id = :id")
    Optional<CameraPhoto> findByIdForUpdate(@Param("id") Long id);

    long countByKnown(boolean known);

    /** Cache a capture's probe embedding (its own short transaction; no long-held connection). */
    @Transactional
    @Modifying
    @Query("update CameraPhoto p set p.embedding = :embedding, p.embeddingModel = :model where p.id = :id")
    void updateEmbedding(@Param("id") Long id, @Param("embedding") byte[] embedding, @Param("model") String model);

    /** True when a photo with this kind of source key exists for the camera in the time range. */
    boolean existsByCameraIdAndCaptureTimeBetweenAndSourceKeyStartingWith(Long cameraId, LocalDateTime from,
                                                                          LocalDateTime to, String keyPrefix);

    /** True when this camera already has a photo of that person (employee code) in the time range. */
    boolean existsByCameraIdAndEmployeeCodeAndCaptureTimeBetween(Long cameraId, String employeeCode,
                                                                 LocalDateTime from, LocalDateTime to);

    /** Capture times of the camera's photos in the range whose source key does NOT start with the prefix. */
    @Query("select p.captureTime from CameraPhoto p where p.cameraId = :cameraId "
            + "and p.captureTime >= :from and p.captureTime <= :to and p.sourceKey not like concat(:keyPrefix, '%')")
    List<LocalDateTime> findCaptureTimesExcludingKeyPrefix(@Param("cameraId") Long cameraId,
                                                           @Param("from") LocalDateTime from,
                                                           @Param("to") LocalDateTime to,
                                                           @Param("keyPrefix") String keyPrefix);

    /** Capture times of the camera's photos in the range whose source key starts with the prefix. */
    @Query("select p.captureTime from CameraPhoto p where p.cameraId = :cameraId "
            + "and p.captureTime >= :from and p.captureTime <= :to and p.sourceKey like concat(:keyPrefix, '%')")
    List<LocalDateTime> findCaptureTimesByKeyPrefix(@Param("cameraId") Long cameraId,
                                                    @Param("from") LocalDateTime from,
                                                    @Param("to") LocalDateTime to,
                                                    @Param("keyPrefix") String keyPrefix);

    long countByCaptureTimeGreaterThanEqual(LocalDateTime from);

    /** Unknown (unmatched, un-enrolled) photos since a time, newest first; paged to bound the scan. */
    List<CameraPhoto> findByKnownFalseAndEmployeeIsNullAndCaptureTimeGreaterThanEqualOrderByCaptureTimeDesc(
            LocalDateTime from, org.springframework.data.domain.Pageable pageable);

    @Query("select p.sourceKey from CameraPhoto p where p.cameraId = :cameraId "
            + "and p.captureTime >= :from and p.captureTime <= :to")
    List<String> findSourceKeys(@Param("cameraId") Long cameraId,
                                @Param("from") LocalDateTime from,
                                @Param("to") LocalDateTime to);

    /**
     * Search filter. Built with the Criteria API so absent filters are simply left out (no
     * "could not determine data type of parameter" problems with null parameters on PostgreSQL).
     *
     * @param status     "known", "unknown" or anything else / null for all
     * @param name       case-insensitive "contains" on the camera person name and the employee's
     *                   English / Kurdish full name
     * @param employeeId case-insensitive "contains" on the employee code
     */
    static Specification<CameraPhoto> filter(LocalDateTime from, LocalDateTime to, String status,
                                             String name, String employeeId, Long cameraId) {
        return filter(from, to, status, name, employeeId, cameraId, null, null);
    }

    /**
     * Same as {@link #filter(LocalDateTime, LocalDateTime, String, String, String, Long)}, plus the
     * check-in / check-out filter.
     *
     * @param direction         CHECK_IN, CHECK_OUT or AUTO (null = no direction filter): photos whose
     *                          stored camera role is that value
     * @param fallbackCameraIds cameras that have that role NOW; used only for old photos that have
     *                          no stored role (null / empty = such photos never match)
     */
    static Specification<CameraPhoto> filter(LocalDateTime from, LocalDateTime to, String status,
                                             String name, String employeeId, Long cameraId,
                                             String direction, Collection<Long> fallbackCameraIds) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (direction != null) {
                Predicate stored = cb.equal(root.get("directionRole"), direction);
                if (fallbackCameraIds == null || fallbackCameraIds.isEmpty()) {
                    predicates.add(stored);
                } else {
                    predicates.add(cb.or(stored, cb.and(cb.isNull(root.get("directionRole")),
                            root.get("cameraId").in(fallbackCameraIds))));
                }
            }
            if (from != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("captureTime"), from));
            }
            if (to != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("captureTime"), to));
            }
            if (status != null) {
                String s = status.trim().toLowerCase(Locale.ROOT);
                // A photo added as an employee later counts as known (it has an employee).
                if (s.equals("known")) {
                    predicates.add(cb.or(cb.isTrue(root.get("known")), cb.isNotNull(root.get("employee"))));
                } else if (s.equals("unknown")) {
                    predicates.add(cb.and(cb.isFalse(root.get("known")), cb.isNull(root.get("employee"))));
                }
            }
            if (cameraId != null) {
                predicates.add(cb.equal(root.get("cameraId"), cameraId));
            }
            if (name != null && !name.isBlank()) {
                String like = "%" + escapeLike(name.trim().toLowerCase(Locale.ROOT)) + "%";
                Join<CameraPhoto, Employee> employee = root.join("employee", JoinType.LEFT);
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("personName")), like, '\\'),
                        cb.like(cb.lower(employee.get("fullName")), like, '\\'),
                        cb.like(cb.lower(employee.get("fullNameKurdish")), like, '\\')));
            }
            if (employeeId != null && !employeeId.isBlank()) {
                String like = "%" + escapeLike(employeeId.trim().toLowerCase(Locale.ROOT)) + "%";
                predicates.add(cb.like(cb.lower(root.get("employeeCode")), like, '\\'));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
