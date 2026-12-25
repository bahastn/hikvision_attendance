package com.attendance.repository;

import com.attendance.entity.FaceExclusionSample;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface FaceExclusionSampleRepository extends JpaRepository<FaceExclusionSample, Long> {

    List<FaceExclusionSample> findByPersonIdOrderByCreatedAtAsc(Long personId);

    long countByPersonId(Long personId);

    boolean existsBySourceCaptureId(Long sourceCaptureId);

    void deleteByPersonId(Long personId);
}
