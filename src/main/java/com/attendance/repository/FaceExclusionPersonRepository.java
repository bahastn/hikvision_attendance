package com.attendance.repository;

import com.attendance.entity.FaceExclusionPerson;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface FaceExclusionPersonRepository extends JpaRepository<FaceExclusionPerson, Long> {

    List<FaceExclusionPerson> findAllByOrderByLabelAsc();

    /** Match an existing excluded person by label, case-insensitively (label is already trimmed). */
    Optional<FaceExclusionPerson> findFirstByLabelIgnoreCase(String label);
}
