package com.attendance.repository;

import com.attendance.entity.CameraConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface CameraConfigRepository extends JpaRepository<CameraConfig, Long> {

    List<CameraConfig> findByIsActiveTrue();

    Optional<CameraConfig> findByCameraName(String cameraName);

    List<CameraConfig> findByIsConnectedTrue();

    // Targeted updates for the background pollers. They hold a camera object for a while (a whole
    // poll, or as long as an event stream stays open), so saving that object would write every
    // column back and silently undo an edit made meanwhile - e.g. the camera's check-in / check-out role.

    @Modifying
    @Transactional
    @Query("UPDATE CameraConfig c SET c.isConnected = :connected, c.lastSync = :lastSync WHERE c.id = :id")
    int updateConnection(@Param("id") Long id, @Param("connected") boolean connected,
                         @Param("lastSync") LocalDateTime lastSync);

    @Modifying
    @Transactional
    @Query("UPDATE CameraConfig c SET c.isConnected = false WHERE c.id = :id")
    int markDisconnected(@Param("id") Long id);

    @Modifying
    @Transactional
    @Query("UPDATE CameraConfig c SET c.lastSync = :t, c.lastLibrarySync = :t WHERE c.id = :id")
    int updateSyncTimes(@Param("id") Long id, @Param("t") LocalDateTime t);

    @Modifying
    @Transactional
    @Query("UPDATE CameraConfig c SET c.lastLibrarySync = :t WHERE c.id = :id")
    int updateLastLibrarySync(@Param("id") Long id, @Param("t") LocalDateTime t);

    @Modifying
    @Transactional
    @Query("UPDATE CameraConfig c SET c.lastMatchTime = :lastMatchTime WHERE c.id = :id")
    int updateLastMatchTime(@Param("id") Long id, @Param("lastMatchTime") LocalDateTime lastMatchTime);
}
