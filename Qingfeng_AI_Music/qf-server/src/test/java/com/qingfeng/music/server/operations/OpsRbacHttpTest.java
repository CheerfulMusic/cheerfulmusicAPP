package com.qingfeng.music.server.operations;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "spring.datasource.url=jdbc:h2:mem:ops_rbac_http;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "server.address=127.0.0.1", "qingfeng.operations.enabled=true", "qingfeng.invite-gate.enabled=false",
        "qingfeng.operations.rbac.bootstrap-staff-id=" + OperationsPreviewFixture.STAFF_ID
})
@ActiveProfiles("test")
@Import(OperationsPreviewFixture.class)
class OpsRbacHttpTest {
    @Value("${local.server.port}") int port;
    private final ObjectMapper json = new ObjectMapper();
    private static final String ACCESS = "/api/admin/access";
    private static final String SESSION = "/api/admin/session";
    private static final String DRAFT = "/api/admin/placements/discover.featured";

    @Test void grantsAndRevokesAccessForTwoDistinctOidcLoginsWithAuditAndLastAdminProtection() throws Exception {
        var admin = browser();
        var unauthenticated = get(admin, ACCESS);
        assertEquals(401, unauthenticated.statusCode());
        String issuer = login(admin, false);
        var adminSession = ok(get(admin, SESSION));
        assertTrue(adminSession.path("employee").path("canManageStaff").asBoolean());
        String csrf = adminSession.path("csrfToken").asText();
        assertEquals(403, request(admin, "POST", "/api/admin/session/activity", null, null).statusCode());
        var renewed = ok(request(admin, "POST", "/api/admin/session/activity", null, csrf));
        assertEquals(adminSession.path("employee").path("id").asText(), renewed.path("employee").path("id").asText());
        var role = ok(request(admin, "POST", ACCESS + "/roles",
                Map.of("name", "Draft editor", "permissions", List.of("CONTENT_EDIT")), csrf));
        String roleId = role.path("id").asText();
        var account = Map.of("name", "Restricted editor", "issuer", issuer,
                "subject", OperationsPreviewFixture.PreviewIdentity.RESTRICTED,
                "roles", List.of(roleId), "direct", List.of());
        assertEquals(403, request(admin, "POST", ACCESS+"/employees", account, null).statusCode());
        var employee = ok(request(admin, "POST", ACCESS+"/employees", account, csrf));
        assertEquals(409, request(admin, "POST", ACCESS+"/employees", account, csrf).statusCode());
        String employeePath = ACCESS + "/employees/" + employee.path("id").asText();

        var restricted = browser();
        login(restricted, true);
        var session = ok(get(restricted, SESSION));
        assertEquals("Restricted editor", session.path("employee").path("name").asText());
        assertTrue(session.path("employee").path("canEdit").asBoolean());
        assertFalse(session.path("employee").path("canPublish").asBoolean());
        String restrictedCsrf = session.path("csrfToken").asText();
        assertEquals(200, get(restricted, "/api/admin/placements").statusCode());
        assertEquals(403, get(restricted, ACCESS).statusCode());
        assertEquals(403, get(restricted, "/api/admin/payments").statusCode());
        assertEquals(403, request(restricted, "PUT", ACCESS + "/roles/" + roleId,
                Map.of("name", "Rejected", "revision", 0, "permissions", List.of("STAFF_MANAGE")), restrictedCsrf).statusCode());
        var layout = Map.of("enabled", true, "items", List.of());
        assertEquals(200, request(restricted, "PUT", DRAFT+"/draft", Map.of("expectedDraftRevision",0,
                "expectedPublishedVersion",0,"layout",layout), restrictedCsrf).statusCode());
        assertEquals(403, get(restricted, DRAFT+"/publication-check?expectedDraftRevision=1&expectedPublishedVersion=0").statusCode());
        var repair = Map.of("expectedDraftRevision",1,"expectedPublishedVersion",1,"requestId",java.util.UUID.randomUUID().toString(),
                "songId","song-id","fromVersion",3,"toVersion",4);
        assertEquals(403, request(restricted,"POST",DRAFT+"/repair-reference",repair,restrictedCsrf).statusCode());
        assertEquals(403, request(admin,"POST",DRAFT+"/repair-reference",repair,null).statusCode());
        var invalidRepair = new java.util.HashMap<String,Object>(repair);
        invalidRepair.put("fromVersion",-1);
        assertEquals(400, request(admin,"POST",DRAFT+"/repair-reference",invalidRepair,csrf).statusCode());

        var editRole = Map.of("name", "Draft editor", "revision", 0, "permissions", List.of());
        ok(request(admin, "PUT", ACCESS + "/roles/" + roleId, editRole, csrf));
        assertEquals(409, request(admin, "PUT", ACCESS + "/roles/" + roleId, editRole, csrf).statusCode());
        assertEquals(403, get(restricted, "/api/admin/placements").statusCode());
        assertEquals(403, request(restricted, "PUT", DRAFT+"/draft", Map.of("expectedDraftRevision",1,
                "expectedPublishedVersion",0,"layout",layout), restrictedCsrf).statusCode());
        ok(request(admin, "PUT", employeePath, Map.of("name", "Restricted editor", "active", true, "revision", 0,
                "roles", List.of(roleId), "direct", List.of("CONTENT_EDIT")), csrf));
        assertTrue(ok(get(restricted, SESSION)).path("employee").path("canEdit").asBoolean());
        ok(request(admin, "PUT", employeePath, Map.of("name", "Restricted editor", "active", false, "revision", 1,
                "roles", List.of(), "direct", List.of()), csrf));
        assertEquals(403, get(restricted, SESSION).statusCode());
        var inactive = browser();
        login(inactive, true);
        assertEquals(403, get(inactive, SESSION).statusCode());
        assertEquals(409, request(admin, "PUT", ACCESS + "/employees/" + OperationsPreviewFixture.STAFF_ID,
                Map.of("name", "Admin", "active", false, "revision", 0, "roles", List.of(), "direct", List.of()), csrf).statusCode());
        assertEquals(200, get(admin, SESSION).statusCode());
        var history = ok(get(admin, ACCESS + "/audit")).path("items");
        assertTrue(history.toString().contains("SAVE_ROLE"));
        assertTrue(history.toString().contains("DISABLE"));
        assertTrue(history.toString().contains("BOOTSTRAP"));
        assertEquals(6, history.size(), history.toString());
    }

    private String login(HttpClient client, boolean restricted) throws Exception {
        var start = get(client, "/api/admin/auth/start/operations");
        assertEquals(302, start.statusCode());
        URI redirect = URI.create(location(start));
        var authorized = HttpRequest.newBuilder(redirect);
        if (restricted) authorized.header("X-QF-Preview-Identity", "restricted");
        var answer = client.send(authorized.GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(302, answer.statusCode());
        var callback = get(client, location(answer));
        assertEquals(302, callback.statusCode());
        assertFalse(location(callback).contains("signIn=failed"));
        return redirect.getScheme() + "://" + redirect.getAuthority();
    }

    private static String location(HttpResponse<?> result) { return result.headers().firstValue("Location").orElseThrow(); }
    private static HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }
    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return request(client, "GET", path, null, null);
    }
    private HttpResponse<String> request(HttpClient client, String verb, String path, Object body, String csrf) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port).resolve(path));
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        if (body != null) request.header("Content-Type", "application/json");
        return client.send(request.method(verb, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
    }
    private JsonNode ok(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
