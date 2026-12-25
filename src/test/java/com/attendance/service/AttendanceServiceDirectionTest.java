package com.attendance.service;

import com.attendance.dto.AttendanceDTO;
import com.attendance.entity.AttendanceRecord;
import com.attendance.entity.AttendanceRecord.AttendanceStatus;
import com.attendance.entity.Employee;
import com.attendance.repository.AttendanceRecordRepository;
import com.attendance.repository.EmployeeRepository;
import com.attendance.repository.LeaveRepository;
import com.attendance.websocket.AttendanceWebSocketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * Covers the camera-role-aware check-in / check-out state machine in
 * {@link AttendanceService#processDetection}: a stray exit becomes an anomaly, a re-entry reopens
 * the day, and a duplicate check-in is ignored.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AttendanceServiceDirectionTest {

    @Mock AttendanceRecordRepository attendanceRepository;
    @Mock EmployeeRepository employeeRepository;
    @Mock LeaveRepository leaveRepository;
    @Mock AttendanceWebSocketService webSocketService;
    @Mock ShiftService shiftService;
    @Mock ShiftScheduleService shiftScheduleService;

    AttendanceService service;

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 27);

    @BeforeEach
    void setUp() {
        service = new AttendanceService(attendanceRepository, employeeRepository, leaveRepository,
                webSocketService, shiftService, shiftScheduleService);
        ReflectionTestUtils.setField(service, "deduplicationSeconds", 60);
        ReflectionTestUtils.setField(service, "workStartTime", "08:00");
        ReflectionTestUtils.setField(service, "workEndTime", "17:00");

        Employee e = employee();
        when(employeeRepository.findByEmployeeId("E1")).thenReturn(Optional.of(e));
        // No shift configured -> service falls back to the work-start/end @Value defaults.
        when(shiftScheduleService.getEffectiveScheduleForEmployee(anyLong(), any())).thenReturn(null);
        when(shiftService.getShiftForEmployee(anyLong())).thenReturn(null);
        // Keep broadcastStats() harmless.
        when(attendanceRepository.findByAttendanceDate(any())).thenReturn(List.of());
        when(employeeRepository.findByIsActiveTrue()).thenReturn(List.of(e));
        when(leaveRepository.findActiveLeavesOnDate(any())).thenReturn(List.of());
        when(attendanceRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private static Employee employee() {
        Employee e = new Employee();
        e.setId(1L);
        e.setEmployeeId("E1");
        e.setFullName("Test One");
        e.setIsActive(true);
        return e;
    }

    private static long at(int hour, int minute) {
        return LocalDateTime.of(TODAY, java.time.LocalTime.of(hour, minute))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private AttendanceRecord detect(String direction, int hour, int minute) {
        AttendanceDTO dto = service.processDetection("E1", "cam", 95.0, direction, "/f.jpg",
                at(hour, minute), "CAMERA");
        return capturedSave();
    }

    private AttendanceRecord capturedSave() {
        ArgumentCaptor<AttendanceRecord> cap = ArgumentCaptor.forClass(AttendanceRecord.class);
        verify(attendanceRepository, atLeastOnce()).save(cap.capture());
        return cap.getValue();
    }

    @Test
    void checkInWithNoRecordCreatesOpenCheckIn() {
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY)).thenReturn(Optional.empty());

        AttendanceDTO dto = service.processDetection("E1", "cam", 95.0, "IN", "/f.jpg", at(8, 0), "CAMERA");

        AttendanceRecord saved = capturedSave();
        assertNotNull(saved.getCheckIn());
        assertNull(saved.getCheckOut());
        assertEquals("IN", saved.getDirection());
        assertEquals(AttendanceStatus.PRESENT, saved.getStatus());
        assertEquals("IN_PROGRESS", dto.getWorkState());
    }

    @Test
    void checkOutOnOpenRecordClosesItAndCountsHours() {
        AttendanceRecord open = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(TODAY)
                .checkIn(LocalDateTime.of(TODAY, java.time.LocalTime.of(8, 0)))
                .status(AttendanceStatus.PRESENT).build();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY)).thenReturn(Optional.of(open));

        AttendanceDTO dto = service.processDetection("E1", "cam", 95.0, "OUT", "/f.jpg", at(17, 0), "CAMERA");

        AttendanceRecord saved = capturedSave();
        assertNotNull(saved.getCheckOut());
        assertEquals(9.0, saved.getWorkHours(), 0.001);
        assertEquals("CHECKED_OUT", dto.getWorkState());
    }

    @Test
    void checkOutWithNoCheckInIsRecordedAsAnomaly() {
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY)).thenReturn(Optional.empty());

        AttendanceDTO dto = service.processDetection("E1", "cam", 95.0, "OUT", "/f.jpg", at(17, 0), "CAMERA");

        AttendanceRecord saved = capturedSave();
        assertNull(saved.getCheckIn());
        assertNotNull(saved.getCheckOut());
        assertEquals(AttendanceStatus.UNKNOWN, saved.getStatus());
        assertNotNull(saved.getNotes());
        assertTrue(saved.getNotes().toLowerCase().contains("without a check-in"));
        assertEquals("CHECKED_OUT", dto.getWorkState());
    }

    @Test
    void checkInAfterCheckOutReopensTheDay() {
        AttendanceRecord closed = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(TODAY)
                .checkIn(LocalDateTime.of(TODAY, java.time.LocalTime.of(8, 0)))
                .checkOut(LocalDateTime.of(TODAY, java.time.LocalTime.of(12, 0)))
                .workHours(4.0)
                .status(AttendanceStatus.PRESENT).build();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY)).thenReturn(Optional.of(closed));

        AttendanceDTO dto = service.processDetection("E1", "cam", 95.0, "IN", "/f.jpg", at(13, 0), "CAMERA");

        AttendanceRecord saved = capturedSave();
        assertNull(saved.getCheckOut(), "re-entry should clear the check-out");
        assertNull(saved.getWorkHours());
        assertEquals("IN_PROGRESS", dto.getWorkState());
    }

    @Test
    void duplicateCheckInWhileInWorkIsIgnored() {
        AttendanceRecord open = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(TODAY)
                .checkIn(LocalDateTime.of(TODAY, java.time.LocalTime.of(8, 0)))
                .status(AttendanceStatus.PRESENT).build();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY)).thenReturn(Optional.of(open));

        AttendanceDTO dto = service.processDetection("E1", "cam", 95.0, "IN", "/f.jpg", at(9, 0), "CAMERA");

        assertEquals("DUPLICATE", dto.getAction());
        assertEquals(LocalDateTime.of(TODAY, java.time.LocalTime.of(8, 0)), open.getCheckIn());
        assertNull(open.getCheckOut());
        assertEquals("IN_PROGRESS", dto.getWorkState());
    }

    // ---- Events applied in any order (entrance and exit camera are caught up one after the other) ----

    /** Make the repository behave like a one-row table for today, so several events can be replayed. */
    private java.util.concurrent.atomic.AtomicReference<AttendanceRecord> todayRow() {
        java.util.concurrent.atomic.AtomicReference<AttendanceRecord> row = new java.util.concurrent.atomic.AtomicReference<>();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY))
                .thenAnswer(inv -> Optional.ofNullable(row.get()));
        when(attendanceRepository.save(any())).thenAnswer(inv -> {
            row.set(inv.getArgument(0));
            return inv.getArgument(0);
        });
        return row;
    }

    private AttendanceDTO event(String direction, int hour, int minute, int second) {
        long millis = LocalDateTime.of(TODAY, java.time.LocalTime.of(hour, minute, second))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return service.processDetection("E1", "cam", 95.0, direction, "/f.jpg", millis, "CAMERA");
    }

    private static LocalDateTime time(int hour, int minute) {
        return LocalDateTime.of(TODAY, java.time.LocalTime.of(hour, minute));
    }

    @Test
    void firstEventsReportTheirAction() {
        todayRow();
        assertEquals("CHECK_IN", event("IN", 8, 0, 0).getAction());
        assertEquals("CHECK_OUT", event("OUT", 17, 0, 0).getAction());
    }

    @Test
    void earlierCheckInArrivingAfterTheCheckOutKeepsTheEmployeeCheckedOut() {
        var row = todayRow();

        event("OUT", 17, 0, 0);                     // exit camera caught up first
        AttendanceDTO dto = event("IN", 8, 0, 0);   // then the entrance camera

        assertEquals("CHECK_IN", dto.getAction());
        assertEquals("CHECKED_OUT", dto.getWorkState(), "an older entry must not reopen the day");
        assertEquals(time(8, 0), row.get().getCheckIn());
        assertEquals(time(17, 0), row.get().getCheckOut());
        assertEquals(9.0, row.get().getWorkHours(), 0.001);
        assertEquals(AttendanceStatus.PRESENT, row.get().getStatus());
        assertNull(row.get().getNotes(), "the 'check-out without a check-in' note no longer applies");
    }

    @Test
    void exitCameraFirstThenEntranceCameraEndsInWorkAfterAReEntry() {
        var row = todayRow();

        // True order: IN 08:00, OUT 12:00, IN 13:00. Replayed: exit camera first.
        event("OUT", 12, 0, 0);
        event("IN", 8, 0, 0);
        AttendanceDTO dto = event("IN", 13, 0, 0);

        assertEquals("IN_PROGRESS", dto.getWorkState());
        assertEquals(time(8, 0), row.get().getCheckIn());
        assertNull(row.get().getCheckOut());
    }

    @Test
    void olderCheckOutReplayedAfterAReEntryDoesNotCloseTheDay() {
        var row = todayRow();

        // True order: IN 08:00, OUT 12:00, IN 13:00. Replayed: entrance camera first.
        event("IN", 8, 0, 0);
        event("IN", 13, 0, 0);
        AttendanceDTO dto = event("OUT", 12, 0, 0);

        assertEquals("CHECK_OUT", dto.getAction());
        assertEquals("IN_PROGRESS", dto.getWorkState(), "they came back in after that exit");
        assertNull(row.get().getCheckOut());
    }

    @Test
    void olderCheckOutDoesNotReplaceALaterOne() {
        var row = todayRow();

        event("IN", 8, 0, 0);
        event("OUT", 17, 0, 0);
        event("OUT", 12, 0, 0);

        assertEquals(time(17, 0), row.get().getCheckOut());
        assertEquals(9.0, row.get().getWorkHours(), 0.001);
    }

    @Test
    void checkOutBeforeTheCheckInIsNotApplied() {
        var row = todayRow();

        event("IN", 8, 0, 0);
        AttendanceDTO dto = event("OUT", 7, 0, 0);

        assertEquals("IN_PROGRESS", dto.getWorkState());
        assertNull(row.get().getCheckOut());
    }

    @Test
    void laterCheckOutMovesTheCheckOutTime() {
        var row = todayRow();

        event("IN", 8, 0, 0);
        event("OUT", 12, 0, 0);
        event("OUT", 17, 0, 0);

        assertEquals(time(17, 0), row.get().getCheckOut());
    }

    @Test
    void oppositeCameraWithinTheFlipWindowIsIgnored() {
        ReflectionTestUtils.setField(service, "directionFlipSeconds", 60);
        var row = todayRow();

        event("IN", 8, 0, 0);
        AttendanceDTO out = event("OUT", 8, 0, 20);   // exit camera saw them at the same door
        assertEquals("DUPLICATE", out.getAction());
        assertNull(row.get().getCheckOut());

        event("OUT", 17, 0, 0);
        AttendanceDTO in = event("IN", 17, 0, 30);    // entrance camera saw them leaving
        assertEquals("DUPLICATE", in.getAction());
        assertEquals("CHECKED_OUT", in.getWorkState());
        assertEquals(time(17, 0), row.get().getCheckOut());
    }

    @Test
    void checkOutAfterMidnightClosesYesterdaysNightShift() {
        ReflectionTestUtils.setField(service, "overnightCheckoutMaxHours", 16);
        when(shiftService.getShiftForEmployee(anyLong())).thenReturn(nightShift());
        LocalDate yesterday = TODAY.minusDays(1);
        AttendanceRecord night = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(yesterday)
                .checkIn(LocalDateTime.of(yesterday, java.time.LocalTime.of(22, 0)))
                .status(AttendanceStatus.PRESENT).build();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY))
                .thenReturn(Optional.empty());
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, yesterday))
                .thenReturn(Optional.of(night));

        AttendanceDTO dto = service.processDetection("E1", "cam", 95.0, "OUT", "/f.jpg", at(6, 0), "CAMERA");

        AttendanceRecord saved = capturedSave();
        assertSame(night, saved, "the check-out belongs to the shift that started yesterday");
        assertEquals(time(6, 0), saved.getCheckOut());
        assertEquals(8.0, saved.getWorkHours(), 0.001);
        assertEquals("CHECKED_OUT", dto.getWorkState());
    }

    @Test
    void anOldOpenRecordIsNotClosedByTheNextDaysCheckOut() {
        ReflectionTestUtils.setField(service, "overnightCheckoutMaxHours", 16);
        LocalDate yesterday = TODAY.minusDays(1);
        AttendanceRecord forgotten = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(yesterday)
                .checkIn(LocalDateTime.of(yesterday, java.time.LocalTime.of(8, 0)))
                .status(AttendanceStatus.PRESENT).build();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY))
                .thenReturn(Optional.empty());
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, yesterday))
                .thenReturn(Optional.of(forgotten));

        service.processDetection("E1", "cam", 95.0, "OUT", "/f.jpg", at(17, 0), "CAMERA");

        assertNull(forgotten.getCheckOut());
        assertEquals(TODAY, capturedSave().getAttendanceDate());
    }

    private static com.attendance.entity.Shift nightShift() {
        com.attendance.entity.Shift shift = new com.attendance.entity.Shift();
        shift.setStartTime(java.time.LocalTime.of(22, 0));
        shift.setEndTime(java.time.LocalTime.of(6, 0));
        return shift;
    }

    @Test
    void entranceSightingAfterMidnightStaysOnTheNightShiftRecord() {
        ReflectionTestUtils.setField(service, "overnightCheckoutMaxHours", 16);
        when(shiftService.getShiftForEmployee(anyLong())).thenReturn(nightShift());
        LocalDate yesterday = TODAY.minusDays(1);
        AttendanceRecord night = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(yesterday)
                .checkIn(LocalDateTime.of(yesterday, java.time.LocalTime.of(22, 0)))
                .status(AttendanceStatus.PRESENT).build();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY))
                .thenReturn(Optional.empty());
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, yesterday))
                .thenReturn(Optional.of(night));

        AttendanceDTO seen = service.processDetection("E1", "cam", 95.0, "IN", "/f.jpg", at(2, 0), "CAMERA");
        assertEquals("DUPLICATE", seen.getAction());
        assertEquals(yesterday, seen.getAttendanceDate(), "no new day is opened in the middle of the shift");

        service.processDetection("E1", "cam", 95.0, "OUT", "/f.jpg", at(6, 0), "CAMERA");
        assertEquals(time(6, 0), night.getCheckOut());
        assertEquals(8.0, night.getWorkHours(), 0.001);
    }

    @Test
    void entranceCameraSeeingThemLeaveDoesNotBlockTheCheckOut() {
        ReflectionTestUtils.setField(service, "directionFlipSeconds", 60);
        var row = todayRow();

        event("IN", 8, 0, 0);
        assertEquals("DUPLICATE", event("IN", 16, 59, 40).getAction());   // walking out past the entrance camera
        AttendanceDTO out = event("OUT", 17, 0, 0);

        assertEquals("CHECK_OUT", out.getAction());
        assertEquals("CHECKED_OUT", out.getWorkState());
        assertEquals(time(17, 0), row.get().getCheckOut());
    }

    @Test
    void checkOutStillAppliesWhenTheEntranceSightingSecondsLaterWasProcessedFirst() {
        ReflectionTestUtils.setField(service, "directionFlipSeconds", 60);
        var row = todayRow();

        event("IN", 8, 0, 0);
        event("IN", 17, 0, 20);
        AttendanceDTO out = event("OUT", 17, 0, 0);

        assertEquals("CHECKED_OUT", out.getWorkState());
        assertEquals(time(17, 0), row.get().getCheckOut());
    }

    @Test
    void exitCameraSeeingThemArriveFirstDoesNotSwallowTheCheckIn() {
        ReflectionTestUtils.setField(service, "directionFlipSeconds", 60);
        var row = todayRow();

        event("OUT", 7, 59, 50);
        AttendanceDTO in = event("IN", 8, 0, 0);

        assertEquals("CHECK_IN", in.getAction());
        assertEquals("IN_PROGRESS", in.getWorkState());
        assertEquals(time(8, 0), row.get().getCheckIn());
        assertNull(row.get().getCheckOut());
        assertNull(row.get().getNotes());
    }

    @Test
    void theSameEventProcessedTwiceReportsTheSameAction() {
        todayRow();

        assertEquals("CHECK_IN", event("IN", 8, 0, 0).getAction());
        assertEquals("CHECK_IN", event("IN", 8, 0, 0).getAction());
        assertEquals("CHECK_OUT", event("OUT", 17, 0, 0).getAction());
        assertEquals("CHECK_OUT", event("OUT", 17, 0, 0).getAction());
    }

    @Test
    void automaticCameraChecksADayWorkerInAfterAForgottenCheckOut() {
        ReflectionTestUtils.setField(service, "overnightCheckoutMaxHours", 16);
        LocalDate yesterday = TODAY.minusDays(1);
        AttendanceRecord forgotten = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(yesterday)
                .checkIn(LocalDateTime.of(yesterday, java.time.LocalTime.of(17, 2)))
                .status(AttendanceStatus.PRESENT).build();
        when(employeeRepository.findById(1L)).thenReturn(Optional.of(employee()));
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY))
                .thenReturn(Optional.empty());
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, yesterday))
                .thenReturn(Optional.of(forgotten));

        assertEquals("IN", service.resolveDirection(
                camera(com.attendance.entity.CameraConfig.CameraDirection.AUTO), 1L, at(8, 0)));
    }

    // ---- Camera role -> direction ----

    private static com.attendance.entity.CameraConfig camera(com.attendance.entity.CameraConfig.CameraDirection role) {
        com.attendance.entity.CameraConfig c = new com.attendance.entity.CameraConfig();
        c.setId(7L);
        c.setDirectionRole(role);
        return c;
    }

    @Test
    void cameraRoleDecidesTheDirection() {
        AttendanceRecord open = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(TODAY).checkIn(time(8, 0)).build();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY))
                .thenReturn(Optional.of(open));

        // Fixed roles ignore the employee's state.
        assertEquals("IN", service.resolveDirection(
                camera(com.attendance.entity.CameraConfig.CameraDirection.CHECK_IN), 1L, at(9, 0)));
        assertEquals("OUT", service.resolveDirection(
                camera(com.attendance.entity.CameraConfig.CameraDirection.CHECK_OUT), 1L, at(9, 0)));
        // Automatic (and a camera with no role stored): in work -> the next sighting is a check-out.
        assertEquals("OUT", service.resolveDirection(
                camera(com.attendance.entity.CameraConfig.CameraDirection.AUTO), 1L, at(9, 0)));
        assertEquals("OUT", service.resolveDirection(camera(null), 1L, at(9, 0)));
        assertEquals("OUT", service.resolveDirection(null, 1L, at(9, 0)));
    }

    @Test
    void automaticCameraChecksInWhenNotInWork() {
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(anyLong(), any()))
                .thenReturn(Optional.empty());
        assertEquals("IN", service.resolveDirection(
                camera(com.attendance.entity.CameraConfig.CameraDirection.AUTO), 1L, at(8, 0)));

        AttendanceRecord closed = AttendanceRecord.builder()
                .employee(employee()).attendanceDate(TODAY).checkIn(time(8, 0)).checkOut(time(12, 0)).build();
        when(attendanceRepository.findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(1L, TODAY))
                .thenReturn(Optional.of(closed));
        assertEquals("IN", service.resolveDirection(
                camera(com.attendance.entity.CameraConfig.CameraDirection.AUTO), 1L, at(13, 0)));
    }

    @Test
    void workStateHelperMapsPunchesToPresence() {
        assertEquals("NONE", AttendanceService.workStateOf(null));
        AttendanceRecord open = AttendanceRecord.builder()
                .checkIn(LocalDateTime.now()).build();
        assertEquals("IN_PROGRESS", AttendanceService.workStateOf(open));
        AttendanceRecord closed = AttendanceRecord.builder()
                .checkIn(LocalDateTime.now()).checkOut(LocalDateTime.now()).build();
        assertEquals("CHECKED_OUT", AttendanceService.workStateOf(closed));
    }
}
