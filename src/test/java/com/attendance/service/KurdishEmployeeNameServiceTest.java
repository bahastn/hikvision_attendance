package com.attendance.service;

import com.attendance.dto.FaceCaptureDTO;
import com.attendance.dto.FaceMatchRecordDTO;
import com.attendance.dto.FaceMatchSyncResult;
import com.attendance.entity.Employee;
import com.attendance.entity.FaceCapture;
import com.attendance.entity.FaceMatchRecord;
import com.attendance.repository.CameraConfigRepository;
import com.attendance.repository.EmployeeCameraTargetRepository;
import com.attendance.repository.EmployeeRepository;
import com.attendance.repository.FaceCaptureRepository;
import com.attendance.repository.FaceMatchRecordRepository;
import com.attendance.repository.FaceReviewOutcomeRepository;
import com.attendance.repository.SyncHistoryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KurdishEmployeeNameServiceTest {

    @Test
    void capturesUseCurrentEmployeeNamesWithOneBatchLookup() {
        FaceCaptureRepository captureRepository = mock(FaceCaptureRepository.class);
        EmployeeRepository employeeRepository = mock(EmployeeRepository.class);
        FaceCaptureService service = new FaceCaptureService(
                captureRepository,
                mock(EmployeeService.class),
                mock(FaceEnrollmentService.class),
                mock(AttendanceService.class),
                employeeRepository,
                mock(ApplicationEventPublisher.class),
                mock(FaceReviewOutcomeRepository.class),
                mock(com.attendance.repository.CameraConfigRepository.class),
                mock(com.attendance.repository.FaceMatchRecordRepository.class),
                mock(CameraPhotoService.class));

        FaceCapture capture = FaceCapture.builder()
                .id(1L)
                .matchedEmployeeId("E1")
                .matchedEmployeeName("Old matched name")
                .candidateEmployeeId("E2")
                .candidateEmployeeName("Old candidate name")
                .alternativeEmployeeId("E3")
                .alternativeEmployeeName("Old alternative name")
                .capturedAt(LocalDateTime.now())
                .expiresAt(LocalDateTime.now().plusHours(1))
                .reviewStatus(FaceCapture.ReviewStatus.PENDING_REVIEW)
                .build();
        when(captureRepository.findByExpiresAtAfterOrderByCapturedAtDesc(any())).thenReturn(List.of(capture));
        when(employeeRepository.findByEmployeeIdIn(any())).thenReturn(List.of(
                employee("E1", "Current matched", "عونی حمد علی"),
                employee("E2", "Current candidate", "هێمن محەمەد"),
                employee("E3", "Current alternative", "سارا ئەحمەد")));

        List<FaceCaptureDTO> result = service.listActiveCaptures(null);

        assertThat(result).hasSize(1);
        FaceCaptureDTO dto = result.get(0);
        assertThat(dto.getMatchedEmployeeName()).isEqualTo("Current matched");
        assertThat(dto.getMatchedEmployeeNameKurdish()).isEqualTo("عونی حمد علی");
        assertThat(dto.getCandidateEmployeeName()).isEqualTo("Current candidate");
        assertThat(dto.getCandidateEmployeeNameKurdish()).isEqualTo("هێمن محەمەد");
        assertThat(dto.getAlternativeEmployeeName()).isEqualTo("Current alternative");
        assertThat(dto.getAlternativeEmployeeNameKurdish()).isEqualTo("سارا ئەحمەد");
        verify(employeeRepository).findByEmployeeIdIn(argThat(ids ->
                ids.size() == 3 && ids.containsAll(List.of("E1", "E2", "E3"))));
        verify(employeeRepository, never()).findByEmployeeId(anyString());
    }

    @Test
    void faceMatchDtoUsesCurrentNamesFromDatabaseLink() {
        FaceMatchRecordRepository matchRepository = mock(FaceMatchRecordRepository.class);
        EmployeeRepository employeeRepository = mock(EmployeeRepository.class);
        FaceMatchService service = faceMatchService(matchRepository, employeeRepository);
        FaceMatchRecord record = FaceMatchRecord.builder()
                .id(10L)
                .employeeId(42L)
                .personName("Old camera name")
                .status(FaceMatchRecord.MatchStatus.NEW)
                .matchTime(LocalDateTime.now())
                .build();
        Pageable pageable = PageRequest.of(0, 20);
        when(matchRepository.search(null, null, null, null, null, null, "%awni%", pageable))
                .thenReturn(new PageImpl<>(List.of(record), pageable, 1));
        when(employeeRepository.findById(42L)).thenReturn(Optional.of(
                employee("E42", "Awni Hamad Ali", "عونی حمد علی")));

        Page<FaceMatchRecordDTO> result = service.searchMatches(
                pageable, null, null, null, "Awni", null, null);

        assertThat(result.getContent()).hasSize(1);
        assertThat(result.getContent().get(0).getEmployeeName()).isEqualTo("Awni Hamad Ali");
        assertThat(result.getContent().get(0).getEmployeeNameKurdish()).isEqualTo("عونی حمد علی");
    }

    @Test
    void faceMatchCsvResolvesCertificateAndWritesUtf8KurdishName() {
        FaceMatchRecordRepository matchRepository = mock(FaceMatchRecordRepository.class);
        EmployeeRepository employeeRepository = mock(EmployeeRepository.class);
        FaceMatchService service = faceMatchService(matchRepository, employeeRepository);
        LocalDateTime start = LocalDateTime.of(2026, 1, 1, 0, 0);
        LocalDateTime end = start.plusDays(1);
        FaceMatchRecord record = FaceMatchRecord.builder()
                .id(11L)
                .certificateNumber("E100")
                .personName("Old camera name")
                .similarity(95.5)
                .status(FaceMatchRecord.MatchStatus.NEW)
                .matchTime(start.plusHours(2))
                .build();
        when(matchRepository.findByMatchTimeBetweenOrderByMatchTimeDesc(start, end))
                .thenReturn(List.of(record));
        when(employeeRepository.findByEmployeeId("E100")).thenReturn(Optional.of(
                employee("E100", "Awni Hamad Ali", "عونی حمد علی")));

        FaceMatchSyncResult result = service.downloadMatches(null, start, end, null, "csv");
        String csv = new String(result.getExportData(), StandardCharsets.UTF_8);

        assertThat(result.getExportContentType()).isEqualTo("text/csv; charset=UTF-8");
        assertThat(csv).contains("Employee Name (English),Employee Name (Kurdish)");
        assertThat(csv).contains("Awni Hamad Ali,عونی حمد علی");
    }

    private static FaceMatchService faceMatchService(FaceMatchRecordRepository matchRepository,
                                                      EmployeeRepository employeeRepository) {
        return new FaceMatchService(
                matchRepository,
                employeeRepository,
                mock(CameraConfigRepository.class),
                mock(EmployeeCameraTargetRepository.class),
                mock(SyncHistoryRepository.class),
                mock(HikvisionIsapiClient.class),
                mock(FaceEnrollmentService.class));
    }

    private static Employee employee(String employeeId, String fullName, String fullNameKurdish) {
        return Employee.builder()
                .employeeId(employeeId)
                .fullName(fullName)
                .fullNameKurdish(fullNameKurdish)
                .build();
    }
}
