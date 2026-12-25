package com.attendance.controller;

import com.attendance.dto.ApiResponse;
import com.attendance.dto.FaceExclusionPersonDTO;
import com.attendance.security.RequiresPermission;
import com.attendance.service.FaceExclusionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.attendance.security.AppModule.FACE_EXCLUSION;
import static com.attendance.security.PermissionAction.MODIFY;
import static com.attendance.security.PermissionAction.VIEW;

/**
 * Exclusion library API: people who work in front of the cameras and should never fill the face
 * library. Every endpoint is gated by the {@code FACE_EXCLUSION} module; viewing needs VIEW, any
 * change needs MODIFY. Super admins hold both.
 */
@RestController
@RequestMapping("/api/face-exclusions")
@RequiredArgsConstructor
@Slf4j
public class FaceExclusionRestController {

    private final FaceExclusionService exclusionService;

    // ---- People ---------------------------------------------------------------------------------

    @GetMapping("/persons")
    @RequiresPermission(module = FACE_EXCLUSION, action = VIEW)
    public ResponseEntity<ApiResponse<List<FaceExclusionPersonDTO>>> listPersons() {
        return ResponseEntity.ok(ApiResponse.success(exclusionService.listPersons()));
    }

    @GetMapping("/persons/{id}")
    @RequiresPermission(module = FACE_EXCLUSION, action = VIEW)
    public ResponseEntity<ApiResponse<FaceExclusionPersonDTO>> getPerson(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.success(exclusionService.getPerson(id)));
    }

    @PostMapping("/persons")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<FaceExclusionPersonDTO>> createPerson(
            @RequestParam String label,
            @RequestParam(required = false) String note) {
        try {
            FaceExclusionPersonDTO dto = exclusionService.createPerson(label, note, currentUser());
            return ResponseEntity.ok(ApiResponse.success(dto));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/persons/{id}")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<FaceExclusionPersonDTO>> updatePerson(
            @PathVariable Long id,
            @RequestParam String label,
            @RequestParam(required = false) String note) {
        try {
            return ResponseEntity.ok(ApiResponse.success(exclusionService.updatePerson(id, label, note, currentUser())));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/persons/{id}")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<Void>> deletePerson(@PathVariable Long id) {
        try {
            exclusionService.deletePerson(id);
            return ResponseEntity.ok(ApiResponse.success(null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        }
    }

    // ---- Samples --------------------------------------------------------------------------------

    @PostMapping("/persons/{id}/samples")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<FaceExclusionService.AddOutcome>> addSample(
            @PathVariable Long id, @RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.error("No photo provided"));
        }
        try {
            FaceExclusionService.AddOutcome outcome = exclusionService.addUploadedSample(id, file.getBytes(), currentUser());
            return outcome.accepted()
                    ? ResponseEntity.ok(ApiResponse.success(outcome.message(), outcome))
                    : ResponseEntity.ok(ApiResponse.error(outcome.message()));
        } catch (IOException e) {
            return ResponseEntity.ok(ApiResponse.error("Could not read the photo: " + e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/persons/{id}/samples/{sampleId}")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<Void>> deleteSample(@PathVariable Long id, @PathVariable Long sampleId) {
        try {
            exclusionService.deleteSample(id, sampleId);
            return ResponseEntity.ok(ApiResponse.success(null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        }
    }

    // ---- Exclude from a capture -----------------------------------------------------------------

    /**
     * Exclude the person in an unknown capture (Camera Photos archive id). Either adds the capture to
     * an existing excluded person ({@code personId}) or creates one from {@code label} first; may then
     * remove similar captures from the last {@code removeSimilarDays} days.
     */
    @PostMapping("/from-capture/{captureId}")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<Map<String, Object>>> excludeFromCapture(
            @PathVariable Long captureId,
            @RequestParam(required = false) Long personId,
            @RequestParam(required = false) String label,
            @RequestParam(required = false) String note,
            @RequestParam(required = false, defaultValue = "false") boolean removeSimilar,
            @RequestParam(required = false, defaultValue = "0") int removeSimilarDays) {
        try {
            Long targetPerson = personId;
            boolean created = false;
            if (targetPerson == null) {
                targetPerson = exclusionService.createPerson(label, note, currentUser()).getId();
                created = true;
            }
            FaceExclusionService.AddOutcome outcome = exclusionService.addFromCapture(targetPerson, captureId, currentUser());
            if (!outcome.accepted()) {
                return ResponseEntity.ok(ApiResponse.error(outcome.message()));
            }
            int removed = removeSimilar ? exclusionService.removeSimilarCaptures(targetPerson, removeSimilarDays) : 0;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("personId", targetPerson);
            body.put("personCreated", created);
            body.put("removedCount", removed);
            body.put("person", exclusionService.getPerson(targetPerson));
            return ResponseEntity.ok(ApiResponse.success(body));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        }
    }

    /** Remove similar captures for an existing excluded person on demand. */
    @PostMapping("/persons/{id}/remove-similar")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<Map<String, Object>>> removeSimilar(
            @PathVariable Long id, @RequestParam(required = false, defaultValue = "0") int days) {
        int removed = exclusionService.removeSimilarCaptures(id, days);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("removedCount", removed);
        return ResponseEntity.ok(ApiResponse.success(body));
    }

    private static String currentUser() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null ? auth.getName() : null;
    }
}
