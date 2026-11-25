package com.qingfeng.music.server;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.operations.OperationsPreviewFixture;
import com.qingfeng.music.work.api.WorkApi;
import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:operations_workflow;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.operations.enabled=true", "qingfeng.distribution.preview-enabled=true", "qingfeng.invite-gate.enabled=false"
})
@ActiveProfiles("test")
@Import(OperationsPreviewFixture.class)
class OperationsWorkflowHttpTest {
    private static final String PUBLIC = "/api/public/editorial?surface=discover";
    private static final String FEATURED = "/api/admin/placements/discover.featured";
    private static final String DISTRIBUTION = "/api/app/distribution/orders";
    private static final String QUEUE = "/api/admin/distribution-preview/orders";
    private final ObjectMapper json = new ObjectMapper();

    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @Autowired JdbcTemplate jdbc;
    @Value("${local.server.port}") int port;

    @Test void employeePublishesFromDraftAndPublicReadsTheDatabaseVersion() throws Exception {
        var visitor = browser();
        assertEquals(401, get(visitor, "/api/admin/session").statusCode());
        assertTrue(ok(get(visitor, PUBLIC)).isEmpty());

        var staff = loginStaff();
        var session = ok(get(staff, "/api/admin/session"));
        String csrf = session.path("csrfToken").asText();
        String staffId = session.path("employee").path("id").asText();
        assertFalse(csrf.isBlank());
        assertTrue(session.path("employee").path("canPublish").asBoolean());
        var layout = Map.of("enabled", true, "items", List.of(Map.of("source", "SAMPLE", "id", "after-midnight", "version", 0)));
        var save = Map.of("expectedDraftRevision", 0, "expectedPublishedVersion", 0, "layout", layout);
        assertEquals(403, send(staff, "PUT", FEATURED + "/draft", save, null, null).statusCode());
        assertEquals(1, ok(send(staff, "PUT", FEATURED + "/draft", save, "X-CSRF-TOKEN", csrf)).path("revision").asLong());
        assertTrue(ok(get(visitor, PUBLIC)).isEmpty());
        assertEquals(0L, jdbc.queryForObject("SELECT published_version FROM ops_placement WHERE placement_key='discover.featured'", Long.class));

        var request = publish(1, 0, null);
        assertEquals(1, ok(send(staff, "POST", FEATURED + "/publish", request, "X-CSRF-TOKEN", csrf)).path("version").asLong());
        assertEquals(1, ok(send(staff, "POST", FEATURED + "/publish", request, "X-CSRF-TOKEN", csrf)).path("version").asLong());
        assertEquals(staffId, jdbc.queryForObject("SELECT published_by FROM ops_placement_release WHERE placement_key='discover.featured' AND version=1", String.class));
        assertEquals("after-midnight", ok(get(visitor, PUBLIC)).path("discover.featured").path("tracks").get(0).path("ref").path("id").asText());
        assertTrue(ok(get(visitor, "/api/public/editorial?surface=home")).isEmpty());

        var empty = Map.of("expectedDraftRevision", 2, "expectedPublishedVersion", 1,
                "layout", Map.of("enabled", true, "items", List.of()));
        ok(send(staff, "PUT", FEATURED + "/draft", empty, "X-CSRF-TOKEN", csrf));
        ok(send(staff, "POST", FEATURED + "/publish", publish(3, 1, null), "X-CSRF-TOKEN", csrf));
        var hidden = ok(get(visitor, PUBLIC)).path("discover.featured");
        assertEquals(2, hidden.path("version").asLong());
        assertTrue(hidden.path("tracks").isEmpty());
        ok(send(staff, "POST", FEATURED + "/restore", publish(4, 2, 1L), "X-CSRF-TOKEN", csrf));
        var restored = ok(get(visitor, PUBLIC)).path("discover.featured");
        assertEquals(3, restored.path("version").asLong());
        assertEquals(1, restored.path("tracks").size());

        assertEquals(200, send(staff, "POST", "/api/admin/auth/logout", null, "X-CSRF-TOKEN", csrf).statusCode());
        assertEquals(401, get(staff, "/api/admin/session").statusCode());
    }

    @Test void submittedRecordingIsReviewedAndTheCreatorSeesIndependentPlatformProgress() throws Exception {
        var creator = browser();
        String creatorCsrf = ok(get(creator, "/api/public/csrf")).path("token").asText();
        String owner = ok(send(creator, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", creatorCsrf))
                .path("creatorId").asText();
        var work = works.create(owner, new WorkApi.Draft("", "", "隔离联调", "", "", "发行联调曲目"));
        var audio = new GiftWorkflowIntegrationTest().wav();
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(audio));
        jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        var started = ok(send(creator, "POST", DISTRIBUTION, Map.of("requestKey", UUID.randomUUID().toString(),
                "workId", work.id(), "assetId", asset.id(), "platforms", List.of("spotify", "apple", "qq"),
                "termsVersion", DistributionService.TERMS), "X-XSRF-TOKEN", creatorCsrf));
        String id = started.path("id").asText();
        String creatorOrder = DISTRIBUTION + "/" + id;
        String staffOrder = QUEUE + "/" + id;

        var staff = loginStaff();
        String staffCsrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asText();
        var paid = ok(send(creator, "POST", creatorOrder + "/simulate-payment", null, "X-XSRF-TOKEN", creatorCsrf));
        assertEquals("SIMULATED_PAID", paid.path("payment").asText());
        assertTrue(ok(get(staff, QUEUE)).isEmpty());
        assertEquals(404, get(staff, staffOrder).statusCode());
        assertEquals(401, get(creator, QUEUE).statusCode());

        var first = submit(creator, creatorCsrf, creatorOrder, paid.path("revision").asLong(), "第一次送审");
        assertEquals(id, ok(get(staff, QUEUE)).get(0).path("id").asText());
        var detail = ok(get(staff, staffOrder));
        assertEquals("第一次送审", detail.path("draft").path("title").asText());
        String firstAudio = detail.path("audio").asText();
        var recording = staff.send(HttpRequest.newBuilder(uri(firstAudio)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, recording.statusCode());
        assertArrayEquals(audio, recording.body());
        assertEquals(401, get(creator, firstAudio).statusCode());

        var returned = ok(send(staff, "PUT", staffOrder + "/review", Map.of("revision", first, "review", "NEEDS_CHANGES",
                "note", "请补齐作曲署名"), "X-CSRF-TOKEN", staffCsrf));
        var afterReturn = ok(get(creator, creatorOrder));
        assertEquals("NEEDS_CHANGES", afterReturn.path("review").asText());
        assertEquals("请补齐作曲署名", afterReturn.path("reviewNote").asText());
        var edited = ok(send(creator, "PUT", creatorOrder + "/draft", Map.of("revision", returned.path("revision").asLong(),
                "draft", draft("补充后的资料")), "X-XSRF-TOKEN", creatorCsrf));
        assertEquals("第一次送审", ok(get(staff, staffOrder)).path("draft").path("title").asText());
        long second = ok(send(creator, "POST", creatorOrder + "/submit", Map.of("revision", edited.path("revision").asLong()),
                "X-XSRF-TOKEN", creatorCsrf)).path("revision").asLong();
        assertEquals(409, get(staff, firstAudio).statusCode());
        assertEquals(409, send(staff, "PUT", staffOrder + "/review", Map.of("revision", first, "review", "APPROVED"),
                "X-CSRF-TOKEN", staffCsrf).statusCode());
        var approved = ok(send(staff, "PUT", staffOrder + "/review", Map.of("revision", second, "review", "APPROVED"),
                "X-CSRF-TOKEN", staffCsrf));
        assertEquals("补充后的资料", approved.path("draft").path("title").asText());
        var delivered = ok(send(staff, "PUT", staffOrder + "/platforms/spotify", Map.of("revision", approved.path("revision").asLong(),
                "progress", "DELIVERED"), "X-CSRF-TOKEN", staffCsrf));
        ok(send(staff, "PUT", staffOrder + "/platforms/spotify", Map.of("revision", delivered.path("revision").asLong(),
                "progress", "LIVE", "url", "https://example.test/music/preview"), "X-CSRF-TOKEN", staffCsrf));

        var visible = ok(get(creator, creatorOrder));
        assertEquals("APPROVED", visible.path("review").asText());
        assertEquals("LIVE", visible.path("platforms").get(0).path("progress").asText());
        assertEquals("CHECKING", visible.path("platforms").get(1).path("progress").asText());
        assertEquals("CHECKING", visible.path("platforms").get(2).path("progress").asText());
        assertEquals(4L, jdbc.queryForObject("SELECT COUNT(*) FROM distribution_review_audit WHERE order_id=?", Long.class, id));
    }

    private long submit(HttpClient creator, String csrf, String order, long revision, String title) throws Exception {
        var saved = ok(send(creator, "PUT", order + "/draft", Map.of("revision", revision, "draft", draft(title)), "X-XSRF-TOKEN", csrf));
        return ok(send(creator, "POST", order + "/submit", Map.of("revision", saved.path("revision").asLong()),
                "X-XSRF-TOKEN", csrf)).path("revision").asLong();
    }

    private static DistributionOrder.Draft draft(String title) {
        return new DistributionOrder.Draft(title, "演示艺人", "zh", "pop", "词作者", "作曲者", false,
                "", "演示申请人", "creator@example.test", "CN", "owned", "owned", "演示权利人", "演示权利人",
                List.of("production"), DistributionService.AUTHORIZATION);
    }

    private static Map<String, Object> publish(long revision, long version, Long target) {
        var request = new java.util.LinkedHashMap<String, Object>();
        request.put("expectedDraftRevision", revision);
        request.put("expectedPublishedVersion", version);
        request.put("requestId", UUID.randomUUID().toString());
        if (target != null) request.put("targetVersion", target);
        return request;
    }

    private HttpClient loginStaff() throws Exception {
        var staff = browser();
        var start = get(staff, "/api/admin/auth/start/operations");
        assertEquals(302, start.statusCode());
        var authorized = get(staff, location(start));
        assertEquals(302, authorized.statusCode());
        var callback = get(staff, location(authorized));
        assertEquals(302, callback.statusCode(), callback.body());
        assertFalse(location(callback).contains("signIn=failed"), location(callback));
        return staff;
    }

    private static String location(HttpResponse<?> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port).resolve(path);
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return send(client, "GET", path, null, null, null);
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, Object payload, String header, String csrf) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Accept", "application/json");
        if (header != null) request.header(header, csrf);
        if (payload != null) request.header("Content-Type", "application/json");
        var body = payload == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload));
        return client.send(request.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> result) {
        assertEquals(200, result.statusCode(), result.body());
        return json.readTree(result.body());
    }
}
