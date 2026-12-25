package com.attendance.repository;

import com.attendance.entity.FaceExclusionPerson;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface FaceExclusionPersonRepository extends JpaRepository<FaceExclusionPerson, Long> {

    List<FaceExclusionPerson> findAllByOrderByLabelAsc();
}
