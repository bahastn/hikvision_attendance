package com.attendance.service;

import com.attendance.dto.AttendanceDTO;
import com.attendance.dto.SyncMessage;
import com.attendance.entity.AttendanceRecord;
import com.attendance.entity.CameraConfig;
import com.attendance.entity.Employee;
import com.attendance.entity.Leave;
import com.attendance.entity.Shift;
import com.attendance.entity.ShiftRule;
import com.attendance.entity.ShiftSchedule;
import com.attendance.repository.AttendanceRecordRepository;
import com.attendance.repository.EmployeeRepository;
import com.attendance.repository.LeaveRepository;
import com.attendance.websocket.AttendanceWebSocketService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class AttendanceService {

    private final AttendanceRecordRepository attendanceRepository;
    private final EmployeeRepository employeeRepository;
    private final LeaveRepository leaveRepository;
    private final AttendanceWebSocketService webSocketService;
    private final ShiftService shiftService;
    private final ShiftScheduleService shiftScheduleService;

    @Value("${attendance.deduplication.seconds:60}")
    private int deduplicationSeconds;

    /**
     * Minimum time between a check-in and a check-out (or the reverse) of the same employee. Guards
     * a site whose entrance and exit cameras can both see a person at the door: the second sighting
     * within this window is ignored instead of flipping in work / left work.
     */
    @Value("${attendance.direction-flip-seconds:60}")
    private int directionFlipSeconds;

    /**
     * A check-out with no record on its own day closes yesterday's still-open record when the
     * check-in was at most this many hours earlier (night shifts). 0 disables it.
     */
    @Value("${attendance.overnight-checkout-max-hours:16}")
    private int overnightCheckoutMaxHours;

    @Value("${attendance.work-start-time:08:00}")
    private String workStartTime;

    @Value("${attendance.work-end-time:17:00}")
    private String workEndTime;

    @Transactional(readOnly = true)
    public List<AttendanceDTO> getTodayAttendance() {
        return attendanceRepository.findTodayAll(LocalDate.now()).stream()
                .map(this::toDTO)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<AttendanceDTO> getAttendanceByDate(LocalDate date) {
        return attendanceRepository.findByAttendanceDate(date).stream()
                .map(this::toDTO)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<AttendanceDTO> getEmployeeAttendance(Long employeeId, LocalDate start, LocalDate end) {
        return attendanceRepository.findByEmployeeIdAndAttendanceDateBetween(employeeId, start, end)
                .stream().map(this::toDTO).collect(Collectors.toList());
    }

    @Transactional
    public AttendanceDTO processDetection(String employeeId, String deviceId,
                                          Double similarity, String direction, String faceImageUrl) {
        return processDetection(employeeId, deviceId, similarity, direction, faceImageUrl, null);
    }

    /**
     * Process a detection using the camera-reported event time when available.
     * Falls back to the server clock when {@code eventTimeMillis} is null.
     * The recognizer is assumed to be the camera.
     */
    @Transactional
    public AttendanceDTO processDetection(String employeeId, String deviceId,
                                          Double similarity, String direction, String faceImageUrl,
                                          Long eventTimeMillis) {
        return processDetection(employeeId, deviceId, similarity, direction, faceImageUrl,
                eventTimeMillis, "CAMERA");
    }

    /**
     * Process a detection, recording which recognizer identified the employee
     * ({@code CAMERA} or {@code INSIGHTFACE}).
     */
    @Transactional
    public AttendanceDTO processDetection(String employeeId, String deviceId,
                                          Double similarity, String direction, String faceImageUrl,
                                          Long eventTimeMillis, String recognitionSource) {
        Employee employee = employeeRepository.findByEmployeeId(employeeId)
                .orElseThrow(() -> new RuntimeException("Employee not found: " + employeeId));

        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime now = eventTimeMillis != null
                ? LocalDateTime.ofInstant(Instant.ofEpochMilli(eventTimeMillis), zone)
                : LocalDateTime.now();
        LocalDate today = now.toLocalDate();
        boolean out = "OUT".equalsIgnoreCase(direction);
        Detection detection = new Detection(deviceId, similarity, faceImageUrl, recognitionSource);

        AttendanceRecord record = findDayRecord(employee.getId(), today);
        if (record == null) {
            // Night shift, after midnight: a check-out closes the shift that started yesterday,
            // and a sighting at the entrance belongs to that same shift (no new day is opened).
            record = findOvernightOpenRecord(employee, now);
        } else if (out && record.getCheckOut() == null && record.getCheckIn() != null
                && now.isBefore(record.getCheckIn())) {
            // A morning check-out replayed after this evening's check-in was already recorded:
            // it belongs to last night's shift, not to the one that starts tonight.
            AttendanceRecord lastNight = findOvernightOpenRecord(employee, now);
            if (lastNight != null) {
                record = lastNight;
            }
        }
        if (record != null) {
            return out ? applyCheckOut(employee, record, now, detection)
                    : applyCheckIn(employee, record, now, detection);
        }

        // No record for this day yet.
        if (out) {
            // Exit camera saw someone with no check-in today: record the check-out as an anomaly.
            record = AttendanceRecord.builder()
                    .employee(employee)
                    .attendanceDate(today)
                    .checkOut(now)
                    .status(AttendanceRecord.AttendanceStatus.UNKNOWN)
                    .direction("OUT")
                    .notes(CHECKOUT_WITHOUT_CHECKIN)
                    .build();
        } else {
            record = AttendanceRecord.builder()
                    .employee(employee)
                    .attendanceDate(today)
                    .checkIn(now)
                    .status(determineCheckInStatus(employee, now))
                    .direction("IN")
                    .build();
        }
        record.setLastEventTime(now);
        if (!out) record.setLastEntryTime(now);
        stampDetection(record, detection);
        return withAction(persistAndBroadcast(record), out ? ACTION_CHECK_OUT : ACTION_CHECK_IN);
    }

    /** The camera-side details of one detection, copied onto the record it changes. */
    private record Detection(String deviceId, Double similarity, String faceImageUrl, String recognitionSource) {
    }

    private static void stampDetection(AttendanceRecord record, Detection d) {
        record.setDeviceId(d.deviceId());
        if (d.similarity() != null) record.setSimilarityScore(d.similarity());
        if (d.faceImageUrl() != null) record.setFaceImageUrl(d.faceImageUrl());
        record.setRecognitionSource(d.recognitionSource());
    }

    /**
     * Apply a check-OUT seen at {@code t}. Events are compared by their own (camera) time, never by
     * arrival order, because the entrance and the exit camera are caught up one after the other
     * after an outage: an old check-out replayed late must not close a day the employee has since
     * re-entered, and must not replace a later check-out.
     */
    private AttendanceDTO applyCheckOut(Employee employee, AttendanceRecord record, LocalDateTime t, Detection d) {
        LocalDateTime checkIn = record.getCheckIn();
        LocalDateTime checkOut = record.getCheckOut();
        if (checkOut != null) {
            if (t.equals(checkOut)) {
                // The very event that set this check-out, processed again (a retry): same answer.
                return withAction(toDTO(record), ACTION_CHECK_OUT);
            }
            if (secondsApart(checkOut, t) < deduplicationSeconds) {
                // The exit camera saw them again moments after leaving.
                log.info("Deduplication: skipped repeat check-out for {} within {}s",
                        employee.getEmployeeId(), deduplicationSeconds);
                return withAction(toDTO(record), ACTION_DUPLICATE);
            }
            if (!t.isAfter(checkOut)) {
                // An earlier exit replayed late: the later check-out already on the record stands.
                return withAction(toDTO(record), ACTION_CHECK_OUT);
            }
            // A later exit: the last check-out of the day wins.
        } else {
            // lastSeenIn: the latest sighting at the entrance (repeat sightings included);
            // entry: the check-in or re-entry that put them in work.
            LocalDateTime lastSeenIn = record.getLastEventTime() != null ? record.getLastEventTime() : checkIn;
            LocalDateTime entry = record.getLastEntryTime() != null ? record.getLastEntryTime() : checkIn;
            if (lastSeenIn != null
                    && ChronoUnit.SECONDS.between(t, lastSeenIn) >= Math.max(directionFlipSeconds, 1)) {
                // They left at t but were seen coming in well after that (processed first): the
                // employee is still in work. A sighting only moments after t does not count - that
                // is the entrance camera catching them on the way out.
                return withAction(toDTO(record), ACTION_CHECK_OUT);
            }
            if (entry != null && !t.isAfter(entry)) {
                // An exit from before they (re-)entered.
                return withAction(toDTO(record), ACTION_CHECK_OUT);
            }
            if (entry != null && secondsApart(entry, t) < directionFlipSeconds) {
                log.info("Ignoring check-out of {} only {}s after their check-in (entrance and exit camera"
                        + " both saw them)", employee.getEmployeeId(), secondsApart(entry, t));
                return withAction(toDTO(record), ACTION_DUPLICATE);
            }
        }

        record.setCheckOut(t);
        record.setLastEventTime(t);
        if (checkIn != null) {
            record.setWorkHours(calculateWorkHours(checkIn, t));
            record.setStatus(determineStatus(employee, checkIn, t));
        } else {
            // Seen leaving without ever checking in — keep it visible as an anomaly.
            record.setStatus(AttendanceRecord.AttendanceStatus.UNKNOWN);
            record.setNotes(appendNote(record.getNotes(), CHECKOUT_WITHOUT_CHECKIN));
        }
        record.setDirection("OUT");
        stampDetection(record, d);
        return withAction(persistAndBroadcast(record), ACTION_CHECK_OUT);
    }

    /** Apply a check-IN seen at {@code t}; time-aware for the same reason as {@link #applyCheckOut}. */
    private AttendanceDTO applyCheckIn(Employee employee, AttendanceRecord record, LocalDateTime t, Detection d) {
        LocalDateTime checkIn = record.getCheckIn();
        LocalDateTime checkOut = record.getCheckOut();

        if (checkOut != null && t.isBefore(checkOut)) {
            // An entry from before the recorded check-out, arriving late (the exit camera was
            // caught up first). The employee has still left; only an earlier arrival is news.
            if (checkIn == null || t.isBefore(checkIn)) {
                record.setCheckIn(t);
                record.setWorkHours(calculateWorkHours(t, checkOut));
                record.setStatus(determineStatus(employee, t, checkOut));
                record.setNotes(removeNote(record.getNotes(), CHECKOUT_WITHOUT_CHECKIN));
                attendanceRepository.save(record);
                broadcastStats();
            }
            return withAction(toDTO(record), ACTION_CHECK_IN);
        }

        if (checkOut != null) {
            // A record with a check-in is only reopened after the flip window. One with no
            // check-in at all (the exit camera saw them first while arriving) always takes this entry.
            if (checkIn != null && secondsApart(checkOut, t) < directionFlipSeconds) {
                log.info("Ignoring check-in of {} only {}s after their check-out (entrance and exit camera"
                        + " both saw them)", employee.getEmployeeId(), secondsApart(checkOut, t));
                return withAction(toDTO(record), ACTION_DUPLICATE);
            }
            // Re-entry: they checked out earlier and are back. Reopen so they count as "in work".
            record.setCheckOut(null);
            record.setWorkHours(null);
            if (checkIn == null) {
                record.setCheckIn(t);
                record.setNotes(removeNote(record.getNotes(), CHECKOUT_WITHOUT_CHECKIN));
            }
            record.setLastEventTime(t);
            record.setLastEntryTime(t);
            record.setStatus(determineCheckInStatus(employee, record.getCheckIn()));
            record.setDirection("IN");
            stampDetection(record, d);
            return withAction(persistAndBroadcast(record), ACTION_CHECK_IN);
        }

        if (checkIn == null) {
            // A record with no punches at all (e.g. created by hand): this is its check-in.
            record.setCheckIn(t);
            record.setLastEventTime(t);
            record.setLastEntryTime(t);
            record.setStatus(determineCheckInStatus(employee, t));
            record.setDirection("IN");
            stampDetection(record, d);
            return withAction(persistAndBroadcast(record), ACTION_CHECK_IN);
        }
        if (t.equals(checkIn) || t.equals(record.getLastEntryTime())) {
            // The very event that checked them in, processed again (a retry): same answer.
            return withAction(toDTO(record), ACTION_CHECK_IN);
        }
        if (t.isBefore(checkIn)) {
            // An earlier arrival replayed late: the first check-in of the day is the real one.
            record.setCheckIn(t);
            record.setStatus(determineCheckInStatus(employee, t));
            attendanceRepository.save(record);
            broadcastStats();
            return withAction(toDTO(record), ACTION_CHECK_IN);
        }

        // Already checked in and still in work: a duplicate check-in. Only remember when they were
        // last seen entering, so an older exit replayed afterwards cannot close the day.
        if (record.getLastEventTime() == null || t.isAfter(record.getLastEventTime())) {
            record.setLastEventTime(t);
            attendanceRepository.save(record);
        }
        log.info("Deduplication: {} already checked in and in work; ignoring repeat check-in",
                employee.getEmployeeId());
        return withAction(toDTO(record), ACTION_DUPLICATE);
    }

    private static long secondsApart(LocalDateTime a, LocalDateTime b) {
        return Math.abs(ChronoUnit.SECONDS.between(a, b));
    }

    /**
     * The employee's record for a day. Nothing in the database forces one row per employee per
     * day, so this tolerates legacy duplicates (oldest row wins) instead of failing every later
     * event of that employee.
     */
    private AttendanceRecord findDayRecord(Long employeeDbId, LocalDate date) {
        return attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(employeeDbId, date)
                .orElse(null);
    }

    /**
     * Yesterday's record when it is still open (checked in, never checked out) and the check-in is
     * recent enough to be the same shift ({@code attendance.overnight-checkout-max-hours}) of an
     * employee whose shift that day runs past midnight; null
     * otherwise. Lets a night worker's check-out after midnight close the shift it belongs to.
     */
    private AttendanceRecord findOvernightOpenRecord(Employee employee, LocalDateTime t) {
        if (overnightCheckoutMaxHours <= 0 || employee == null) {
            return null;
        }
        LocalDate yesterday = t.toLocalDate().minusDays(1);
        AttendanceRecord previous = findDayRecord(employee.getId(), yesterday);
        if (previous == null || previous.getCheckIn() == null || previous.getCheckOut() != null) {
            return null;
        }
        // Only for a shift that really runs past midnight. A day worker who simply was not seen
        // leaving yesterday must get a fresh record when they arrive this morning.
        Shift shift = resolveShift(employee, yesterday);
        if (shift == null || shift.getStartTime() == null || shift.getEndTime() == null
                || !shift.getEndTime().isBefore(shift.getStartTime())) {
            return null;
        }
        LocalDateTime entry = previous.getLastEntryTime() != null ? previous.getLastEntryTime() : previous.getCheckIn();
        return ChronoUnit.MINUTES.between(entry, t) <= overnightCheckoutMaxHours * 60L ? previous : null;
    }

    private static final String CHECKOUT_WITHOUT_CHECKIN = "Check-out without a check-in";

    /** Values of {@link AttendanceDTO#getAction()}: what a detection did to the day's record. */
    public static final String ACTION_CHECK_IN = "CHECK_IN";
    public static final String ACTION_CHECK_OUT = "CHECK_OUT";
    public static final String ACTION_DUPLICATE = "DUPLICATE";

    private static AttendanceDTO withAction(AttendanceDTO dto, String action) {
        dto.setAction(action);
        return dto;
    }

    /**
     * Decide whether a sighting on {@code camera} is a check-IN or a check-OUT. A camera with an
     * explicit role ({@code CHECK_IN} / {@code CHECK_OUT}) always produces that direction, so a
     * dedicated entrance and exit camera are never ambiguous. An {@code AUTO} camera (or no camera /
     * no role) falls back to the old rule, evaluated on the event's own day: the first accepted
     * sighting is a check-IN and one while the employee is checked in is a check-OUT.
     *
     * @return {@code "IN"} or {@code "OUT"}
     */
    @Transactional(readOnly = true)
    public String resolveDirection(CameraConfig camera, Long employeeDbId, Long eventTimeMillis) {
        CameraConfig.CameraDirection role = camera != null ? camera.getDirectionRole() : null;
        if (role == CameraConfig.CameraDirection.CHECK_IN) {
            return "IN";
        }
        if (role == CameraConfig.CameraDirection.CHECK_OUT) {
            return "OUT";
        }
        LocalDateTime t = eventTimeMillis != null
                ? LocalDateTime.ofInstant(Instant.ofEpochMilli(eventTimeMillis), ZoneId.systemDefault())
                : LocalDateTime.now();
        AttendanceRecord day = findDayRecord(employeeDbId, t.toLocalDate());
        if (day != null) {
            return day.getCheckIn() != null && day.getCheckOut() == null ? "OUT" : "IN";
        }
        // Nothing on the event's day: a night worker still checked in from yesterday is leaving.
        return findOvernightOpenRecord(employeeRepository.findById(employeeDbId).orElse(null), t) != null
                ? "OUT" : "IN";
    }

    /** Save a record, push the live detection + stats, and return its DTO. */
    private AttendanceDTO persistAndBroadcast(AttendanceRecord record) {
        AttendanceRecord saved = attendanceRepository.save(record);
        webSocketService.notifyNewDetection(saved);
        broadcastStats();
        return toDTO(saved);
    }

    /** Append a note to any existing notes, de-duplicating so repeats don't pile up. */
    private static String appendNote(String existing, String note) {
        if (existing == null || existing.isBlank()) return note;
        if (existing.contains(note)) return existing;
        return existing + "; " + note;
    }

    /** Remove a note added by {@link #appendNote}; null when nothing is left. */
    private static String removeNote(String existing, String note) {
        if (existing == null || !existing.contains(note)) return existing;
        String rest = java.util.Arrays.stream(existing.split(";\\s*"))
                .filter(part -> !part.isBlank() && !part.trim().equals(note))
                .collect(Collectors.joining("; "));
        return rest.isBlank() ? null : rest;
    }

    @Transactional
    public AttendanceDTO manualCheckIn(Long employeeId) {
        Employee employee = employeeRepository.findById(employeeId)
                .orElseThrow(() -> new RuntimeException("Employee not found"));

        LocalDate today = LocalDate.now();
        LocalDateTime now = LocalDateTime.now();

        // One record per employee per day: reuse today's instead of adding a second row.
        AttendanceRecord record = findDayRecord(employee.getId(), today);
        if (record != null && record.getCheckIn() != null && record.getCheckOut() == null) {
            return toDTO(record); // already in work
        }
        if (record == null) {
            record = AttendanceRecord.builder()
                    .employee(employee)
                    .attendanceDate(today)
                    .checkIn(now)
                    .build();
        } else {
            // Checked out earlier (or only seen leaving): back in work.
            record.setCheckOut(null);
            record.setWorkHours(null);
            if (record.getCheckIn() == null) {
                record.setCheckIn(now);
                record.setNotes(removeNote(record.getNotes(), CHECKOUT_WITHOUT_CHECKIN));
            }
        }
        record.setStatus(determineCheckInStatus(employee, record.getCheckIn()));
        record.setDirection("IN");
        record.setLastEventTime(now);
        record.setLastEntryTime(now);
        record.setDeviceId("MANUAL");
        record.setNotes(appendNote(record.getNotes(), "Manual check-in"));

        AttendanceRecord saved = attendanceRepository.save(record);
        webSocketService.notifyNewDetection(saved);
        broadcastStats();

        return toDTO(saved);
    }

    @Transactional
    public AttendanceDTO manualCheckOut(Long recordId) {
        AttendanceRecord record = attendanceRepository.findById(recordId)
                .orElseThrow(() -> new RuntimeException("Record not found"));
        if (record.getCheckOut() != null) {
            return toDTO(record); // already checked out: keep the recorded time
        }

        LocalDateTime now = LocalDateTime.now();
        record.setCheckOut(now);
        record.setLastEventTime(now);
        record.setDirection("OUT");
        if (record.getCheckIn() != null) {
            record.setWorkHours(calculateWorkHours(record.getCheckIn(), now));
            record.setStatus(determineStatus(record.getEmployee(), record.getCheckIn(), now));
        } else {
            record.setStatus(AttendanceRecord.AttendanceStatus.UNKNOWN);
        }
        record.setNotes(appendNote(record.getNotes(), "Manual check-out"));

        AttendanceRecord saved = attendanceRepository.save(record);
        webSocketService.notifyNewDetection(saved);
        broadcastStats();

        return toDTO(saved);
    }

    /**
     * True if the employee already has a check-in record today with no check-out.
     * Used by the camera poller to decide IN vs OUT direction.
     */
    @Transactional(readOnly = true)
    public boolean hasOpenCheckInToday(Long employeeId) {
        return hasOpenCheckIn(employeeId, LocalDate.now());
    }

    /** True if the employee has a check-in record on {@code date} (an event's day) with no check-out. */
    @Transactional(readOnly = true)
    public boolean hasOpenCheckIn(Long employeeId, LocalDate date) {
        AttendanceRecord r = findDayRecord(employeeId, date);
        return r != null && r.getCheckIn() != null && r.getCheckOut() == null;
    }

    /**
     * Check if an employee is on approved leave for a given date.
     */
    @Transactional(readOnly = true)
    public boolean isOnLeave(Long employeeId, LocalDate date) {
        List<Leave> leaves = leaveRepository.findActiveLeavesOnDate(date);
        return leaves.stream()
                .anyMatch(l -> l.getEmployee().getId().equals(employeeId));
    }

    /**
     * Get all employees who should be at work today (active, working day for their shift, not on leave).
     * Employees on any type of approved leave are excluded from the expected list.
     */
    @Transactional(readOnly = true)
    public List<Employee> getExpectedEmployeesToday() {
        return getExpectedEmployees(LocalDate.now());
    }

    /** Employees expected at work on {@code today} (active, a working day for their shift, not on leave). */
    @Transactional(readOnly = true)
    public List<Employee> getExpectedEmployees(LocalDate today) {
        DayOfWeek dayOfWeek = today.getDayOfWeek();

        List<Leave> activeLeaves = leaveRepository.findActiveLeavesOnDate(today);

        // The shift depends only on the group and the date, so look it up once per group.
        java.util.Map<Long, java.util.Optional<Shift>> shiftByGroup = new java.util.HashMap<>();

        return employeeRepository.findByIsActiveTrue().stream()
                .filter(emp -> {
                    // Check if employee is on approved leave (any type) - they are NOT expected at work
                    boolean onLeave = activeLeaves.stream()
                            .anyMatch(l -> l.getEmployee().getId().equals(emp.getId()));
                    if (onLeave) return false;

                    // Check if today is a working day for their shift
                    Shift shift = emp.getGroup() == null ? null : shiftByGroup
                            .computeIfAbsent(emp.getGroup().getId(),
                                    id -> java.util.Optional.ofNullable(resolveShift(emp, today)))
                            .orElse(null);
                    if (shift != null) {
                        return shift.isWorkingDay(dayOfWeek);
                    }
                    // Default: Monday-Friday
                    return dayOfWeek != DayOfWeek.SATURDAY && dayOfWeek != DayOfWeek.SUNDAY;
                })
                .collect(Collectors.toList());
    }

    /**
     * Get all employees who are absent today (expected but no check-in record).
     */
    @Transactional(readOnly = true)
    public List<Employee> getAbsentEmployeesToday() {
        return getAbsentEmployees(LocalDate.now());
    }

    /** Employees expected at work on {@code today} with no attendance record for that day. */
    @Transactional(readOnly = true)
    public List<Employee> getAbsentEmployees(LocalDate today) {
        List<Employee> expected = getExpectedEmployees(today);
        List<AttendanceRecord> todayRecords = attendanceRepository.findByAttendanceDate(today);

        return expected.stream()
                .filter(emp -> todayRecords.stream()
                        .noneMatch(r -> r.getEmployee().getId().equals(emp.getId())))
                .collect(Collectors.toList());
    }

    /**
     * Push today's present / absent / late counters. Counts are kept per employee group
     * so every user only sees the totals of the groups they are allowed to view.
     */
    @Transactional(readOnly = true)
    public void broadcastStats() {
        LocalDate today = LocalDate.now();

        // index 0 = present, 1 = absent, 2 = late; key = group id (null = no group)
        java.util.Map<Long, int[]> countsByGroup = new java.util.HashMap<>();

        List<AttendanceRecord> todayRecords = attendanceRepository.findByAttendanceDate(today);
        java.util.Set<Long> checkedIn = new java.util.HashSet<>();
        for (AttendanceRecord r : todayRecords) {
            Employee emp = r.getEmployee();
            checkedIn.add(emp.getId());
            int[] counts = countsByGroup.computeIfAbsent(groupIdOf(emp), k -> new int[3]);
            if (r.getStatus() == AttendanceRecord.AttendanceStatus.PRESENT) counts[0]++;
            if (r.getStatus() == AttendanceRecord.AttendanceStatus.LATE) counts[2]++;
        }

        // Absent = expected today (not on leave, scheduled to work) and no record yet
        for (Employee emp : getExpectedEmployeesToday()) {
            if (!checkedIn.contains(emp.getId())) {
                countsByGroup.computeIfAbsent(groupIdOf(emp), k -> new int[3])[1]++;
            }
        }

        webSocketService.broadcastStatsUpdate(countsByGroup);
    }

    private static Long groupIdOf(Employee emp) {
        return emp.getGroup() != null ? emp.getGroup().getId() : null;
    }

    // The transaction must start HERE: the scheduler calls this method through the Spring proxy,
    // but the broadcastStats() call below is a plain internal call, so its own @Transactional is
    // not applied. Without a session, reading a record's lazy employee group fails with
    // LazyInitializationException.
    @Scheduled(fixedRateString = "${attendance.sync.interval:2000}")
    @Transactional(readOnly = true)
    public void scheduledSync() {
        broadcastStats();
    }

    /**
     * Resolve the effective shift for an employee on a given date.
     * First checks for a scheduled shift, then falls back to the group's direct shift.
     */
    private Shift resolveShift(Employee employee, LocalDate date) {
        // First, check for a scheduled shift
        ShiftSchedule schedule = shiftScheduleService.getEffectiveScheduleForEmployee(employee.getId(), date);
        if (schedule != null && schedule.getShift() != null) {
            return schedule.getShift();
        }
        // Fall back to group's direct shift
        return shiftService.getShiftForEmployee(employee.getId());
    }

    /**
     * Resolve the effective shift rule for an employee on a given date.
     * First checks the scheduled rule, then falls back to the group's direct rule.
     */
    private ShiftRule resolveRule(Employee employee, LocalDate date) {
        // First, check for a scheduled rule
        ShiftSchedule schedule = shiftScheduleService.getEffectiveScheduleForEmployee(employee.getId(), date);
        if (schedule != null && schedule.getRule() != null) {
            return schedule.getRule();
        }
        // Fall back to group's direct rule
        if (employee.getGroup() != null && employee.getGroup().getShiftRule() != null
                && Boolean.TRUE.equals(employee.getGroup().getShiftRule().getIsActive())) {
            return employee.getGroup().getShiftRule();
        }
        return null;
    }

    /**
     * Determine check-in status using the employee's shift rules.
     * Handles night shifts (end time before start time).
     */
    private AttendanceRecord.AttendanceStatus determineCheckInStatus(Employee employee, LocalDateTime checkIn) {
        Shift shift = resolveShift(employee, checkIn.toLocalDate());
        ShiftRule rule = resolveRule(employee, checkIn.toLocalDate());
        LocalTime start;
        int lateThreshold;

        if (shift != null) {
            start = shift.getStartTime();
            lateThreshold = rule != null ? rule.getEffectiveLateThreshold()
                    : (shift.getLateThresholdMinutes() != null ? shift.getLateThresholdMinutes() : 15);
        } else {
            start = LocalTime.parse(workStartTime);
            lateThreshold = rule != null ? rule.getEffectiveLateThreshold() : 15;
        }

        LocalTime checkInTime = checkIn.toLocalTime();
        return checkInTime.isAfter(start.plusMinutes(lateThreshold)) ?
                AttendanceRecord.AttendanceStatus.LATE :
                AttendanceRecord.AttendanceStatus.PRESENT;
    }

    /**
     * Determine overall status using the employee's shift rules.
     * Handles night shifts (end time before start time).
     */
    private AttendanceRecord.AttendanceStatus determineStatus(Employee employee, LocalDateTime checkIn, LocalDateTime checkOut) {
        Shift shift = resolveShift(employee, checkIn.toLocalDate());
        ShiftRule rule = resolveRule(employee, checkIn.toLocalDate());
        LocalTime start;
        LocalTime end;
        int lateThreshold;
        int earlyLeaveThreshold;

        if (shift != null) {
            start = shift.getStartTime();
            end = shift.getEndTime();
            lateThreshold = rule != null ? rule.getEffectiveLateThreshold()
                    : (shift.getLateThresholdMinutes() != null ? shift.getLateThresholdMinutes() : 15);
            earlyLeaveThreshold = rule != null ? rule.getEffectiveEarlyLeaveThreshold()
                    : (shift.getEarlyLeaveThresholdMinutes() != null ? shift.getEarlyLeaveThresholdMinutes() : 15);
        } else {
            start = LocalTime.parse(workStartTime);
            end = LocalTime.parse(workEndTime);
            lateThreshold = rule != null ? rule.getEffectiveLateThreshold() : 15;
            earlyLeaveThreshold = rule != null ? rule.getEffectiveEarlyLeaveThreshold() : 15;
        }

        boolean isNightShift = end.isBefore(start);
        LocalTime checkInTime = checkIn.toLocalTime();
        LocalTime checkOutTime = checkOut.toLocalTime();

        boolean isLate;
        boolean isEarlyLeave;

        if (isNightShift) {
            // For night shifts: late if check-in is after start + threshold
            // Early leave if check-out is before end - threshold on the next day
            isLate = checkInTime.isAfter(start.plusMinutes(lateThreshold));
            // For night shift, check-out time is typically early morning (e.g., 6 AM)
            // If check-out is on the same calendar day as check-in and before midnight,
            // or if it's the next day
            if (checkOut.toLocalDate().equals(checkIn.toLocalDate())) {
                // Same day check-out for night shift means they left before midnight
                isEarlyLeave = true;
            } else {
                // Next day check-out
                isEarlyLeave = checkOutTime.isBefore(end.minusMinutes(earlyLeaveThreshold));
            }
        } else {
            isLate = checkInTime.isAfter(start.plusMinutes(lateThreshold));
            isEarlyLeave = checkOutTime.isBefore(end.minusMinutes(earlyLeaveThreshold));
        }

        if (isLate && isEarlyLeave) {
            return AttendanceRecord.AttendanceStatus.LATE;
        } else if (isLate) {
            return AttendanceRecord.AttendanceStatus.LATE;
        } else if (isEarlyLeave) {
            return AttendanceRecord.AttendanceStatus.EARLY_LEAVE;
        }
        return AttendanceRecord.AttendanceStatus.PRESENT;
    }

    private Double calculateWorkHours(LocalDateTime checkIn, LocalDateTime checkOut) {
        if (checkIn == null || checkOut == null) return 0.0;
        long minutes = ChronoUnit.MINUTES.between(checkIn, checkOut);
        return Math.round(minutes / 60.0 * 100.0) / 100.0;
    }

    private AttendanceDTO toDTO(AttendanceRecord record) {
        return AttendanceDTO.builder()
                .id(record.getId())
                .employeeDbId(record.getEmployee().getId())
                .groupId(groupIdOf(record.getEmployee()))
                .employeeId(record.getEmployee().getEmployeeId())
                .employeeName(record.getEmployee().getFullName())
                .employeeNameKurdish(record.getEmployee().getFullNameKurdish())
                .department(record.getEmployee().getDepartment())
                .attendanceDate(record.getAttendanceDate())
                .checkIn(record.getCheckIn())
                .checkOut(record.getCheckOut())
                .workHours(record.getWorkHours())
                .status(record.getStatus().name())
                .deviceId(record.getDeviceId())
                .similarityScore(record.getSimilarityScore())
                .faceImageUrl(record.getFaceImageUrl())
                .employeePhotoUrl(record.getEmployee().getFaceImageUrl())
                .direction(record.getDirection())
                .workState(workStateOf(record))
                .eventTime(eventTimeOf(record))
                .recognitionSource(record.getRecognitionSource())
                .notes(record.getNotes())
                .build();
    }

    /**
     * Derived "is the employee in the building" state for a day's record, independent of the
     * punctuality {@link AttendanceRecord.AttendanceStatus}:
     * <ul>
     *   <li>{@code IN_PROGRESS} — checked in, not yet checked out ("in work" / currently present);</li>
     *   <li>{@code CHECKED_OUT} — has a check-out ("left work");</li>
     *   <li>{@code NONE} — no punches recorded.</li>
     * </ul>
     */
    /**
     * When the latest check-in / check-out on the record happened: the check-out once they left,
     * otherwise the entry that put them in work (the re-entry time after a return).
     */
    public static LocalDateTime eventTimeOf(AttendanceRecord r) {
        if (r == null) return null;
        if (r.getCheckOut() != null) return r.getCheckOut();
        return r.getLastEntryTime() != null ? r.getLastEntryTime() : r.getCheckIn();
    }

    public static String workStateOf(AttendanceRecord r) {
        if (r == null) return "NONE";
        boolean in = r.getCheckIn() != null;
        boolean out = r.getCheckOut() != null;
        if (out) return "CHECKED_OUT";
        if (in) return "IN_PROGRESS";
        return "NONE";
    }
}
