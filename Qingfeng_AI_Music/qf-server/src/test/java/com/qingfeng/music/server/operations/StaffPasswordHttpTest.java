package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.payment.DistributionPayments;
import com.qingfeng.music.server.web.app.DistributionController;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "spring.datasource.url=jdbc:h2:mem:ops_staff_passwords;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "server.address=127.0.0.1", "qingfeng.operations.enabled=true", "qingfeng.invite-gate.enabled=false",
        "qingfeng.operations.employee-login.enabled=true", "qingfeng.distribution.review-enabled=true",
        "qingfeng.operations.rbac.bootstrap-staff-id=" + StaffPasswordHttpTest.ADMIN_ID
})
@ActiveProfiles("test")
@Sql({"classpath:db/operations/V1__editorial.sql", "classpath:db/operations/V7__employee_rbac.sql",
        "classpath:db/operations/V8__employee_passwords.sql",
        "classpath:db/distribution/V1__orders_and_payments.sql", "classpath:db/distribution/V2__operations_workbench.sql",
        "classpath:db/distribution/V3__channel_management.sql", "classpath:db/distribution/V4__checkout_attempts.sql",
        "classpath:db/distribution/V5__review_and_delivery_details.sql",
        "classpath:db/distribution/V6__channel_refunds_and_payment_checks.sql"})
class StaffPasswordHttpTest {
    static final String ADMIN_ID = "e05f933c-c9bc-4c67-a66e-e4e43b788e60";
    private static final String ACCESS = "/api/admin/access";
    private static final String SESSION = "/api/admin/session";
    private static final Pattern FORM_CSRF = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired StaffPasswords passwords;
    @Autowired ApplicationContext application;
    private final ObjectMapper json = new ObjectMapper();

    @Test void employeePasswordsUseAssignedPermissionsAndInvalidateOldSessions() throws Exception {
        String adminPassword = UUID.randomUUID().toString();
        String initialPassword = UUID.randomUUID().toString().substring(0, 6);
        String replacementPassword = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO ops_staff (id,identity_key,display_name) VALUES (?,?,?)", ADMIN_ID,
                StaffPasswords.identity(ADMIN_ID), "Test administrator");
        jdbc.update("INSERT INTO ops_staff_password (staff_id,username,password_hash) VALUES (?,?,?)",
                ADMIN_ID, "ops.admin", passwords.hash(adminPassword));

        var admin = browser();
        assertEquals(401, get(admin, ACCESS).statusCode());
        var queue = "/api/admin/distribution/queue";
        assertEquals(401, get(admin, queue).statusCode());
        assertEquals(StaffPasswords.PATH, get(admin, OperationsLoginEntry.PATH).headers().firstValue("Location").orElseThrow());
        assertEquals(403, send(admin, "POST", StaffPasswords.PATH, "application/x-www-form-urlencoded", "username=ops.admin", null).statusCode());
        assertTrue(login(admin, "ops.admin", initialPassword).endsWith("?error=true"));
        assertEquals("/", URI.create(login(admin, "OPS.Admin", adminPassword)).getPath());
        var session = json(get(admin, SESSION));
        assertTrue(session.path("employee").path("canManageStaff").asBoolean());
        assertTrue(json(get(admin, queue)).path("items").isEmpty());
        assertTrue(application.getBeansOfType(DistributionController.class).isEmpty());
        assertTrue(application.getBeansOfType(DistributionPayments.class).isEmpty());
        String csrf = session.path("csrfToken").asText();

        var input = Map.of("username", "editor@company.example", "password", initialPassword,
                "name", "Restricted editor", "roles", List.of(), "direct", List.of("CONTENT_VIEW"));
        String create = ACCESS + "/employees/password";
        assertEquals(403, change(admin, "POST", create, input, null).statusCode());
        var tooShort = new java.util.HashMap<>(input);
        tooShort.put("password", initialPassword.substring(0, 5));
        assertEquals(422, change(admin, "POST", create, tooShort, csrf).statusCode());
        var employee = json(change(admin, "POST", create, input, csrf));
        assertEquals(input.get("username"), employee.path("username").asText());
        assertFalse(employee.toString().contains(initialPassword));
        assertEquals(409, change(admin, "POST", create, input, csrf).statusCode());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM ops_staff", Integer.class));
        String edit = ACCESS + "/employees/" + employee.path("id").asText();

        var editor = browser();
        assertEquals("/", URI.create(login(editor, "editor@company.example", initialPassword)).getPath());
        var editorSession = json(get(editor, SESSION));
        String editorCsrf = editorSession.path("csrfToken").asText();
        assertEquals(200, change(editor, "POST", "/api/admin/session/activity", Map.of(), editorCsrf).statusCode());
        assertEquals("Restricted editor", editorSession.path("employee").path("name").asText());
        assertEquals(200, get(editor, "/api/admin/placements").statusCode());
        assertEquals(403, get(editor, ACCESS).statusCode());
        assertEquals(403, get(editor, queue).statusCode());
        assertEquals(403, get(editor, "/api/admin/payments").statusCode());
        assertEquals(403, change(editor, "POST", create, input, editorSession.path("csrfToken").asText()).statusCode());

        var reset = Map.of("name", "Restricted editor", "active", true, "revision", 0,
                "roles", List.of(), "direct", List.of("CONTENT_VIEW"), "newPassword", replacementPassword);
        json(change(admin, "PUT", edit, reset, csrf));
        assertEquals(401, get(editor, SESSION).statusCode());
        assertEquals(401, change(editor, "POST", "/api/admin/session/activity", Map.of(), editorCsrf).statusCode());
        assertTrue(login(browser(), "editor@company.example", initialPassword).endsWith("?error=true"));
        var reauthenticated = browser();
        assertEquals("/", URI.create(login(reauthenticated, "editor@company.example", replacementPassword)).getPath());
        String renewedCsrf = json(get(reauthenticated, SESSION)).path("csrfToken").asText();

        json(change(admin, "PUT", edit, Map.of("name", "Restricted editor", "active", false,
                "revision", 1, "roles", List.of(), "direct", List.of()), csrf));
        assertEquals(401, get(reauthenticated, SESSION).statusCode());
        assertEquals(401, change(reauthenticated, "POST", "/api/admin/session/activity", Map.of(), renewedCsrf).statusCode());
        assertTrue(login(browser(), "editor@company.example", replacementPassword).endsWith("?error=true"));
        json(change(admin, "PUT", edit, Map.of("name", "Restricted editor", "active", true,
                "revision", 2, "roles", List.of(), "direct", List.of("CONTENT_VIEW")), csrf));
        assertEquals(401, get(reauthenticated, SESSION).statusCode());
        assertEquals("/", URI.create(login(browser(), "editor@company.example", replacementPassword)).getPath());
        String audit = json(get(admin, ACCESS + "/audit")).toString();
        assertTrue(audit.contains("BOOTSTRAP"));
        assertTrue(audit.contains("CREATE_EMPLOYEE"));
        assertTrue(audit.contains("RESET_PASSWORD"));
        assertTrue(audit.contains("DISABLE"));
        assertFalse(audit.contains(replacementPassword));
        assertFalse(audit.contains("$2a$"));
    }

    private String login(HttpClient client, String username, String password) throws Exception {
        var form = get(client, StaffPasswords.PATH);
        assertEquals(200, form.statusCode());
        var token = FORM_CSRF.matcher(form.body());
        assertTrue(token.find());
        var attempt = send(client, "POST", StaffPasswords.PATH, "application/x-www-form-urlencoded",
                "username=" + encode(username) + "&password=" + encode(password) + "&_csrf=" + encode(token.group(1)), null);
        assertEquals(302, attempt.statusCode(), attempt.body());
        return attempt.headers().firstValue("Location").orElseThrow();
    }

    private static HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return send(client, "GET", path, null, null, null);
    }

    private HttpResponse<String> change(HttpClient client, String method, String path, Object payload, String csrf) throws Exception {
        return send(client, method, path, "application/json", json.writeValueAsString(payload), csrf);
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, String type, String body, String csrf)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (type != null) request.header("Content-Type", type);
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
