package com.attendance.service;

import com.attendance.entity.AttendanceRecord;
import com.attendance.entity.AttendanceRecord.AttendanceStatus;
import com.attendance.entity.Employee;
import com.attendance.entity.EmployeeGroup;
import com.attendance.entity.Leave;
import com.attendance.entity.Shift;
import com.attendance.repository.AttendanceRecordRepository;
import com.attendance.repository.EmployeeGroupRepository;
import com.attendance.repository.EmployeeRepository;
import com.attendance.repository.LeaveRepository;
import com.attendance.security.GroupScope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Aggregates the numbers behind the HR dashboard widgets. Every query is filtered by the caller's
 * {@link GroupScope} so a user only ever sees totals for the employee groups they may view.
 *
 * <p>Results are returned as plain {@code Map}s (serialized straight to JSON) to avoid a sprawl of
 * one-off DTO classes, matching the style of the existing dashboard widget endpoints.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DashboardService {

    private final EmployeeRepository employeeRepository;
    private final AttendanceRecordRepository attendanceRepository;
    private final LeaveRepository leaveRepository;
    private final AttendanceService attendanceService;
    private final EmployeeGroupRepository employeeGroupRepository;

    /** Hours past which counted time is treated as overtime. */
    private static final double STANDARD_WORK_HOURS = 8.0;

    private static final DateTimeFormatter DAY_LABEL = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH);

    private static final String UNASSIGNED = "Unassigned";

    private static Long groupIdOf(Employee e) {
        return e.getGroup() != null ? e.getGroup().getId() : null;
    }

    private static boolean inScope(GroupScope scope, Employee e) {
        return scope.allows(groupIdOf(e));
    }

    private static boolean isCheckedIn(AttendanceStatus s) {
        return s == AttendanceStatus.PRESENT || s == AttendanceStatus.LATE || s == AttendanceStatus.EARLY_LEAVE;
    }

    /** Percentage of {@code part} out of {@code total}, rounded to a whole number, 0 when total is 0. */
    private static int pct(long part, long total) {
        return total <= 0 ? 0 : (int) Math.round(part * 100.0 / total);
    }

    // ------------------------------------------------------------------ Overview (KPIs + status + lists)

    @Transactional(readOnly = true)
    public Map<String, Object> getOverview(GroupScope scope) {
        LocalDate today = LocalDate.now();

        List<Employee> activeEmployees = employeeRepository.findByIsActiveTrue().stream()
                .filter(e -> inScope(scope, e))
                .toList();
        long totalEmployees = activeEmployees.size();

        LocalDateTime monthStart = today.withDayOfMonth(1).atStartOfDay();
        long newHires = activeEmployees.stream()
                .filter(e -> e.getCreatedAt() != null && !e.getCreatedAt().isBefore(monthStart))
                .count();

        List<AttendanceRecord> todayRecords = scopedRecords(today, scope);

        Set<Long> checkedIn = new HashSet<>();
        Set<Long> lateIds = new HashSet<>();
        Set<Long> inWorkIds = new HashSet<>();
        Set<Long> checkedOutIds = new HashSet<>();
        for (AttendanceRecord r : todayRecords) {
            Long empId = r.getEmployee().getId();
            if (r.getCheckIn() != null && r.getCheckOut() == null) inWorkIds.add(empId);
            if (r.getCheckOut() != null) checkedOutIds.add(empId);
            if (r.getStatus() == null) continue;
            if (isCheckedIn(r.getStatus())) checkedIn.add(empId);
            if (r.getStatus() == AttendanceStatus.LATE) lateIds.add(empId);
        }
        // Someone who came back after leaving is "in work", not "left"; don't double-count them.
        checkedOutIds.removeAll(inWorkIds);
        long lateCount = lateIds.size();
        long presentOnTime = Math.max(0, checkedIn.size() - lateCount);
        long attended = checkedIn.size();
        long inWork = inWorkIds.size();
        long checkedOut = checkedOutIds.size();

        // On leave today (scoped)
        Set<Long> onLeaveIds = new HashSet<>();
        for (Leave l : leaveRepository.findActiveLeavesOnDate(today)) {
            Employee e = l.getEmployee();
            if (e != null && inScope(scope, e)) onLeaveIds.add(e.getId());
        }
        long onLeave = onLeaveIds.size();

        // Absent = expected at work today but with no check-in (scoped).
        long absent = attendanceService.getAbsentEmployeesToday().stream()
                .filter(e -> inScope(scope, e))
                .count();

        // Overtime yesterday vs the day before.
        long overtimeYesterday = overtimeEmployeeCount(today.minusDays(1), scope);
        long overtimeBefore = overtimeEmployeeCount(today.minusDays(2), scope);

        Map<String, Object> kpis = new LinkedHashMap<>();
        kpis.put("totalEmployees", totalEmployees);
        kpis.put("newHiresThisMonth", newHires);
        kpis.put("presentToday", attended);
        kpis.put("presentPct", pct(attended, totalEmployees));
        kpis.put("inWorkNow", inWork);
        kpis.put("inWorkPct", pct(inWork, totalEmployees));
        kpis.put("checkedOutToday", checkedOut);
        kpis.put("checkedOutPct", pct(checkedOut, totalEmployees));
        kpis.put("absentToday", absent);
        kpis.put("absentPct", pct(absent, totalEmployees));
        kpis.put("lateToday", lateCount);
        kpis.put("latePct", pct(lateCount, totalEmployees));
        kpis.put("onLeaveToday", onLeave);
        kpis.put("onLeavePct", pct(onLeave, totalEmployees));
        kpis.put("onOvertimeYesterday", overtimeYesterday);
        kpis.put("overtimeDeltaPct", overtimeBefore <= 0
                ? (overtimeYesterday > 0 ? 100 : 0)
                : (int) Math.round((overtimeYesterday - overtimeBefore) * 100.0 / overtimeBefore));

        Map<String, Object> realtimeStatus = new LinkedHashMap<>();
        realtimeStatus.put("present", presentOnTime);
        realtimeStatus.put("late", lateCount);
        realtimeStatus.put("absent", absent);
        realtimeStatus.put("onLeave", onLeave);
        realtimeStatus.put("inWork", inWork);
        realtimeStatus.put("checkedOut", checkedOut);

        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("kpis", kpis);
        overview.put("realtimeStatus", realtimeStatus);
        overview.put("departmentAttendance", departmentAttendance(activeEmployees, checkedIn));
        overview.put("attendanceByShift", attendanceByShift(activeEmployees, checkedIn));
        overview.put("topLateArrivals", topLateArrivals(todayRecords));
        // Widgets with no backing data yet — rendered as empty-state placeholders.
        overview.put("documentExpiry", Map.of("today", 0, "week", 0, "month", 0));
        overview.put("upcomingBirthdays", List.of());
        overview.put("aiInsights", List.of());
        return overview;
    }

    private List<AttendanceRecord> scopedRecords(LocalDate date, GroupScope scope) {
        return attendanceRepository.findByAttendanceDate(date).stream()
                .filter(r -> r.getEmployee() != null && inScope(scope, r.getEmployee()))
                .toList();
    }

    /** Distinct employees whose counted work on {@code date} exceeds the standard working hours. */
    private long overtimeEmployeeCount(LocalDate date, GroupScope scope) {
        Set<Long> ids = new HashSet<>();
        for (AttendanceRecord r : scopedRecords(date, scope)) {
            if (r.getWorkHours() != null && r.getWorkHours() > STANDARD_WORK_HOURS) {
                ids.add(r.getEmployee().getId());
            }
        }
        return ids.size();
    }

    private List<Map<String, Object>> departmentAttendance(List<Employee> activeEmployees, Set<Long> checkedIn) {
        Map<String, long[]> byDept = new TreeMap<>(); // [total, present]
        for (Employee e : activeEmployees) {
            String dept = (e.getDepartment() == null || e.getDepartment().isBlank())
                    ? UNASSIGNED : e.getDepartment();
            long[] c = byDept.computeIfAbsent(dept, k -> new long[2]);
            c[0]++;
            if (checkedIn.contains(e.getId())) c[1]++;
        }
        return byDept.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, long[]> en) -> en.getValue()[0]).reversed())
                .limit(10)
                .map(en -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("department", en.getKey());
                    m.put("total", en.getValue()[0]);
                    m.put("present", en.getValue()[1]);
                    return m;
                })
                .toList();
    }

    private List<Map<String, Object>> attendanceByShift(List<Employee> activeEmployees, Set<Long> checkedIn) {
        Map<String, long[]> byShift = new LinkedHashMap<>(); // [total, present]
        for (Employee e : activeEmployees) {
            String shiftName = UNASSIGNED;
            if (e.getGroup() != null && e.getGroup().getShift() != null) {
                Shift s = e.getGroup().getShift();
                if (s.getName() != null && !s.getName().isBlank()) shiftName = s.getName();
            }
            long[] c = byShift.computeIfAbsent(shiftName, k -> new long[2]);
            c[0]++;
            if (checkedIn.contains(e.getId())) c[1]++;
        }
        return byShift.entrySet().stream()
                .map(en -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("shift", en.getKey());
                    m.put("total", en.getValue()[0]);
                    m.put("present", en.getValue()[1]);
                    return m;
                })
                .toList();
    }

    private List<Map<String, Object>> topLateArrivals(List<AttendanceRecord> todayRecords) {
        return todayRecords.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.LATE && r.getCheckIn() != null)
                .sorted(Comparator.comparing(AttendanceRecord::getCheckIn).reversed())
                .limit(5)
                .map(r -> {
                    Employee e = r.getEmployee();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("employeeId", e.getEmployeeId());
                    m.put("name", e.getFullName());
                    m.put("nameKurdish", e.getFullNameKurdish());
                    m.put("department", e.getDepartment());
                    m.put("checkIn", r.getCheckIn().toString());
                    m.put("photoUrl", e.getFaceImageUrl());
                    return m;
                })
                .toList();
    }

    // ------------------------------------------------------------------ Status tile drill-down

    /**
     * The named employee list behind a dashboard status tile. {@code key} selects the population:
     * {@code present}/attended, {@code inwork}, {@code checkedout}, {@code late}, {@code absent},
     * {@code onleave}, {@code overtime} (yesterday) or {@code total}. Returns
     * {@code {key, count, employees:[...]}} where each row carries the employee plus their
     * check-in/out and derived work state for the day. Scoped to the caller's visible groups.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getStatusList(GroupScope scope, String key) {
        return getStatusList(scope, key, null, null);
    }

    /**
     * Status list optionally narrowed to one employee group and/or a day other than today.
     *
     * @param groupFilter {@code null}/blank/"all" = every group in scope, "none" = employees without
     *                    a group, otherwise a numeric group id. Always intersected with {@code scope}.
     * @param date        the day to report on; {@code null} = today
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getStatusList(GroupScope scope, String key, String groupFilter, LocalDate date) {
        String k = normalizeStatusKey(key);
        LocalDate day = date != null ? date : LocalDate.now();
        DayData d = loadDay(scope, day);

        List<Map<String, Object>> rows = new ArrayList<>();
        if ("overtime".equals(k)) {
            // Overtime is measured on the previous day (the current day isn't finished yet).
            Map<Long, AttendanceRecord> yRec = latestRecordPerEmployee(day.minusDays(1), scope);
            for (AttendanceRecord r : yRec.values())
                if (r.getWorkHours() != null && r.getWorkHours() > STANDARD_WORK_HOURS
                        && matchesGroup(groupFilter, r.getEmployee())) rows.add(row(r.getEmployee(), r));
        } else {
            for (Employee e : d.population()) {
                if (!matchesGroup(groupFilter, e)) continue;
                if (d.has(k, e.getId())) rows.add(row(e, d, day));
            }
        }

        rows.sort(Comparator
                .comparing((Map<String, Object> m) -> m.get("groupId") == null ? Long.MAX_VALUE : (Long) m.get("groupId"))
                .thenComparing(m -> String.valueOf(m.get("name")), String.CASE_INSENSITIVE_ORDER));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", k);
        out.put("date", day.toString());
        out.put("group", groupFilter == null || groupFilter.isBlank() ? "all" : groupFilter);
        out.put("count", rows.size());
        out.put("employees", rows);
        return out;
    }

    /** Longest period one report may cover (a full calendar month). */
    public static final int MAX_REPORT_DAYS = 31;

    /**
     * Status list over a period: one row per employee per day, ordered by group, day, name. Days in
     * the future are left out (nobody is absent yet). For "total", days on which an employee has
     * nothing to report (no record, leave or absence, e.g. a weekend) are skipped.
     *
     * <p>{@code kpis} belong to the selected group: "total" counts distinct active employees, every
     * other key counts employee-days, so it equals the number of rows in that status' list.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getStatusRange(GroupScope scope, String key, String groupFilter,
                                              LocalDate from, LocalDate to) {
        if (to.isBefore(from)) {
            throw new IllegalArgumentException("The end date is before the start date");
        }
        if (ChronoUnit.DAYS.between(from, to) >= MAX_REPORT_DAYS) {
            throw new IllegalArgumentException("A report can cover at most " + MAX_REPORT_DAYS + " days");
        }
        String k = normalizeStatusKey(key);
        if (!GROUP_STATUS_KEYS.contains(k)) {
            throw new IllegalArgumentException("This list is not available for a period");
        }
        LocalDate today = LocalDate.now();
        if (from.isAfter(today)) {
            throw new IllegalArgumentException("The period has not started yet");
        }
        LocalDate last = to.isAfter(today) ? today : to;

        Map<String, Long> counts = new LinkedHashMap<>();
        GROUP_STATUS_KEYS.forEach(s -> counts.put(s, 0L));
        Set<Long> employees = new HashSet<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (LocalDate day = from; !day.isAfter(last); day = day.plusDays(1)) {
            DayData d = loadDay(scope, day);
            for (Employee e : d.population()) {
                if (!matchesGroup(groupFilter, e)) continue;
                Long id = e.getId();
                for (String s : GROUP_STATUS_KEYS) {
                    if (!d.has(s, id)) continue;
                    if ("total".equals(s)) employees.add(id);
                    else counts.merge(s, 1L, Long::sum);
                }
                boolean anything = d.recByEmp().containsKey(id) || d.onLeaveIds().contains(id) || d.absentIds().contains(id);
                if (d.has(k, id) && (anything || !"total".equals(k))) rows.add(row(e, d, day));
            }
        }
        counts.put("total", (long) employees.size());

        rows.sort(Comparator
                .comparing((Map<String, Object> m) -> m.get("groupId") == null ? Long.MAX_VALUE : (Long) m.get("groupId"))
                .thenComparing(m -> (String) m.get("date"))
                .thenComparing(m -> String.valueOf(m.get("name")), String.CASE_INSENSITIVE_ORDER));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", k);
        out.put("date", from.toString());
        out.put("to", last.toString());
        out.put("group", groupFilter == null || groupFilter.isBlank() ? "all" : groupFilter);
        out.put("count", rows.size());
        out.put("kpis", counts);
        out.put("employees", rows);
        return out;
    }

    // ------------------------------------------------------------------ Per-group KPI rows

    /** Status keys shown on every group row, in display order. */
    public static final List<String> GROUP_STATUS_KEYS =
            List.of("total", "present", "inwork", "checkedout", "late", "absent", "onleave");

    /**
     * One row of KPI counts per employee group in scope (ordered by group id), plus an
     * "unassigned" row when employees without a group are visible, plus overall totals.
     * Counts use exactly the same rules as {@link #getStatusList}, so a tile's number always
     * matches the length of the list/report it opens.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getGroupsOverview(GroupScope scope, LocalDate date) {
        LocalDate day = date != null ? date : LocalDate.now();
        DayData d = loadDay(scope, day);

        List<EmployeeGroup> groups = employeeGroupRepository.findAll().stream()
                .filter(g -> scope.allows(g.getId()))
                .filter(g -> !Boolean.FALSE.equals(g.getIsActive()) || hasMembers(d, g.getId()))
                .sorted(Comparator.comparing(EmployeeGroup::getId))
                .toList();

        List<Map<String, Object>> rows = new ArrayList<>();
        int colorIndex = 0;
        for (EmployeeGroup g : groups) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("groupId", g.getId());
            m.put("key", String.valueOf(g.getId()));
            m.put("name", g.getName());
            m.put("description", g.getDescription());
            m.put("shiftName", g.getShift() != null ? g.getShift().getName() : null);
            m.put("colorIndex", colorIndex++);
            m.put("kpis", kpisFor(d, e -> g.getId().equals(groupIdOf(e))));
            rows.add(m);
        }
        if (scope.isAll() && d.population().stream().anyMatch(e -> groupIdOf(e) == null)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("groupId", null);
            m.put("key", "none");
            m.put("name", null); // client shows a localized "No group" label
            m.put("description", null);
            m.put("shiftName", null);
            m.put("colorIndex", colorIndex);
            m.put("kpis", kpisFor(d, e -> groupIdOf(e) == null));
            rows.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", day.toString());
        out.put("groups", rows);
        out.put("totals", kpisFor(d, e -> true));
        return out;
    }

    private static boolean hasMembers(DayData d, Long groupId) {
        return d.population().stream().anyMatch(e -> groupId.equals(groupIdOf(e)));
    }

    private Map<String, Object> kpisFor(DayData d, java.util.function.Predicate<Employee> inGroup) {
        Map<String, Long> counts = new LinkedHashMap<>();
        GROUP_STATUS_KEYS.forEach(k -> counts.put(k, 0L));
        for (Employee e : d.population()) {
            if (!inGroup.test(e)) continue;
            for (String k : GROUP_STATUS_KEYS) if (d.has(k, e.getId())) counts.merge(k, 1L, Long::sum);
        }
        long total = counts.get("total");
        Map<String, Object> kpis = new LinkedHashMap<>();
        for (String k : GROUP_STATUS_KEYS) {
            kpis.put(k, counts.get(k));
            if (!"total".equals(k)) kpis.put(k + "Pct", pct(counts.get(k), total));
        }
        return kpis;
    }

    private static boolean matchesGroup(String groupFilter, Employee e) {
        if (groupFilter == null || groupFilter.isBlank() || "all".equalsIgnoreCase(groupFilter)) return true;
        Long gid = groupIdOf(e);
        if ("none".equalsIgnoreCase(groupFilter)) return gid == null;
        try {
            return gid != null && gid.equals(Long.valueOf(groupFilter.trim()));
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private static String normalizeStatusKey(String key) {
        String k = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        return switch (k) {
            case "checkedout", "checked_out", "leftwork" -> "checkedout";
            case "onleave", "on_leave" -> "onleave";
            case "total", "employees" -> "total";
            case "inwork", "late", "absent", "overtime" -> k;
            default -> "present"; // "present" / "attended": anyone who checked in that day
        };
    }

    /**
     * Everything needed to classify each visible employee on one day. {@code population} is the
     * active employees in scope plus anyone in scope who has a record or a leave that day (so an
     * inactive employee with a punch still shows up in the list behind the tile).
     */
    private record DayData(List<Employee> population,
                           Map<Long, AttendanceRecord> recByEmp,
                           Set<Long> activeIds,
                           Set<Long> onLeaveIds,
                           Set<Long> absentIds) {

        boolean has(String key, Long empId) {
            AttendanceRecord r = recByEmp.get(empId);
            return switch (key) {
                case "total" -> activeIds.contains(empId);
                case "inwork" -> r != null && r.getCheckIn() != null && r.getCheckOut() == null;
                case "checkedout" -> r != null && r.getCheckOut() != null;
                case "late" -> r != null && r.getStatus() == AttendanceStatus.LATE;
                case "onleave" -> onLeaveIds.contains(empId);
                case "absent" -> absentIds.contains(empId);
                default -> r != null && r.getStatus() != null && isCheckedIn(r.getStatus());
            };
        }
    }

    private DayData loadDay(GroupScope scope, LocalDate day) {
        Map<Long, Employee> population = new LinkedHashMap<>();
        Set<Long> activeIds = new HashSet<>();
        for (Employee e : employeeRepository.findByIsActiveTrue()) {
            if (!inScope(scope, e)) continue;
            population.put(e.getId(), e);
            activeIds.add(e.getId());
        }

        Map<Long, AttendanceRecord> recByEmp = latestRecordPerEmployee(day, scope);
        recByEmp.values().forEach(r -> population.putIfAbsent(r.getEmployee().getId(), r.getEmployee()));

        Set<Long> onLeaveIds = new HashSet<>();
        for (Leave l : leaveRepository.findActiveLeavesOnDate(day)) {
            Employee e = l.getEmployee();
            if (e == null || !inScope(scope, e)) continue;
            onLeaveIds.add(e.getId());
            population.putIfAbsent(e.getId(), e);
        }

        Set<Long> absentIds = new HashSet<>();
        for (Employee e : attendanceService.getAbsentEmployees(day)) {
            if (inScope(scope, e)) absentIds.add(e.getId());
        }

        return new DayData(new ArrayList<>(population.values()), recByEmp, activeIds, onLeaveIds, absentIds);
    }

    /** Latest record per employee for {@code day} (one row is the norm; keep the most advanced if dup). */
    private Map<Long, AttendanceRecord> latestRecordPerEmployee(LocalDate day, GroupScope scope) {
        Map<Long, AttendanceRecord> recByEmp = new LinkedHashMap<>();
        for (AttendanceRecord r : scopedRecords(day, scope)) {
            recByEmp.merge(r.getEmployee().getId(), r, this::moreAdvanced);
        }
        return recByEmp;
    }

    /** Pick the record that reflects the most recent punch (latest check-out, else latest check-in). */
    private AttendanceRecord moreAdvanced(AttendanceRecord a, AttendanceRecord b) {
        LocalDateTime ta = latestActivity(a), tb = latestActivity(b);
        if (ta == null) return b;
        if (tb == null) return a;
        return tb.isAfter(ta) ? b : a;
    }

    private static LocalDateTime latestActivity(AttendanceRecord r) {
        return r.getCheckOut() != null ? r.getCheckOut() : r.getCheckIn();
    }

    /** Row for one employee on one day, with the flags that tell "absent" and "on leave" from "no record". */
    private Map<String, Object> row(Employee e, DayData d, LocalDate day) {
        Map<String, Object> m = row(e, d.recByEmp().get(e.getId()));
        m.put("date", day.toString());
        m.put("onLeave", d.onLeaveIds().contains(e.getId()));
        m.put("absent", d.absentIds().contains(e.getId()));
        return m;
    }

    private Map<String, Object> row(Employee e, AttendanceRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("employeeId", e != null ? e.getEmployeeId() : null);
        m.put("name", e != null ? e.getFullName() : null);
        m.put("nameKurdish", e != null ? e.getFullNameKurdish() : null);
        m.put("department", e != null ? e.getDepartment() : null);
        m.put("position", e != null ? e.getPosition() : null);
        EmployeeGroup g = e != null ? e.getGroup() : null;
        m.put("groupId", g != null ? g.getId() : null);
        m.put("groupName", g != null ? g.getName() : null);
        m.put("photoUrl", e != null ? e.getFaceImageUrl() : null);
        m.put("checkIn", r != null && r.getCheckIn() != null ? r.getCheckIn().toString() : null);
        m.put("checkOut", r != null && r.getCheckOut() != null ? r.getCheckOut().toString() : null);
        m.put("workHours", r != null ? r.getWorkHours() : null);
        m.put("status", r != null && r.getStatus() != null ? r.getStatus().name() : null);
        m.put("workState", AttendanceService.workStateOf(r));
        return m;
    }

    // ------------------------------------------------------------------ Attendance overview chart

    /**
     * Present / absent / late per day. {@code period} = "month" gives the last 30 days, anything else
     * gives the last 7 days (ending today).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getAttendanceSeries(GroupScope scope, String period) {
        int days = "month".equalsIgnoreCase(period) ? 30 : 7;
        LocalDate today = LocalDate.now();

        long totalActive = employeeRepository.findByIsActiveTrue().stream()
                .filter(e -> inScope(scope, e))
                .count();

        List<String> labels = new ArrayList<>();
        List<Long> present = new ArrayList<>();
        List<Long> absent = new ArrayList<>();
        List<Long> late = new ArrayList<>();

        for (int i = days - 1; i >= 0; i--) {
            LocalDate day = today.minusDays(i);
            labels.add(day.format(DAY_LABEL));

            List<AttendanceRecord> recs = scopedRecords(day, scope);
            Set<Long> checkedIn = new HashSet<>();
            Set<Long> lateIds = new HashSet<>();
            for (AttendanceRecord r : recs) {
                if (r.getStatus() == null) continue;
                if (isCheckedIn(r.getStatus())) checkedIn.add(r.getEmployee().getId());
                if (r.getStatus() == AttendanceStatus.LATE) lateIds.add(r.getEmployee().getId());
            }
            long lateCount = lateIds.size();
            present.add(Math.max(0, checkedIn.size() - lateCount));
            late.add(lateCount);
            absent.add(Math.max(0, totalActive - checkedIn.size()));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("labels", labels);
        out.put("present", present);
        out.put("absent", absent);
        out.put("late", late);
        return out;
    }

    // ------------------------------------------------------------------ Overtime chart (current week)

    /**
     * Overtime hours per weekday for the current week (Mon–Sun). Optionally restricted to one
     * department ({@code department} null/blank/"all" = every department in scope).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getOvertime(GroupScope scope, String department, String period) {
        LocalDate today = LocalDate.now();
        LocalDate monday = today.with(DayOfWeek.MONDAY);
        boolean allDepts = department == null || department.isBlank() || "all".equalsIgnoreCase(department);

        List<String> labels = List.of("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun");
        List<Double> hours = new ArrayList<>();

        for (int i = 0; i < 7; i++) {
            LocalDate day = monday.plusDays(i);
            double sum = 0.0;
            for (AttendanceRecord r : scopedRecords(day, scope)) {
                if (r.getWorkHours() == null || r.getWorkHours() <= STANDARD_WORK_HOURS) continue;
                if (!allDepts) {
                    String dept = r.getEmployee().getDepartment();
                    if (dept == null || !dept.equalsIgnoreCase(department)) continue;
                }
                sum += r.getWorkHours() - STANDARD_WORK_HOURS;
            }
            hours.add(Math.round(sum * 100.0) / 100.0);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("labels", labels);
        out.put("hours", hours);
        out.put("departments", departmentNames(scope));
        return out;
    }

    private List<String> departmentNames(GroupScope scope) {
        return employeeRepository.findByIsActiveTrue().stream()
                .filter(e -> inScope(scope, e))
                .map(Employee::getDepartment)
                .filter(d -> d != null && !d.isBlank())
                .distinct()
                .sorted()
                .toList();
    }

    // ------------------------------------------------------------------ Leave overview (approved leaves)

    /**
     * Approved leaves grouped by leave type, counting those overlapping the requested window.
     * {@code period} = "month" uses the current calendar month, otherwise the current week.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getLeaveOverview(GroupScope scope, String period) {
        LocalDate today = LocalDate.now();
        LocalDate start;
        LocalDate end;
        if ("month".equalsIgnoreCase(period)) {
            start = today.withDayOfMonth(1);
            end = today.withDayOfMonth(today.lengthOfMonth());
        } else {
            start = today.with(DayOfWeek.MONDAY);
            end = start.plusDays(6);
        }

        Map<String, Long> byType = new LinkedHashMap<>();
        for (Leave l : leaveRepository.findByStatus(Leave.LeaveStatus.APPROVED)) {
            Employee e = l.getEmployee();
            if (e == null || !inScope(scope, e)) continue;
            if (l.getStartDate() == null || l.getEndDate() == null) continue;
            // overlap test: starts on/before window end AND ends on/after window start
            if (l.getStartDate().isAfter(end) || l.getEndDate().isBefore(start)) continue;
            String name = (l.getLeaveType() != null && l.getLeaveType().getNameEn() != null)
                    ? l.getLeaveType().getNameEn() : "Other";
            byType.merge(name, 1L, Long::sum);
        }

        List<Map<String, Object>> types = byType.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, Long> en) -> en.getValue()).reversed())
                .map(en -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", en.getKey());
                    m.put("count", en.getValue());
                    return m;
                })
                .toList();

        long total = byType.values().stream().mapToLong(Long::longValue).sum();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("types", types);
        out.put("total", total);
        return out;
    }

    // Reserved for future server-side day counting of leaves if needed.
    @SuppressWarnings("unused")
    private static long leaveDays(Leave l) {
        return ChronoUnit.DAYS.between(l.getStartDate(), l.getEndDate()) + 1;
    }
}
