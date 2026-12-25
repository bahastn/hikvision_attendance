package com.attendance.service;

import com.attendance.entity.AttendanceRecord;
import com.attendance.entity.AttendanceRecord.AttendanceStatus;
import com.attendance.entity.Employee;
import com.attendance.entity.EmployeeGroup;
import com.attendance.entity.Leave;
import com.attendance.entity.LeaveType;
import com.attendance.repository.AttendanceRecordRepository;
import com.attendance.repository.EmployeeGroupRepository;
import com.attendance.repository.EmployeeRepository;
import com.attendance.repository.LeaveRepository;
import com.attendance.repository.LeaveTypeRepository;
import com.attendance.security.GroupScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Per-group dashboard tiles must match the length of the report list each tile opens. */
@DataJpaTest
@ActiveProfiles("test")
class DashboardGroupsTest {

    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private EmployeeGroupRepository groupRepository;
    @Autowired private AttendanceRecordRepository attendanceRepository;
    @Autowired private LeaveRepository leaveRepository;
    @Autowired private LeaveTypeRepository leaveTypeRepository;

    private final AttendanceService attendanceService = mock(AttendanceService.class);
    private DashboardService service;
    private EmployeeGroup g1, g2;
    private Employee absentee;
    private final LocalDate day = LocalDate.of(2026, 12, 21);

    @BeforeEach
    void setUp() {
        service = new DashboardService(employeeRepository, attendanceRepository, leaveRepository,
                attendanceService, groupRepository);
        g1 = groupRepository.save(EmployeeGroup.builder().name("G1").build());
        g2 = groupRepository.save(EmployeeGroup.builder().name("G2").build());

        Employee a = emp("E1", g1), b = emp("E2", g1), c = emp("E3", g2);
        absentee = emp("E4", g2);
        emp("E5", null);

        rec(a, AttendanceStatus.PRESENT, true);   // checked out
        rec(b, AttendanceStatus.LATE, false);     // late, still in work
        rec(c, AttendanceStatus.PRESENT, false);  // in work
        when(attendanceService.getAbsentEmployees(any())).thenReturn(List.of(absentee));
    }

    private Employee emp(String code, EmployeeGroup g) {
        return employeeRepository.save(Employee.builder().employeeId(code).fullName(code).isActive(true).group(g).build());
    }

    private void rec(Employee e, AttendanceStatus s, boolean out) {
        attendanceRepository.save(AttendanceRecord.builder().employee(e).attendanceDate(day)
                .checkIn(day.atTime(8, 0)).checkOut(out ? day.atTime(16, 0) : null).status(s).build());
    }

    private void leaveOn(Employee e, LocalDate date) {
        LeaveType type = leaveTypeRepository.save(LeaveType.builder().code("ANNUAL").nameEn("Annual").nameKu("Annual").build());
        leaveRepository.save(Leave.builder().employee(e).leaveType(type).startDate(date).endDate(date)
                .status(Leave.LeaveStatus.APPROVED).build());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> kpis(Map<String, Object> overview, int index) {
        List<Map<String, Object>> groups = (List<Map<String, Object>>) overview.get("groups");
        return (Map<String, Object>) groups.get(index).get("kpis");
    }

    @Test
    @SuppressWarnings("unchecked")
    void groupRowsCountAndMatchStatusLists() {
        Map<String, Object> ov = service.getGroupsOverview(GroupScope.ALL, day);
        List<Map<String, Object>> groups = (List<Map<String, Object>>) ov.get("groups");
        assertThat(groups).extracting(m -> m.get("key")).containsExactly(String.valueOf(g1.getId()), String.valueOf(g2.getId()), "none");

        Map<String, Object> k1 = kpis(ov, 0);
        assertThat(k1.get("total")).isEqualTo(2L);
        assertThat(k1.get("present")).isEqualTo(2L);
        assertThat(k1.get("late")).isEqualTo(1L);
        assertThat(k1.get("inwork")).isEqualTo(1L);
        assertThat(k1.get("checkedout")).isEqualTo(1L);
        assertThat(k1.get("presentPct")).isEqualTo(100);
        assertThat(kpis(ov, 1).get("absent")).isEqualTo(1L);
        assertThat(kpis(ov, 2).get("total")).isEqualTo(1L);

        for (Map<String, Object> g : groups) {
            Map<String, Object> k = (Map<String, Object>) g.get("kpis");
            for (String status : DashboardService.GROUP_STATUS_KEYS) {
                Map<String, Object> list = service.getStatusList(GroupScope.ALL, status, (String) g.get("key"), day);
                assertThat(((Number) list.get("count")).longValue()).as(g.get("key") + "/" + status)
                        .isEqualTo(((Number) k.get(status)).longValue());
            }
        }
        Map<String, Object> totals = (Map<String, Object>) ov.get("totals");
        assertThat(totals.get("total")).isEqualTo(5L);
        assertThat(service.getStatusList(GroupScope.ALL, "total", "all", day).get("count")).isEqualTo(5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void totalListFlagsAbsentAndOnLeave() {
        Employee onLeave = emp("E6", g2);
        leaveOn(onLeave, day);
        List<Map<String, Object>> rows = (List<Map<String, Object>>)
                service.getStatusList(GroupScope.ALL, "total", "all", day).get("employees");
        assertThat(rows).filteredOn(m -> Boolean.TRUE.equals(m.get("absent")))
                .extracting(m -> m.get("employeeId")).containsExactly("E4");
        assertThat(rows).filteredOn(m -> Boolean.TRUE.equals(m.get("onLeave")))
                .extracting(m -> m.get("employeeId")).containsExactly("E6");
    }

    @Test
    @SuppressWarnings("unchecked")
    void periodHasOneRowPerEmployeePerDayAndCountsMatch() {
        LocalDate next = day.plusDays(1);
        when(attendanceService.getAbsentEmployees(next)).thenReturn(List.of());
        attendanceRepository.save(AttendanceRecord.builder().employee(absentee).attendanceDate(next)
                .checkIn(next.atTime(9, 0)).status(AttendanceStatus.LATE).build());

        Map<String, Object> total = service.getStatusRange(GroupScope.ALL, "total", "all", day, next);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) total.get("employees");
        // E1, E2 (g1), E3, E4 absent (g2) on day one; E4 late on day two. E5 has nothing to report.
        assertThat(rows).extracting(m -> m.get("employeeId") + "@" + m.get("date"))
                .containsExactly("E1@" + day, "E2@" + day, "E3@" + day, "E4@" + day, "E4@" + next);
        Map<String, Long> kpis = (Map<String, Long>) total.get("kpis");
        assertThat(kpis.get("total")).isEqualTo(5L);
        assertThat(kpis.get("late")).isEqualTo(2L);
        for (String status : DashboardService.GROUP_STATUS_KEYS) {
            if (status.equals("total")) continue;
            assertThat(service.getStatusRange(GroupScope.ALL, status, "all", day, next).get("count"))
                    .as(status).isEqualTo(kpis.get(status).intValue());
        }
        assertThat(((Map<String, Long>) service.getStatusRange(GroupScope.ALL, "total",
                String.valueOf(g2.getId()), day, next).get("kpis")).get("total")).isEqualTo(2L);
    }

    @Test
    void periodStopsTodayAndIsLimited() {
        LocalDate today = LocalDate.now();
        assertThat(service.getStatusRange(GroupScope.ALL, "absent", "all", today.minusDays(1), today.plusDays(5)))
                .containsEntry("to", today.toString()).containsEntry("count", 2);
        assertThatThrownBy(() -> service.getStatusRange(GroupScope.ALL, "absent", "all", today.plusDays(1), today.plusDays(2)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.getStatusRange(GroupScope.ALL, "total", "all", day, day.minusDays(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.getStatusRange(GroupScope.ALL, "total", "all", day.minusDays(31), day))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void limitedScopeHidesOtherGroupsAndUnassigned() {
        GroupScope only2 = GroupScope.of(List.of(g2.getId()));
        Map<String, Object> ov = service.getGroupsOverview(only2, day);
        List<Map<String, Object>> groups = (List<Map<String, Object>>) ov.get("groups");
        assertThat(groups).extracting(m -> m.get("name")).containsExactly("G2");
        // Asking for a group outside the scope returns nothing.
        assertThat(service.getStatusList(only2, "total", String.valueOf(g1.getId()), day).get("count")).isEqualTo(0);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) service.getStatusList(only2, "absent", "all", day).get("employees");
        assertThat(rows).extracting(m -> m.get("employeeId")).containsExactly("E4");
        assertThat(rows.get(0).get("groupName")).isEqualTo("G2");
    }
}
