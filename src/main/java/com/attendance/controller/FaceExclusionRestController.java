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
    public ResponseEntity<ApiResponse<Map<String, Object>>> addSample(
            @PathVariable Long id, @RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(outcomeBody(
                    FaceExclusionService.AddOutcome.reject("NO_IMAGE", "No photo provided"))));
        }
        try {
            FaceExclusionService.AddOutcome outcome = exclusionService.addUploadedSample(id, file.getBytes(), currentUser());
            return ResponseEntity.ok(ApiResponse.success(outcomeBody(outcome)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            log.warn("Adding an exclusion photo to person #{} failed: {}", id, e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.success(outcomeBody(
                    FaceExclusionService.AddOutcome.reject("ERROR", "Could not add the photo: " + e.getMessage()))));
        }
    }

    /** accepted/code/message (+ sample) so the dialog can show the reason and keep itself open. */
    private static Map<String, Object> outcomeBody(FaceExclusionService.AddOutcome outcome) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accepted", outcome.accepted());
        body.put("code", outcome.code());
        body.put("message", outcome.message());
        body.put("sample", outcome.sample());
        return body;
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
     * Exclude the person in an unknown capture (Camera Photos archive id). Adds the capture to an
     * existing excluded person ({@code personId}), to one whose label matches {@code label}, or to a
     * new one — atomically, so a rejected photo leaves no empty person. May then remove similar
     * captures from the last {@code removeSimilarDays} days. Always returns an ApiResponse (never a
     * raw 500): the body carries {@code accepted}/{@code code}/{@code message} so the dialog can show
     * the reason in the user's language and stay open.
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
            FaceExclusionService.CaptureExclusion result =
                    exclusionService.excludeFromCapture(captureId, personId, label, note, currentUser());
            Map<String, Object> body = outcomeBody(result.outcome());
            body.put("personId", result.personId());
            body.put("personCreated", result.personCreated());
            if (result.outcome().accepted()) {
                // "Remove similar" runs in the background so the dialog returns at once; the UI then
                // polls /remove-similar/status for progress and the final count.
                boolean started = removeSimilar && result.personId() != null;
                if (started) {
                    exclusionService.removeSimilarCapturesAsync(result.personId(), removeSimilarDays);
                }
                body.put("removeSimilarStarted", started);
                body.put("person", exclusionService.getPerson(result.personId()));
            } else {
                body.put("removeSimilarStarted", false);
            }
            return ResponseEntity.ok(ApiResponse.success(body));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            log.warn("Excluding capture #{} failed: {}", captureId, e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.success(outcomeBody(
                    FaceExclusionService.AddOutcome.reject("ERROR", "Could not add to the exclusion list: " + e.getMessage()))));
        }
    }

    /** Remove excluded people who have no photos (orphans from older failed attempts). */
    @PostMapping("/cleanup-empty")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<Map<String, Object>>> cleanupEmpty() {
        int removed = exclusionService.deleteEmptyPersons();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("removedCount", removed);
        return ResponseEntity.ok(ApiResponse.success(body));
    }

    /** Start "remove similar captures" for an existing excluded person in the background. */
    @PostMapping("/persons/{id}/remove-similar")
    @RequiresPermission(module = FACE_EXCLUSION, action = MODIFY)
    public ResponseEntity<ApiResponse<FaceExclusionService.RemoveSimilarProgress>> removeSimilar(
            @PathVariable Long id, @RequestParam(required = false, defaultValue = "0") int days) {
        if (!exclusionService.isRemoveSimilarRunning()) {
            exclusionService.removeSimilarCapturesAsync(id, days);
        }
        return ResponseEntity.ok(ApiResponse.success(exclusionService.removeSimilarProgress()));
    }

    /** Progress and final count of the background "remove similar" job. */
    @GetMapping("/remove-similar/status")
    @RequiresPermission(module = FACE_EXCLUSION, action = VIEW)
    public ResponseEntity<ApiResponse<FaceExclusionService.RemoveSimilarProgress>> removeSimilarStatus() {
        return ResponseEntity.ok(ApiResponse.success(exclusionService.removeSimilarProgress()));
    }

    private static String currentUser() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null ? auth.getName() : null;
    }
}
