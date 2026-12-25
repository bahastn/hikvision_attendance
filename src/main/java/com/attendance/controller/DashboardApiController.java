package com.attendance.controller;

import com.attendance.dto.ApiResponse;
import com.attendance.entity.AppUser;
import com.attendance.repository.AppUserRepository;
import com.attendance.security.AccessControlService;
import com.attendance.security.AuthenticatedOnly;
import com.attendance.security.GroupScope;
import com.attendance.security.RequiresPermission;
import com.attendance.service.DashboardService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

import static com.attendance.security.AppModule.ATTENDANCE;
import static com.attendance.security.AppModule.LEAVES;
import static com.attendance.security.PermissionAction.VIEW;

/**
 * Data behind the HR dashboard widgets, plus per-user widget layout persistence.
 *
 * <p>Data endpoints are gated on the module they read (ATTENDANCE / LEAVES, VIEW) and scoped to the
 * caller's visible employee groups. The layout endpoints are a personal preference, so they are
 * gated only on being signed in and always operate on the current user's own row.
 */
@RestController
@RequestMapping("/api/dashboard")
@RequiredArgsConstructor
@Slf4j
public class DashboardApiController {

    private final DashboardService dashboardService;
    private final AccessControlService access;
    private final AppUserRepository appUserRepository;
    private final ObjectMapper objectMapper;

    @GetMapping("/overview")
    @RequiresPermission(module = ATTENDANCE, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> overview() {
        GroupScope scope = access.scope(ATTENDANCE, VIEW);
        return ResponseEntity.ok(ApiResponse.success(dashboardService.getOverview(scope)));
    }

    /**
     * Named employee list behind a status tile (present/inwork/checkedout/late/absent/onleave/overtime/total).
     * With {@code to} after {@code date} the list covers that whole period, one row per employee per day.
     */
    @GetMapping("/status/{key}")
    @RequiresPermission(module = ATTENDANCE, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> statusList(
            @PathVariable String key,
            @RequestParam(required = false) String groupId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        GroupScope scope = access.scope(ATTENDANCE, VIEW);
        if (date != null && to != null && !to.equals(date)) {
            return ResponseEntity.ok(ApiResponse.success(dashboardService.getStatusRange(scope, key, groupId, date, to)));
        }
        return ResponseEntity.ok(ApiResponse.success(dashboardService.getStatusList(scope, key, groupId, date)));
    }

    /**
     * One row of status counts per visible employee group (dashboard group rows / report summary).
     * {@code date} defaults to today.
     */
    @GetMapping("/groups")
    @RequiresPermission(module = ATTENDANCE, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> groups(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        GroupScope scope = access.scope(ATTENDANCE, VIEW);
        return ResponseEntity.ok(ApiResponse.success(dashboardService.getGroupsOverview(scope, date)));
    }

    @GetMapping("/attendance-series")
    @RequiresPermission(module = ATTENDANCE, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> attendanceSeries(
            @RequestParam(required = false, defaultValue = "week") String period) {
        GroupScope scope = access.scope(ATTENDANCE, VIEW);
        return ResponseEntity.ok(ApiResponse.success(dashboardService.getAttendanceSeries(scope, period)));
    }

    @GetMapping("/overtime")
    @RequiresPermission(module = ATTENDANCE, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> overtime(
            @RequestParam(required = false) String department,
            @RequestParam(required = false, defaultValue = "week") String period) {
        GroupScope scope = access.scope(ATTENDANCE, VIEW);
        return ResponseEntity.ok(ApiResponse.success(dashboardService.getOvertime(scope, department, period)));
    }

    @GetMapping("/leave-overview")
    @RequiresPermission(module = LEAVES, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> leaveOverview(
            @RequestParam(required = false, defaultValue = "week") String period) {
        GroupScope scope = access.scope(LEAVES, VIEW);
        return ResponseEntity.ok(ApiResponse.success(dashboardService.getLeaveOverview(scope, period)));
    }

    // ---------------------------------------------------------------- per-user layout

    /** The signed-in user's saved widget layout, or {@code layout: null} to use the default. */
    @GetMapping("/layout")
    @AuthenticatedOnly
    public ResponseEntity<ApiResponse<Map<String, Object>>> getLayout() {
        Map<String, Object> out = new HashMap<>();
        Object layout = null;
        AppUser me = currentUser();
        if (me != null && me.getDashboardLayout() != null && !me.getDashboardLayout().isBlank()) {
            try {
                layout = objectMapper.readValue(me.getDashboardLayout(), Object.class);
            } catch (Exception e) {
                log.warn("Could not parse stored dashboard layout for {}: {}",
                        me.getUsername(), e.getMessage());
            }
        }
        out.put("layout", layout);
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    /** Save the signed-in user's widget layout. Body: {@code {"layout": [...]}}. */
    @PutMapping("/layout")
    @AuthenticatedOnly
    public ResponseEntity<ApiResponse<Void>> saveLayout(@RequestBody Map<String, Object> body) {
        AppUser me = currentUser();
        if (me == null) {
            return ResponseEntity.ok(ApiResponse.<Void>error("No current user"));
        }
        Object layout = body == null ? null : body.get("layout");
        try {
            me.setDashboardLayout(layout == null ? null : objectMapper.writeValueAsString(layout));
            appUserRepository.save(me);
            return ResponseEntity.ok(ApiResponse.success("Layout saved", null));
        } catch (Exception e) {
            log.warn("Could not save dashboard layout for {}: {}", me.getUsername(), e.getMessage());
            return ResponseEntity.ok(ApiResponse.<Void>error("Could not save layout"));
        }
    }

    private AppUser currentUser() {
        String username = access.currentUsername();
        if (username == null) return null;
        return appUserRepository.findByUsernameIgnoreCase(username).orElse(null);
    }
}
