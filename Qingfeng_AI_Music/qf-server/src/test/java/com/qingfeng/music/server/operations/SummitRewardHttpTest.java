package com.qingfeng.music.server.operations;

import com.qingfeng.music.generation.application.ExecutionRepository;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.work.api.WorkApi;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "spring.datasource.url=jdbc:h2:mem:summit_rewards_http;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "server.address=127.0.0.1", "qingfeng.invite-gate.enabled=false", "qingfeng.operations.enabled=true",
        "qingfeng.operations.employee-login.enabled=true",
        "qingfeng.summit.new-york.qr-key=local-test-key-for-summit-certificate-flow",
        "qingfeng.summit.new-york.opens-at=2020-01-01T00:00:00",
        "qingfeng.summit.new-york.closes-at=2099-01-01T00:00:00",
        "qingfeng.summit.new-york.rewards.enabled=true",
        "qingfeng.summit.new-york.rewards.opens-at=2020-01-01T00:00:00",
        "qingfeng.summit.new-york.rewards.closes-at=2099-01-01T00:00:00",
        "qingfeng.summit.new-york.rewards.claim-closes-at=2099-01-02T00:00:00",
        "spring.sql.init.schema-locations=classpath:db/test/audio_version_annotations.sql,classpath:db/migration/V62__summit_check_in.sql,classpath:db/migration/V66__summit_panda_rewards.sql,classpath:db/migration/V73__summit_creator_certificates.sql,classpath:db/migration/V74__summit_panda_inventory.sql,classpath:db/operations/V1__editorial.sql,classpath:db/operations/V7__employee_rbac.sql,classpath:db/operations/V8__employee_passwords.sql,classpath:db/operations/V9__summit_reward_permission.sql"
})
@ActiveProfiles("test")
class SummitRewardHttpTest {
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate db;
    @Autowired StaffPasswords passwords;
    @Autowired IdentityApi identity;
    @Autowired WorkApi works;
    @Autowired ExecutionRepository executions;
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Browser(HttpClient http, CookieManager cookies) {}
    private URI base() { return URI.create("http://127.0.0.1:" + port); }

    @Test
    void realArchiveHookAwardsAndAuthenticatedEmployeeWithPermissionCanRedeemOnce() throws Exception {
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ops_access_role_permission WHERE role_id='administrator' AND permission='SUMMIT_REWARDS_REDEEM'", Integer.class));
        var anonymous = browser();
        assertEquals(401, get(anonymous, "/api/admin/summit-rewards").statusCode());
        assertEquals(401, get(anonymous, "/api/app/summit/reward").statusCode());
        var creator = browser();
        var guest = identity.create();
        setSession(creator, guest.token());
        var csrf = ok(get(creator, "/api/public/csrf")).path("token").asText();
        assertTrue(ok(post(creator, "/api/public/summit/scan",
                Map.of("key", "local-test-key-for-summit-certificate-flow"), csrf)).path("accepted").asBoolean());
        var waiting = ok(get(creator, "/api/public/summit/status"));
        assertTrue(waiting.path("awaitingLogin").asBoolean());
        assertFalse(waiting.path("qualified").asBoolean());
        // Local stand-in for the identity provider's verified response; the application creates the real account session.
        var owner = identity.signInWithGoogle(guest.token(), guest.creatorId(), "summit-test-subject",
                "guest@example.test", "Summit Guest");
        setSession(creator, owner.token());
        assertTrue(ok(post(creator, "/api/app/summit/check-in", Map.of(), csrf)).path("qualified").asBoolean());
        var started = ok(post(creator, "/api/app/summit/work",
                Map.of("requestId", UUID.randomUUID().toString(), "chinese", false), csrf));
        var work = works.update(owner.creatorId(), started.path("id").asText(), started.path("version").asLong(),
                new WorkApi.Draft("", "New York AI Summit", "", "", "", "Fixture song", "AUTO"));
        String task = UUID.randomUUID().toString(), asset = UUID.randomUUID().toString(), revision = UUID.randomUUID().toString();
        db.update("INSERT INTO lyric_revision(id,work_id,work_version,title,lyrics,source,confirmed,created_at) VALUES (?,?,0,'Fixture song','Fixture lyric','MANUAL',TRUE,CURRENT_TIMESTAMP)", revision, work.id());
        db.update("""
                INSERT INTO media_asset(id,work_id,storage_key,origin,content_type,byte_size,sha256,created_at,generation_task_id)
                VALUES (?,?,'local:fixture','GENERATED','audio/mpeg',1,?,CURRENT_TIMESTAMP,?)
                """, asset, work.id(), "0".repeat(64), task);
        db.update("""
                INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,provider,status,created_at,asset_id,lease_token)
                VALUES (?,?,?,0,?,'Fixture song','Fixture lyric','','fixture','SAVING',CURRENT_TIMESTAMP,?,'fixture-lease')
                """, task, work.id(), revision, UUID.randomUUID().toString(), asset);
        assertTrue(ok(get(creator, "/api/app/summit/reward/certificate")).path("certificate").isNull());
        assertEquals("PENDING", ok(get(creator, "/api/app/summit/reward?work=" + work.id())).path("state").asText());
        db.update("UPDATE generation_task SET asset_id=NULL WHERE id=?", task);
        executions.succeeded(task, "fixture-lease", asset, Instant.now());
        var certificate = ok(get(creator, "/api/app/summit/reward/certificate")).path("certificate");
        assertEquals(work.id(), certificate.path("workId").asText());
        assertEquals("Fixture song", certificate.path("songTitle").asText());
        String publicArtist = UUID.randomUUID().toString();
        db.update("INSERT INTO artist_profile(creator_id,public_id,stage_name,tagline,published) VALUES (?,?,?,'',FALSE)",
                owner.creatorId(), publicArtist, "Public stage name");
        String honorPath = "/api/public/artists/" + publicArtist + "/summit-certificate";
        assertEquals(404, get(anonymous, honorPath).statusCode());
        db.update("UPDATE artist_profile SET published=TRUE WHERE creator_id=?", owner.creatorId());
        var publicHonor = ok(get(anonymous, honorPath)).path("certificate");
        assertEquals(2, publicHonor.size());
        assertEquals("Public stage name", publicHonor.path("creatorName").asText());
        assertFalse(publicHonor.path("issuedAt").asText().isBlank());
        assertFalse(publicHonor.has("workId"));
        assertFalse(publicHonor.has("songTitle"));
        assertFalse(publicHonor.has("badgeNumber"));
        db.update("UPDATE artist_profile SET published=FALSE WHERE creator_id=?", owner.creatorId());
        assertEquals(404, get(anonymous, honorPath).statusCode());
        assertTrue(ok(post(creator,"/api/app/summit/reward/certificate-acknowledge",Map.of(),csrf)).path("show").asBoolean());
        var reward = ok(get(creator, "/api/app/summit/reward?work=" + work.id()));
        assertEquals("AWARDED", reward.path("state").asText());
        assertEquals("NYC-001", reward.path("badgeNumber").asText());
        assertEquals(1, db.queryForObject("SELECT issued FROM summit_reward_campaign", Integer.class));
        executions.succeeded(task, "fixture-lease", asset, Instant.now());
        assertEquals(1, db.queryForObject("SELECT issued FROM summit_reward_campaign", Integer.class));
        assertEquals(403, post(creator, "/api/app/summit/reward/code", Map.of(), null).statusCode());
        assertTrue(ok(post(creator, "/api/app/summit/reward/acknowledge", Map.of(), csrf)).path("show").asBoolean());
        assertFalse(ok(post(creator, "/api/app/summit/reward/acknowledge", Map.of(), csrf)).path("show").asBoolean());
        String code = ok(post(creator, "/api/app/summit/reward/code", Map.of(), csrf)).path("code").asText();

        String staffId = UUID.randomUUID().toString(), password = "FixturePassword_123";
        db.update("INSERT INTO ops_staff(id,identity_key,display_name) VALUES (?,?,?)", staffId, StaffPasswords.identity(staffId), "Pickup staff");
        db.update("INSERT INTO ops_staff_password(staff_id,username,password_hash) VALUES (?,?,?)", staffId, "panda.staff", passwords.hash(password));
        db.update("INSERT INTO ops_access_employee(staff_id) VALUES (?)", staffId);
        var staff = browser();
        login(staff, "panda.staff", password);
        String employeeCsrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asText();
        assertEquals(403, get(staff, "/api/admin/summit-rewards").statusCode());
        assertEquals(403, post(staff, "/api/admin/summit-rewards/lookup", Map.of("code", code), employeeCsrf).statusCode());
        db.update("INSERT INTO ops_access_employee_permission(staff_id,permission) VALUES (?,'SUMMIT_REWARDS_REDEEM')", staffId);
        assertTrue(ok(get(staff, "/api/admin/session")).path("employee").path("canRedeemSummitRewards").asBoolean());
        assertEquals(403, post(staff, "/api/admin/summit-rewards/lookup", Map.of("code", code), null).statusCode());
        assertEquals("NYC-001", ok(post(staff, "/api/admin/summit-rewards/lookup", Map.of("code", code), employeeCsrf)).path("badgeNumber").asText());
        var input = Map.of("rewardId", reward.path("id").asText(), "code", code, "requestId", UUID.randomUUID().toString());
        assertEquals("CLAIMED", ok(post(staff, "/api/admin/summit-rewards/redeem", input, employeeCsrf)).path("state").asText());
        assertEquals("CLAIMED", ok(post(staff, "/api/admin/summit-rewards/redeem", input, employeeCsrf)).path("state").asText());
        var duplicate = Map.of("rewardId", reward.path("id").asText(), "code", code, "requestId", UUID.randomUUID().toString());
        assertEquals(409, post(staff, "/api/admin/summit-rewards/redeem", duplicate, employeeCsrf).statusCode());
        assertEquals("CLAIMED", ok(get(creator, "/api/app/summit/reward")).path("state").asText());
        assertEquals(certificate.path("id").asText(),ok(get(creator,"/api/app/summit/reward/certificate")).path("certificate").path("id").asText());
        var overview = ok(get(staff, "/api/admin/summit-rewards"));
        assertEquals(110, overview.path("capacity").asInt());
        assertEquals(109, overview.path("remaining").asInt());
        assertEquals(1, overview.path("claimed").asInt());
        db.update("DELETE FROM ops_access_employee_permission WHERE staff_id=?", staffId);
        assertEquals(403, get(staff, "/api/admin/summit-rewards").statusCode());
    }

    private Browser browser() {
        var jar = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        return new Browser(HttpClient.newBuilder().cookieHandler(jar).build(), jar);
    }
    private void setSession(Browser browser, String token) {
        var cookie = new HttpCookie("QF_SESSION", token);
        cookie.setVersion(0);
        cookie.setPath("/api");
        browser.cookies().getCookieStore().add(base(), cookie);
    }
    private HttpResponse<String> get(Browser browser, String path) throws Exception {
        return browser.http().send(HttpRequest.newBuilder(base().resolve(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> post(Browser browser, String path, Map<String, ?> data, String csrf) throws Exception {
        var request = HttpRequest.newBuilder(base().resolve(path)).header("Content-Type", "application/json");
        if (csrf != null) request.header(path.startsWith("/api/admin/") ? "X-CSRF-TOKEN" : "X-XSRF-TOKEN", csrf);
        return browser.http().send(request.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(data))).build(), HttpResponse.BodyHandlers.ofString());
    }
    private void login(Browser browser, String username, String password) throws Exception {
        String form = get(browser, StaffPasswords.PATH).body();
        var token = java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(form);
        assertTrue(token.find(), form);
        String body = "username=" + username + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8)
                + "&_csrf=" + URLEncoder.encode(token.group(1), StandardCharsets.UTF_8);
        var response = browser.http().send(HttpRequest.newBuilder(base().resolve(StaffPasswords.PATH))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(302, response.statusCode());
        assertFalse(response.headers().firstValue("Location").orElse("").contains("error"));
    }
    private JsonNode ok(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }
}
