package com.attendance.controller;

import com.attendance.dto.ApiResponse;
import com.attendance.security.AccessControlService;
import com.attendance.security.RequiresPermission;
import com.attendance.service.RecognitionSettingsService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.attendance.security.AppModule.SETTINGS;
import static com.attendance.security.PermissionAction.MODIFY;
import static com.attendance.security.PermissionAction.VIEW;

/** Settings that can be changed live from the Settings page. */
@RestController
@RequestMapping("/api/settings")
@RequiredArgsConstructor
public class SettingsRestController {

    private final RecognitionSettingsService recognitionSettings;
    private final AccessControlService access;

    @GetMapping("/recognition")
    @RequiresPermission(module = SETTINGS, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> getRecognition() {
        return ResponseEntity.ok(ApiResponse.success(recognitionBody()));
    }

    /** Body: {@code {"similarityThreshold": 85}} (percent, 50–100). Applies immediately. */
    @PutMapping("/recognition")
    @RequiresPermission(module = SETTINGS, action = MODIFY)
    public ResponseEntity<ApiResponse<Map<String, Object>>> updateRecognition(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("similarityThreshold");
        double value;
        try {
            value = raw instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(raw).trim());
        } catch (Exception e) {
            return ResponseEntity.ok(ApiResponse.error("Similarity threshold must be a number"));
        }
        try {
            recognitionSettings.setSimilarityThreshold(value, access.currentUsername());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        }
        return ResponseEntity.ok(ApiResponse.success("Settings saved", recognitionBody()));
    }

    private Map<String, Object> recognitionBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("similarityThreshold", recognitionSettings.getSimilarityThreshold());
        body.put("defaultSimilarityThreshold", recognitionSettings.getDefaultSimilarityThreshold());
        body.put("min", RecognitionSettingsService.MIN_THRESHOLD);
        body.put("max", RecognitionSettingsService.MAX_THRESHOLD);
        return body;
    }
}
