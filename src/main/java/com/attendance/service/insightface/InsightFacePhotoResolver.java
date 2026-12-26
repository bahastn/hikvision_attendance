package com.attendance.service.insightface;

import com.attendance.entity.CameraConfig;
import com.attendance.entity.Employee;
import com.attendance.entity.EmployeeCameraTarget;
import com.attendance.repository.CameraConfigRepository;
import com.attendance.repository.EmployeeCameraTargetRepository;
import com.attendance.repository.EmployeeRepository;
import com.attendance.service.HikvisionIsapiClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;

/**
 * Finds a usable face photo for an employee so InsightFace can build their embedding, trying, in
 * order: the enrolled file on disk, the file their {@code faceImageUrl} points to, and finally the
 * photo still stored on a camera (by PID from {@code employee_camera_targets}, else by certificate
 * number). When it has to fetch from a camera it saves the photo as the employee's enrolled file and
 * sets {@code faceImageUrl}, so the next run is a cheap disk read and the photo shows in the UI.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class InsightFacePhotoResolver {

    private final InsightFaceEnrollmentListener enrollmentListener;
    private final FaceSampleService sampleService;
    private final EmployeeCameraTargetRepository targetRepository;
    private final CameraConfigRepository cameraRepository;
    private final EmployeeRepository employeeRepository;
    private final HikvisionIsapiClient isapiClient;

    @Value("${attendance.face-storage-dir:faces}")
    private String faceStorageDir;

    @Value("${attendance.camera.face-lib-id:1}")
    private String faceLibId;

    /** Bytes of a usable photo for the employee, or null when none can be found anywhere. */
    public byte[] resolve(Employee employee) {
        if (employee == null || employee.getId() == null) {
            return null;
        }
        Long id = employee.getId();

        // (1) The enrolled file on disk.
        byte[] enrolled = enrollmentListener.readEnrolledPhoto(id);
        if (enrolled != null && enrolled.length > 0) {
            return enrolled;
        }

        // (2) Whatever faceImageUrl points to (e.g. an "imported_*.jpg" from a camera sync).
        String url = employee.getFaceImageUrl();
        if (url != null && url.startsWith("/faces/")) {
            try {
                byte[] bytes = sampleService.readStoredImage(url);
                if (bytes != null && bytes.length > 0) {
                    return bytes;
                }
            } catch (Exception e) {
                log.debug("faceImageUrl {} for employee {} could not be read: {}", url, id, e.getMessage());
            }
        }

        // (3) The photo still stored on a camera.
        byte[] fromCamera = fetchFromCamera(employee);
        if (fromCamera != null && fromCamera.length > 0) {
            saveAsEnrolled(employee, fromCamera);
            return fromCamera;
        }
        return null;
    }

    private byte[] fetchFromCamera(Employee employee) {
        // Prefer the PIDs we already linked for this employee.
        for (EmployeeCameraTarget target : targetRepository.findByEmployeeId(employee.getId())) {
            CameraConfig camera = target.getCamera();
            if (camera == null || target.getPid() == null || target.getPid().isBlank()) {
                continue;
            }
            Optional<byte[]> pic = safeDownload(camera, target.getPid(), null);
            if (pic.isPresent()) {
                return pic.get();
            }
        }
        // Fall back to a certificate-number lookup on the active cameras.
        String cert = employee.getEmployeeId();
        if (cert != null && !cert.isBlank()) {
            List<CameraConfig> cameras = cameraRepository.findByIsActiveTrue();
            for (CameraConfig camera : cameras) {
                try {
                    Optional<HikvisionIsapiClient.FaceLibPerson> person =
                            isapiClient.findFaceByCertificateNumber(camera, faceLibId, cert);
                    if (person.isPresent()) {
                        Optional<byte[]> pic = safeDownload(camera, person.get().pid, person.get().picUrl);
                        if (pic.isPresent()) {
                            return pic.get();
                        }
                    }
                } catch (Exception e) {
                    log.debug("Certificate lookup for {} on camera {} failed: {}",
                            cert, camera.getIpAddress(), e.getMessage());
                }
            }
        }
        return null;
    }

    private Optional<byte[]> safeDownload(CameraConfig camera, String pid, String picUrl) {
        try {
            return isapiClient.downloadFacePicture(camera, faceLibId, pid, picUrl);
        } catch (Exception e) {
            log.debug("Face picture download (pid {}) from camera {} failed: {}",
                    pid, camera.getIpAddress(), e.getMessage());
            return Optional.empty();
        }
    }

    private void saveAsEnrolled(Employee employee, byte[] jpeg) {
        try {
            Path dir = Paths.get(faceStorageDir, "enrolled");
            Files.createDirectories(dir);
            Path file = dir.resolve("employee_" + employee.getId() + ".jpg");
            Files.write(file, jpeg);
            String url = "/faces/enrolled/employee_" + employee.getId() + ".jpg";
            if (!url.equals(employee.getFaceImageUrl())) {
                employee.setFaceImageUrl(url);
                employeeRepository.save(employee);
            }
        } catch (Exception e) {
            log.warn("Could not save camera photo as enrolled for employee {}: {}",
                    employee.getEmployeeId(), e.getMessage());
        }
    }
}
