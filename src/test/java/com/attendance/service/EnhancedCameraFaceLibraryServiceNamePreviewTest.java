package com.attendance.service;

import com.attendance.dto.ImportPreview;
import com.attendance.entity.CameraConfig;
import com.attendance.entity.Employee;
import com.attendance.repository.CameraConfigRepository;
import com.attendance.repository.EmployeeCameraTargetRepository;
import com.attendance.repository.EmployeeRepository;
import com.attendance.repository.SyncHistoryRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EnhancedCameraFaceLibraryServiceNamePreviewTest {

    @Test
    void previewAcceptsTrimmedCaseInsensitiveEnglishOrKurdishName() {
        CameraConfigRepository cameraRepository = mock(CameraConfigRepository.class);
        EmployeeRepository employeeRepository = mock(EmployeeRepository.class);
        HikvisionIsapiClient isapiClient = mock(HikvisionIsapiClient.class);
        EnhancedCameraFaceLibraryService service = new EnhancedCameraFaceLibraryService(
                cameraRepository,
                employeeRepository,
                mock(EmployeeCameraTargetRepository.class),
                mock(SyncHistoryRepository.class),
                isapiClient);

        CameraConfig camera = CameraConfig.builder()
                .id(1L)
                .cameraName("Camera 1")
                .isActive(true)
                .build();
        Employee employee = Employee.builder()
                .id(7L)
                .employeeId("E1")
                .fullName("Awni Hamad Ali")
                .fullNameKurdish("عونی حمد علی")
                .isActive(true)
                .build();
        when(cameraRepository.findById(1L)).thenReturn(Optional.of(camera));
        when(employeeRepository.findAll()).thenReturn(List.of(employee));
        when(isapiClient.searchFaceLibrary(camera, null, 0)).thenReturn(List.of(
                new HikvisionIsapiClient.FaceLibPerson("kurdish", "  عونی حمد علی  ", "E1"),
                new HikvisionIsapiClient.FaceLibPerson("english", "aWnI hAmAd aLi", "E1"),
                new HikvisionIsapiClient.FaceLibPerson("different", "Someone Else", "E1")));

        ImportPreview preview = service.previewSync(1L);

        assertThat(preview.getExistingPeople())
                .extracting(ImportPreview.CameraFacePersonDTO::getPid)
                .containsExactly("kurdish", "english");
        assertThat(preview.getConflicts())
                .extracting(ImportPreview.CameraFacePersonDTO::getPid)
                .containsExactly("different");
    }
}
