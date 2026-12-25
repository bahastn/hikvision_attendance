package com.attendance.security;

import com.attendance.entity.CameraConfig;
import com.attendance.repository.CameraConfigRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end checks of sign-in, CSRF, module permissions, employee-group scoping
 * and the anti-escalation rules, through the real HTTP layer.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityIntegrationTest {

    // must not contain the username "admin" (password policy)
    private static final String ADMIN_PASSWORD = "Strong-Changed-2026";
    private static final String USER_PASSWORD = "Temp-Pass-12345";
    private static final String USER_NEW_PASSWORD = "Chosen-Pass-67890";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private CameraConfigRepository cameraRepository;
    @Autowired
    private JdbcTemplate jdbc;

    // ------------------------------------------------------------------ basics

    @Test
    void apiWithoutSignInReturns401() throws Exception {
        mvc.perform(get("/api/employees")).andExpect(status().isUnauthorized());
    }

    @Test
    void pageWithoutSignInRedirectsToLogin() throws Exception {
        mvc.perform(get("/employees"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    void oldHardcodedAdminPasswordNoLongerWorks() throws Exception {
        mvc.perform(formLogin("/login").user("admin").password("admin123"))
                .andExpect(redirectedUrl("/login?error"));
    }

    @Test
    void writesWithoutCsrfTokenAreRejected() throws Exception {
        MockHttpSession admin = admin();
        mvc.perform(post("/api/groups").session(admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"no-csrf\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void dashboardAndGroupReportPagesRender() throws Exception {
        MockHttpSession admin = admin();
        mvc.perform(get("/").session(admin))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("dash-group-rows")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("window.dashGroupI18n")));
        mvc.perform(get("/reports").session(admin))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("window.reportI18n")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/js/reports.js")));
        mvc.perform(get("/api/dashboard/groups").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.groups").isArray())
                .andExpect(jsonPath("$.data.totals.total").exists());
        mvc.perform(get("/api/dashboard/status/late").param("groupId", "all").param("date", "2026-12-21").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.date").value("2026-12-21"));
        mvc.perform(get("/api/dashboard/status/total").param("groupId", "all")
                        .param("date", "2026-12-01").param("to", "2026-12-03").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.to").value("2026-12-03"))
                .andExpect(jsonPath("$.data.kpis.total").exists());
        mvc.perform(get("/api/dashboard/status/total").param("groupId", "all")
                        .param("date", "2026-10-01").param("to", "2026-12-03").session(admin))
                .andExpect(status().isBadRequest());
    }

    @Test
    void securityHeadersArePresent() throws Exception {
        mvc.perform(get("/login"))
                .andExpect(header().exists("Content-Security-Policy"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "SAMEORIGIN"));
    }

    // ------------------------------------------------------------------ password rules

    @Test
    void newUserMustChangePasswordBeforeUsingTheApp() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        long role = createRole(admin, List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupA))));
        String username = createUser(admin, List.of(role));

        MockHttpSession user = login(username, USER_PASSWORD);
        mvc.perform(get("/api/employees").session(user))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.passwordChangeRequired").value(true));
        mvc.perform(get("/employees").session(user))
                .andExpect(redirectedUrl("/account/password"));

        changePassword(user, USER_PASSWORD, USER_NEW_PASSWORD);
        mvc.perform(get("/api/employees").session(user)).andExpect(status().isOk());
    }

    @Test
    void weakPasswordsAreRejected() throws Exception {
        MockHttpSession admin = admin();
        Map<String, Object> body = Map.of("username", "weak" + SEQ.incrementAndGet(),
                "password", "short1", "enabled", true, "roleIds", List.of());
        mvc.perform(post("/api/admin/users").session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void accountIsLockedAfterRepeatedFailures() throws Exception {
        MockHttpSession admin = admin();
        String username = createUser(admin, List.of());
        for (int i = 0; i < 5; i++) {
            mvc.perform(formLogin("/login").user(username).password("wrong-password-" + i))
                    .andExpect(redirectedUrl("/login?error"));
        }
        // correct password, but the account is now locked
        mvc.perform(formLogin("/login").user(username).password(USER_PASSWORD))
                .andExpect(redirectedUrl("/login?error"));
    }

    // ------------------------------------------------------------------ module + group scoping

    @Test
    void groupLimitedViewerOnlySeesOwnGroup() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        long groupB = createGroup(admin);
        long empA = createEmployee(admin, groupA);
        long empB = createEmployee(admin, groupB);

        long role = createRole(admin, List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupA))));
        MockHttpSession viewer = activeUser(admin, List.of(role));

        List<Long> visible = ids(mvc.perform(get("/api/employees").session(viewer))
                .andExpect(status().isOk()).andReturn());
        assertThat(visible).contains(empA).doesNotContain(empB);

        mvc.perform(get("/api/employees/" + empA).session(viewer)).andExpect(status().isOk());
        mvc.perform(get("/api/employees/" + empB).session(viewer)).andExpect(status().isForbidden());

        // VIEW only: no editing, even inside the own group
        mvc.perform(put("/api/employees/" + empA).session(viewer).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fullName\":\"x\"}"))
                .andExpect(status().isForbidden());

        // no permission at all on other modules
        mvc.perform(get("/api/cameras").session(viewer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/leaves").session(viewer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/users").session(viewer)).andExpect(status().isForbidden());
        mvc.perform(get("/cameras").session(viewer)).andExpect(status().isForbidden());
    }

    @Test
    void groupLimitedEditorCanOnlyCreateAndMoveWithinOwnGroups() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        long groupB = createGroup(admin);
        long empB = createEmployee(admin, groupB);

        long role = createRole(admin, List.of(grant("EMPLOYEES", List.of("MODIFY"), List.of(groupA))));
        MockHttpSession editor = activeUser(admin, List.of(role));

        // into own group: allowed
        long created = createEmployee(editor, groupA);
        assertThat(created).isPositive();

        // into another group, or without a group: refused
        mvc.perform(post("/api/employees").session(editor).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(employeeBody(groupB))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/employees").session(editor).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(employeeBody(null))))
                .andExpect(status().isForbidden());

        // moving own employee to a foreign group: refused
        Map<String, Object> move = employeeBody(groupB);
        mvc.perform(put("/api/employees/" + created).session(editor).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(move)))
                .andExpect(status().isForbidden());

        // MODIFY is not DELETE
        mvc.perform(delete("/api/employees/" + created + "/permanent").session(editor).with(csrf()))
                .andExpect(status().isForbidden());
        // foreign employee: refused
        mvc.perform(post("/api/employees/" + empB + "/deactivate").session(editor).with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    void employeeCategoryDefaultsUpdatesAndValidates() throws Exception {
        MockHttpSession admin = admin();
        Map<String, Object> body = employeeBody(null);

        MvcResult created = mvc.perform(post("/api/employees").session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.category").value("EMPLOYEE"))
                .andReturn();
        long employeeId = dataId(created);

        body.put("category", "manager");
        mvc.perform(put("/api/employees/" + employeeId).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.category").value("MANAGER"));

        body.put("category", "ADVISER");
        mvc.perform(put("/api/employees/" + employeeId).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.category").value("ADVISER"));

        body.put("category", "UNKNOWN");
        mvc.perform(put("/api/employees/" + employeeId).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false));
        mvc.perform(get("/api/employees/" + employeeId).session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.category").value("ADVISER"));

        Map<String, Object> multipartBody = employeeBody(null);
        mvc.perform(multipart("/api/employees/with-face").session(admin).with(csrf())
                        .param("employeeId", (String) multipartBody.get("employeeId"))
                        .param("fullName", (String) multipartBody.get("fullName"))
                        .param("category", "ADVISER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.category").value("ADVISER"));
    }

    @Test
    void revokingARoleTakesEffectImmediately() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        long role = createRole(admin, List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupA))));
        Map<String, Object> created = createUserReturningBody(admin, List.of(role));
        MockHttpSession user = activate((String) created.get("username"));
        mvc.perform(get("/api/employees").session(user)).andExpect(status().isOk());

        long userId = ((Number) created.get("id")).longValue();
        Map<String, Object> update = Map.of("fullName", "x", "enabled", true, "superAdmin", false, "roleIds", List.of());
        mvc.perform(put("/api/admin/users/" + userId).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(update)))
                .andExpect(status().isOk());

        mvc.perform(get("/api/employees").session(user)).andExpect(status().isForbidden());
    }

    @Test
    void disablingAUserEndsTheirSession() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        long role = createRole(admin, List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupA))));
        Map<String, Object> created = createUserReturningBody(admin, List.of(role));
        MockHttpSession user = activate((String) created.get("username"));

        long userId = ((Number) created.get("id")).longValue();
        Map<String, Object> update = Map.of("enabled", false, "superAdmin", false, "roleIds", List.of(role));
        mvc.perform(put("/api/admin/users/" + userId).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(update)))
                .andExpect(status().isOk());

        mvc.perform(get("/api/employees").session(user)).andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------ grant / anti-escalation

    @Test
    void groupManagerCanOnlyDelegateWhatTheyHold() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        long groupB = createGroup(admin);
        long managerRole = createRole(admin, List.of(
                grant("EMPLOYEES", List.of("MODIFY", "GRANT"), List.of(groupA)),
                grant("USER_MANAGEMENT", List.of("VIEW", "MODIFY"), null)));
        MockHttpSession manager = activeUser(admin, List.of(managerRole));

        // own group, actions they hold: allowed
        long delegated = createRole(manager, List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupA))));
        assertThat(delegated).isPositive();

        // other group: refused
        expectRoleRefused(manager, List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupB))));
        // all groups: refused
        expectRoleRefused(manager, List.of(grant("EMPLOYEES", List.of("VIEW"), null)));
        // an action they do not hold: refused
        expectRoleRefused(manager, List.of(grant("EMPLOYEES", List.of("DELETE"), List.of(groupA))));
        // a module without GRANT: refused (cannot hand out user management)
        expectRoleRefused(manager, List.of(grant("USER_MANAGEMENT", List.of("VIEW"), null)));

        // cannot create super admins
        Map<String, Object> superUser = Map.of("username", "su" + SEQ.incrementAndGet(), "password", USER_PASSWORD,
                "enabled", true, "superAdmin", true, "roleIds", List.of());
        mvc.perform(post("/api/admin/users").session(manager).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(superUser)))
                .andExpect(status().isForbidden());

        // cannot assign their own (non-delegable) manager role to someone else
        Map<String, Object> clone = Map.of("username", "clone" + SEQ.incrementAndGet(), "password", USER_PASSWORD,
                "enabled", true, "superAdmin", false, "roleIds", List.of(managerRole));
        mvc.perform(post("/api/admin/users").session(manager).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(clone)))
                .andExpect(status().isForbidden());

        // can create a user with the delegated role
        Map<String, Object> ok = Map.of("username", "deleg" + SEQ.incrementAndGet(), "password", USER_PASSWORD,
                "enabled", true, "superAdmin", false, "roleIds", List.of(delegated));
        mvc.perform(post("/api/admin/users").session(manager).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(ok)))
                .andExpect(status().isOk());
    }

    @Test
    void lastSuperAdminCannotBeDisabledOrDeleted() throws Exception {
        MockHttpSession admin = admin();
        JsonNode users = json.readTree(mvc.perform(get("/api/admin/users").session(admin))
                .andReturn().getResponse().getContentAsString()).get("data");
        long adminId = -1;
        for (JsonNode u : users) {
            if ("admin".equals(u.get("username").asText())) adminId = u.get("id").asLong();
        }
        Map<String, Object> demote = Map.of("enabled", true, "superAdmin", false, "roleIds", List.of());
        mvc.perform(put("/api/admin/users/" + adminId).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(demote)))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/admin/users/" + adminId).session(admin).with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void adminCannotResetOwnPasswordThroughAdminApi() throws Exception {
        MockHttpSession admin = admin();
        JsonNode users = json.readTree(mvc.perform(get("/api/admin/users").session(admin))
                .andReturn().getResponse().getContentAsString()).get("data");
        long adminId = -1;
        for (JsonNode u : users) {
            if ("admin".equals(u.get("username").asText())) adminId = u.get("id").asLong();
        }
        mvc.perform(post("/api/admin/users/" + adminId + "/reset-password").session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("newPassword", "Another-Pass-2026"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void limitedAdminCannotEditOrDeleteARoleHeldByAStrongerUser() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);

        // A strong role (all-groups employees) assigned to a user the limited admin cannot manage.
        long strongRole = createRole(admin, List.of(grant("EMPLOYEES", List.of("MODIFY"), null)));
        createUserReturningBody(admin, List.of(strongRole));

        // A limited admin who can manage users and employees only on group A, with grant.
        long adminRole = createRole(admin, List.of(
                grant("EMPLOYEES", List.of("MODIFY", "GRANT"), List.of(groupA)),
                grant("USER_MANAGEMENT", List.of("VIEW", "MODIFY", "DELETE"), null)));
        MockHttpSession limited = activeUser(admin, List.of(adminRole));

        // The strong role holds EMPLOYEES MODIFY on all groups, which the limited admin cannot grant,
        // so the role itself is not manageable - editing and deleting it are refused.
        Map<String, Object> edit = Map.of("name", "hijack" + SEQ.incrementAndGet(), "grants",
                List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupA))));
        mvc.perform(put("/api/admin/roles/" + strongRole).session(limited).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(edit)))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/admin/roles/" + strongRole).session(limited).with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    void faceImagesAreNotReadableAcrossGroupsOrWithoutPermission() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        long groupB = createGroup(admin);
        long empB = createEmployee(admin, groupB);

        // Place a real image on disk at the predictable enrolled path for empB.
        Path base = Paths.get(System.getProperty("user.dir"), "faces", "enrolled");
        Files.createDirectories(base);
        Path image = base.resolve("employee_" + empB + ".jpg");
        Files.write(image, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9});
        try {
            long role = createRole(admin, List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupA))));
            MockHttpSession groupAViewer = activeUser(admin, List.of(role));

            // group-A viewer cannot read a group-B employee's photo
            mvc.perform(get("/faces/enrolled/employee_" + empB + ".jpg").session(groupAViewer))
                    .andExpect(status().isForbidden());
            // super admin can
            mvc.perform(get("/faces/enrolled/employee_" + empB + ".jpg").session(admin))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Content-Type", MediaType.IMAGE_JPEG_VALUE));
            // not reachable without signing in (redirected to the login page)
            mvc.perform(get("/faces/enrolled/employee_" + empB + ".jpg"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrlPattern("**/login"));
            // path traversal is blocked (Spring's firewall rejects ".." with 400; our own
            // containment check would otherwise return 404 - either way nothing is served)
            int traversalStatus = mvc.perform(get("/faces/..%2fapplication.properties").session(admin))
                    .andReturn().getResponse().getStatus();
            assertThat(traversalStatus).isIn(400, 404);
        } finally {
            Files.deleteIfExists(image);
        }
    }

    @Test
    void changingACameraEndpointRequiresReenteringThePassword() throws Exception {
        MockHttpSession admin = admin();
        Map<String, Object> create = Map.of("cameraName", "Cam " + SEQ.incrementAndGet(),
                "ipAddress", "10.1.1.1", "port", 80, "username", "admin", "password", "Camera-Secret-9", "protocol", "http");
        long cameraId = dataId(mvc.perform(post("/api/cameras").session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(create)))
                .andExpect(status().isOk()).andReturn());

        // change the IP without supplying the password -> refused
        Map<String, Object> repoint = new java.util.HashMap<>();
        repoint.put("cameraName", "Cam");
        repoint.put("ipAddress", "10.9.9.9");
        repoint.put("port", 80);
        repoint.put("username", "admin");
        repoint.put("protocol", "http");
        repoint.put("isActive", true);
        mvc.perform(put("/api/cameras/" + cameraId).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(repoint)))
                .andExpect(status().isBadRequest());

        // same endpoint, only the name changed -> allowed without the password
        Map<String, Object> rename = new java.util.HashMap<>(repoint);
        rename.put("ipAddress", "10.1.1.1");
        rename.put("cameraName", "Renamed");
        mvc.perform(put("/api/cameras/" + cameraId).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(rename)))
                .andExpect(status().isOk());
    }

    @Test
    void employeeNamesWithMarkupAreRejected() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("employeeId", "X" + SEQ.incrementAndGet());
        body.put("fullName", "<script>alert(1)</script>");
        body.put("groupId", groupA);
        mvc.perform(post("/api/employees").session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ------------------------------------------------------------------ pages

    @Test
    void everyPageRendersForSuperAdmin() throws Exception {
        MockHttpSession admin = admin();
        // The Face Library was merged into Camera Photos: the old URL redirects there.
        mvc.perform(get("/face-library").session(admin))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/camera-photos"));
        for (String page : List.of("/", "/attendance", "/attendance-sync", "/employees", "/camera-photos",
                "/camera-sync","/face-matches", "/cameras", "/reports", "/live-view", "/leaves", "/groups",
                "/shifts", "/shift-rules", "/shift-schedule", "/settings", "/users", "/roles", "/account/password")) {
            mvc.perform(get(page).session(admin))
                    .andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("name=\"_csrf\"")));
        }
    }

    @Test
    void sidebarOnlyShowsPermittedPagesAndForbiddenPagesShow403() throws Exception {
        MockHttpSession admin = admin();
        long groupA = createGroup(admin);
        long role = createRole(admin, List.of(grant("EMPLOYEES", List.of("VIEW"), List.of(groupA))));
        MockHttpSession viewer = activeUser(admin, List.of(role));

        String html = mvc.perform(get("/employees").session(viewer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("href=\"/employees\"")
                .doesNotContain("href=\"/cameras\"")
                .doesNotContain("href=\"/users\"")
                .doesNotContain("href=\"/leaves\"");

        mvc.perform(get("/users").session(viewer)).andExpect(status().isForbidden());
    }

    // ------------------------------------------------------------------ data protection

    @Test
    void cameraPasswordsAreEncryptedAtRest() {
        CameraConfig camera = new CameraConfig();
        camera.setCameraName("enc-test");
        camera.setIpAddress("10.0.0.1");
        camera.setPassword("Camera-Secret-1");
        CameraConfig saved = cameraRepository.save(camera);

        String raw = jdbc.queryForObject("select password from camera_configs where id = ?", String.class, saved.getId());
        assertThat(raw).startsWith(FieldEncryptor.PREFIX).doesNotContain("Camera-Secret-1");
        assertThat(cameraRepository.findById(saved.getId()).orElseThrow().getPassword()).isEqualTo("Camera-Secret-1");
    }

    // ================================================================== helpers

    private static String adminPassword = "Bootstrap-Pass-2026";

    /** Signed-in super admin session (changes the bootstrap password the first time). */
    private synchronized MockHttpSession admin() throws Exception {
        MvcResult result = mvc.perform(formLogin("/login").user("admin").password(adminPassword)).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).isEqualTo("/");
        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        if (!ADMIN_PASSWORD.equals(adminPassword)) {
            changePassword(session, adminPassword, ADMIN_PASSWORD);
            adminPassword = ADMIN_PASSWORD;
        }
        return session;
    }

    private MockHttpSession login(String username, String password) throws Exception {
        MvcResult result = mvc.perform(formLogin("/login").user(username).password(password)).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).isEqualTo("/");
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    private void changePassword(MockHttpSession session, String current, String next) throws Exception {
        mvc.perform(post("/api/account/password").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("currentPassword", current, "newPassword", next))))
                .andExpect(status().isOk());
    }

    /** Create a user with these roles, sign in and complete the forced password change. */
    private MockHttpSession activeUser(MockHttpSession admin, List<Long> roleIds) throws Exception {
        return activate(createUser(admin, roleIds));
    }

    private MockHttpSession activate(String username) throws Exception {
        MockHttpSession session = login(username, USER_PASSWORD);
        changePassword(session, USER_PASSWORD, USER_NEW_PASSWORD);
        return session;
    }

    private String createUser(MockHttpSession admin, List<Long> roleIds) throws Exception {
        return (String) createUserReturningBody(admin, roleIds).get("username");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> createUserReturningBody(MockHttpSession admin, List<Long> roleIds) throws Exception {
        Map<String, Object> body = Map.of("username", "user" + SEQ.incrementAndGet(), "password", USER_PASSWORD,
                "enabled", true, "superAdmin", false, "roleIds", roleIds);
        MvcResult r = mvc.perform(post("/api/admin/users").session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn();
        return (Map<String, Object>) json.readValue(r.getResponse().getContentAsString(), Map.class).get("data");
    }

    private long createGroup(MockHttpSession session) throws Exception {
        Map<String, Object> body = Map.of("name", "Group " + SEQ.incrementAndGet());
        return dataId(mvc.perform(post("/api/groups").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn());
    }

    private Map<String, Object> employeeBody(Long groupId) {
        int n = SEQ.incrementAndGet();
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("employeeId", "E" + n);
        body.put("fullName", "Employee " + n);
        body.put("groupId", groupId);
        return body;
    }

    private long createEmployee(MockHttpSession session, Long groupId) throws Exception {
        MvcResult r = mvc.perform(post("/api/employees").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(employeeBody(groupId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andReturn();
        return dataId(r);
    }

    private static Map<String, Object> grant(String module, List<String> actions, List<Long> groupIds) {
        Map<String, Object> g = new java.util.HashMap<>();
        g.put("module", module);
        g.put("actions", actions);
        g.put("allGroups", groupIds == null);
        g.put("groupIds", groupIds == null ? List.of() : groupIds);
        return g;
    }

    private long createRole(MockHttpSession session, List<Map<String, Object>> grants) throws Exception {
        Map<String, Object> body = Map.of("name", "Role " + SEQ.incrementAndGet(), "grants", grants);
        return dataId(mvc.perform(post("/api/admin/roles").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn());
    }

    private void expectRoleRefused(MockHttpSession session, List<Map<String, Object>> grants) throws Exception {
        Map<String, Object> body = Map.of("name", "Refused " + SEQ.incrementAndGet(), "grants", grants);
        perform(post("/api/admin/roles").session(session).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)), 403);
    }

    private void perform(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        mvc.perform(request).andExpect(status().is(expectedStatus));
    }

    private long dataId(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString()).get("data").get("id").asLong();
    }

    private List<Long> ids(MvcResult result) throws Exception {
        List<Long> ids = new ArrayList<>();
        for (JsonNode n : json.readTree(result.getResponse().getContentAsString()).get("data")) {
            ids.add(n.get("id").asLong());
        }
        return ids;
    }
}
