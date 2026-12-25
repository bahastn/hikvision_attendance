package com.attendance.repository;

import com.attendance.entity.CameraPhoto;
import com.attendance.entity.Employee;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@ActiveProfiles("test")
class CameraPhotoRepositoryTest {

    @Autowired
    private CameraPhotoRepository repository;

    @Autowired
    private EmployeeRepository employeeRepository;

    private final LocalDateTime base = LocalDateTime.of(2026, 12, 20, 8, 0);

    @BeforeEach
    void setUp() {
        Employee ali = employeeRepository.save(Employee.builder()
                .employeeId("EMP-001").fullName("Ali Hassan").fullNameKurdish("عەلی حەسەن").isActive(true).build());
        repository.save(photo("k1", base, true, ali, "Ali H", "EMP-001", 1L));
        repository.save(photo("k2", base.plusHours(2), true, null, "Sara Ahmed", "EMP-002", 2L));
        repository.save(photo("u1", base.plusHours(4), false, null, null, null, 1L));
        repository.save(photo("u2", base.minusDays(2), false, null, null, null, 2L));
        repository.flush();
    }

    private CameraPhoto photo(String key, LocalDateTime time, boolean known, Employee e, String name,
                              String code, Long cameraId) {
        return CameraPhoto.builder().sourceKey(key).captureTime(time).known(known).employee(e)
                .personName(name).employeeCode(code).cameraId(cameraId).cameraName("Cam " + cameraId)
                .snapPath("2026-12-20/" + cameraId + "/" + key + ".jpg").build();
    }

    private List<String> keys(String status, String name, String employeeId, LocalDateTime from,
                              LocalDateTime to, Long cameraId) {
        return repository.findAll(CameraPhotoRepository.filter(from, to, status, name, employeeId, cameraId),
                        PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "captureTime")))
                .map(CameraPhoto::getSourceKey).getContent();
    }

    @Test
    void filtersByStatus() {
        assertThat(keys("all", null, null, null, null, null)).containsExactly("u1", "k2", "k1", "u2");
        assertThat(keys("known", null, null, null, null, null)).containsExactly("k2", "k1");
        assertThat(keys("UNKNOWN", null, null, null, null, null)).containsExactly("u1", "u2");
    }

    @Test
    void filtersByNameIncludingEmployeeNames() {
        assertThat(keys(null, "sara", null, null, null, null)).containsExactly("k2");
        assertThat(keys(null, "hassan", null, null, null, null)).containsExactly("k1");
        assertThat(keys(null, "عەلی", null, null, null, null)).containsExactly("k1");
        assertThat(keys(null, "100%", null, null, null, null)).isEmpty();
    }

    @Test
    void filtersByEmployeeIdCaseInsensitive() {
        assertThat(keys(null, null, "emp-00", null, null, null)).containsExactly("k2", "k1");
        assertThat(keys(null, null, "emp-002", null, null, null)).containsExactly("k2");
    }

    @Test
    void filtersByDateRangeAndCamera() {
        assertThat(keys(null, null, null, base, base.plusHours(3), null)).containsExactly("k2", "k1");
        assertThat(keys(null, null, null, base.minusHours(1), null, 1L)).containsExactly("u1", "k1");
        assertThat(keys("unknown", null, null, base.minusDays(3), base.minusDays(1), null)).containsExactly("u2");
        assertThat(repository.countByKnown(false)).isEqualTo(2);
        assertThat(repository.existsBySourceKey("k1")).isTrue();
    }

    /** Direction filter: the role stored with the photo, or (old photos) the camera's current role. */
    @Test
    void filtersByDirection() {
        CameraPhoto in = photo("d1", base.plusHours(6), false, null, null, null, 1L);
        in.setDirectionRole("CHECK_IN");
        CameraPhoto out = photo("d2", base.plusHours(7), false, null, null, null, 1L);
        out.setDirectionRole("CHECK_OUT");
        repository.save(in);
        repository.save(out);
        repository.flush();

        // Stored role only: the photos from setUp() have none and no camera currently has the role.
        assertThat(keysOfDirection("CHECK_IN", null)).containsExactly("d1");
        assertThat(keysOfDirection("CHECK_OUT", List.of())).containsExactly("d2");
        // Camera 2 is a check-out camera now: its old photos (no stored role) count as check-out,
        // while camera 1's stored CHECK_IN photo is not affected by any later role change.
        assertThat(keysOfDirection("CHECK_OUT", List.of(2L))).containsExactly("d2", "k2", "u2");
        assertThat(keysOfDirection("CHECK_OUT", List.of(1L))).containsExactly("d2", "u1", "k1");
        assertThat(keysOfDirection("AUTO", null)).isEmpty();
    }

    /** A photo that was added as an employee afterwards counts as known. */
    @Test
    void photoLinkedToEmployeeCountsAsKnown() {
        Employee sara = employeeRepository.save(Employee.builder()
                .employeeId("EMP-009").fullName("Sara New").isActive(true).build());
        repository.save(photo("e1", base.plusHours(8), false, sara, "Sara New", "EMP-009", 1L));
        repository.flush();
        assertThat(keys("known", null, null, null, null, null)).containsExactly("e1", "k2", "k1");
        assertThat(keys("unknown", null, null, null, null, null)).containsExactly("u1", "u2");
    }

    private List<String> keysOfDirection(String direction, List<Long> fallbackCameraIds) {
        return repository.findAll(CameraPhotoRepository.filter(null, null, null, null, null, null,
                                direction, fallbackCameraIds),
                        PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "captureTime")))
                .map(CameraPhoto::getSourceKey).getContent();
    }
}
