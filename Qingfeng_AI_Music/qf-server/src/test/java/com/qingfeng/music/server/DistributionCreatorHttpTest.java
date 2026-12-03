package com.qingfeng.music.server;

import com.qingfeng.music.distribution.DistributionChannels.Channel;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.preview.DistributionPreviewLauncher;
import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:distribution_creator;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.distribution.preview-enabled=true",
        "qingfeng.distribution.preview-media-directory=."
})
@ActiveProfiles("test")
@Import(DistributionPreviewLauncher.Fixture.class)
class DistributionCreatorHttpTest {
    private static final String ROOT = "/api/app/distribution";
    private final ObjectMapper json = new ObjectMapper();
    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @Autowired JdbcTemplate jdbc;
    @Autowired DistributionService distribution;
    @Value("${local.server.port}") int port;

    @Test
    void paidOrderKeepsItsSongAndPriceThroughDraftReloadAndSubmission() throws Exception {
        var owner = browser();
        var other = browser();
        var work = works.create(owner.creator(), new WorkApi.Draft("", "", "Story", "", "", "Recording one"));
        byte[] audio = new GiftWorkflowIntegrationTest().wav();
        var imported = media.importAudio(owner.creator(), work.id(), new ByteArrayInputStream(audio));
        assertTrue(send(owner, "GET", ROOT + "/songs", null).body().contains("\"recordings\":[]"));
        jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", imported.id());
        assertTrue(send(owner, "GET", ROOT + "/songs", null).body().contains(imported.id()));
        assertFalse(send(other, "GET", ROOT + "/songs", null).body().contains(imported.id()));

        var key = UUID.randomUUID().toString();
        var spec = Map.of("requestKey", key, "workId", work.id(), "assetId", imported.id(),
                "platforms", List.of("spotify", "apple", "qq"), "termsVersion", DistributionService.TERMS);
        assertEquals(404, send(other, "POST", ROOT + "/orders", spec).statusCode());
        var order = order(send(owner, "POST", ROOT + "/orders", spec));
        String path = ROOT + "/orders/" + order.id();
        assertEquals(10_065, order.totalMinor());
        assertTrue(order.platforms().stream().allMatch(item -> Integer.valueOf(500).equals(item.usdPriceMinor())));
        assertEquals("CNY", order.currency());
        assertEquals(3, order.platforms().size());
        assertEquals(List.of("writing", "voice", "production"), order.draft().aiUses());
        assertEquals(order.id(), order(send(owner, "POST", ROOT + "/orders", spec)).id());
        assertEquals(409, send(owner, "POST", ROOT + "/orders", Map.of("requestKey", key, "workId", work.id(),
                "assetId", imported.id(), "platforms", List.of("amazon"), "termsVersion", DistributionService.TERMS)).statusCode());
        assertEquals(404, send(other, "GET", path, null).statusCode());
        assertEquals(404, send(other, "GET", path + "/files/AUDIO", null).statusCode());
        assertEquals(409, send(owner, "POST", path + "/submit", Map.of("revision", 0)).statusCode());

        var paidA = CompletableFuture.supplyAsync(() -> postOrder(owner, path + "/simulate-payment", null));
        var paidB = CompletableFuture.supplyAsync(() -> postOrder(owner, path + "/simulate-payment", null));
        var paid = paidA.get();
        assertEquals(paid.revision(), paidB.get().revision());
        assertEquals(DistributionOrder.Payment.SIMULATED_PAID, paid.payment());
        assertEquals(409, send(owner, "POST", path + "/cancel-payment", null).statusCode());
        paid = uploadArtwork(owner, path, paid.revision());

        var draft = new DistributionOrder.Draft("Release title", "Artist", "zh", "pop", "Lyricist", "Composer", null,
                "", "Applicant", "artist@example.com", "CN", "licensed", "owned", "Applicant", "Applicant",
                List.of("writing", "voice", "production", "artwork"), DistributionService.AUTHORIZATION, "female", true,
                Map.of("spotify", "https://open.spotify.com/artist/test-artist"));
        var invalidProfile = (tools.jackson.databind.node.ObjectNode) json.valueToTree(draft);
        invalidProfile.set("artistProfileUrls", json.valueToTree(Map.of("kugou", "https://www.kugou.com/singer/test")));
        assertEquals(400, send(owner, "PUT", path + "/draft", Map.of("revision", paid.revision(), "draft", invalidProfile)).statusCode());
        invalidProfile.set("artistProfileUrls", json.valueToTree(Map.of("spotify", "javascript:alert(1)")));
        assertEquals(400, send(owner, "PUT", path + "/draft", Map.of("revision", paid.revision(), "draft", invalidProfile)).statusCode());
        invalidProfile.set("artistProfileUrls", json.valueToTree(Map.of()));
        var incomplete = order(send(owner, "PUT", path + "/draft", Map.of("revision", paid.revision(), "draft", invalidProfile)));
        assertTrue(send(owner, "POST", path + "/submit", Map.of("revision", incomplete.revision())).body().contains("至少一个"));
        var partialAiUses = (tools.jackson.databind.node.ObjectNode) json.valueToTree(draft);
        partialAiUses.putArray("aiUses").add("artwork");
        var saved = order(send(owner, "PUT", path + "/draft", Map.of("revision", incomplete.revision(), "draft", partialAiUses)));
        assertEquals(List.of("writing", "voice", "production", "artwork"), saved.draft().aiUses());
        assertEquals(draft, order(send(owner, "GET", path, null)).draft());
        assertEquals(409, send(owner, "PUT", path + "/draft", Map.of("revision", paid.revision(), "draft", draft)).statusCode());
        assertEquals(400, send(owner, "POST", path + "/submit", Map.of("revision", saved.revision())).statusCode());
        var proof = upload(owner, path + "/files/EVIDENCE?revision=" + saved.revision(), "%PDF-1.4\n");
        assertEquals("authorization.pdf", proof.evidence().name());
        assertEquals(404, send(other, "GET", path + "/files/EVIDENCE", null).statusCode());
        assertEquals("attachment; filename=\"authorization.pdf\"", send(owner, "GET", path + "/files/EVIDENCE", null)
                .headers().firstValue("Content-Disposition").orElseThrow());
        long revision = proof.revision();
        for (String gender : List.of("", "other", "undisclosed")) {
            var draftWithGender = (tools.jackson.databind.node.ObjectNode) json.valueToTree(draft);
            draftWithGender.put("applicantGender", gender);
            var editable = order(send(owner, "PUT", path + "/draft", Map.of("revision", revision, "draft", draftWithGender)));
            revision = editable.revision();
            var rejected = send(owner, "POST", path + "/submit", Map.of("revision", revision));
            assertEquals(400, rejected.statusCode());
            assertTrue(rejected.body().contains("请选择申请人性别"));
        }
        var ready = order(send(owner, "PUT", path + "/draft", Map.of("revision", revision, "draft", draft)));
        var submit = Map.of("revision", ready.revision());
        var submitA = CompletableFuture.supplyAsync(() -> postOrder(owner, path + "/submit", submit));
        var submitB = CompletableFuture.supplyAsync(() -> postOrder(owner, path + "/submit", submit));
        var submitted = submitA.get();
        assertEquals(submitted.revision(), submitB.get().revision());
        assertEquals(DistributionOrder.Review.SUBMITTED, submitted.review());
        assertEquals(draft, submitted.draft());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM distribution_submission WHERE order_id=?", Integer.class, order.id()));
        assertEquals(409, send(owner, "PUT", path + "/draft", Map.of("revision", submitted.revision(), "draft", draft)).statusCode());
        works.delete(owner.creator(), work.id(), true);
        var snapshot = owner.client().send(HttpRequest.newBuilder(uri(path + "/files/AUDIO")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, snapshot.statusCode());
        assertArrayEquals(audio, snapshot.body());
    }

    @Test
    @Transactional
    void savedChannelsAndCatalogShareUsdPricesAndReadLegacyRows() {
        var defaults = distribution.channels().current();
        assertEquals(9, defaults.channels().size());
        assertTrue(defaults.channels().stream().allMatch(channel -> Integer.valueOf(500).equals(channel.usdPriceMinor())));

        String legacy = """
                [{"id":"qq","enabled":true,"priceMinor":3000,"recipient":"delivery@example.com"}]
                """;
        jdbc.update("UPDATE distribution_channel_revision SET revision=1 WHERE id=1");
        jdbc.update("""
                INSERT INTO distribution_channel_change (revision, previous_payload, channel_payload, staff_id, changed_at)
                VALUES (1, '[]', ?, 'operator', CURRENT_TIMESTAMP)
                """, legacy);

        var settings = distribution.channels().current();
        var nextChannels = settings.channels().stream().map(channel -> channel.id().equals("qq")
                ? new Channel(channel.id(), channel.enabled(), channel.priceMinor(), channel.recipient(), 525)
                : channel).toList();
        assertEquals(new Channel("qq", true, 3000, "delivery@example.com", 500), settings.channels().get(0));
        assertEquals(500, distribution.catalog().platforms().get(0).usdPriceMinor());

        distribution.channels().save(settings.revision(), nextChannels, "operator");
        assertEquals(525, distribution.channels().current().channels().get(0).usdPriceMinor());
        assertEquals(525, distribution.catalog().platforms().get(0).usdPriceMinor());
    }

    @Test
    void ownedRecordingCopyRetainsTheExactVersionAndPlatformInTheIsolatedOrder() throws Exception {
        var owner = browser();
        var other = browser();
        byte[] audio = new GiftWorkflowIntegrationTest().wav();
        var spec = Map.of("requestKey", UUID.randomUUID().toString(), "workId", "account-work", "assetId", "account-v2",
                "title", "我的录音", "version", 2, "platforms", List.of("qq"), "termsVersion", DistributionService.TERMS);
        var copied = order(copyOwned(owner, spec, audio));
        assertEquals(new DistributionOrder.Recording("account-work", "account-v2", "我的录音", 2, null), copied.recording());
        assertEquals(3355, copied.totalMinor());
        assertEquals(List.of("qq"), copied.platforms().stream().map(DistributionOrder.Platform::id).toList());
        assertEquals(copied.id(), order(copyOwned(owner, spec, audio)).id());
        var invalid = new java.util.HashMap<String, Object>(spec);
        invalid.put("requestKey", UUID.randomUUID().toString());
        assertEquals(400, copyOwned(owner, invalid, "not an audio file".getBytes(StandardCharsets.UTF_8)).statusCode());
        assertTrue(works.list(owner.creator(), 0).isEmpty());
        String path = ROOT + "/orders/" + copied.id();
        assertEquals(404, send(other, "GET", path + "/files/AUDIO", null).statusCode());
        var snapshot = owner.client().send(HttpRequest.newBuilder(uri(path + "/files/AUDIO")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, snapshot.statusCode());
        assertArrayEquals(audio, snapshot.body());
        assertEquals(DistributionOrder.Payment.SIMULATED_PAID, order(send(owner, "POST", path + "/simulate-payment", null)).payment());
    }

    @Test
    void allActivePlatformsCost45UsdAndRetiredPlatformsCannotBeOrdered() throws Exception {
        var owner = browser();
        var work = works.create(owner.creator(), new WorkApi.Draft("", "", "Story", "", "", "Recording two"));
        var asset = media.importAudio(owner.creator(), work.id(), new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        var keys = List.of("qq", "kugou", "kuwo", "netease", "huawei", "qishui", "spotify", "apple", "youtube");
        for (var retired : List.of("amazon", "tiktok")) {
            assertEquals(400, send(owner, "POST", ROOT + "/orders", Map.of("requestKey", UUID.randomUUID().toString(),
                    "workId", work.id(), "assetId", asset.id(), "platforms", List.of(retired),
                    "termsVersion", DistributionService.TERMS)).statusCode());
        }
        var order = order(send(owner, "POST", ROOT + "/orders", Map.of("requestKey", UUID.randomUUID().toString(),
                "workId", work.id(), "assetId", asset.id(), "platforms", keys, "termsVersion", DistributionService.TERMS)));
        assertEquals(30_195, order.totalMinor());
        assertEquals(4_500, order.platforms().stream().mapToInt(DistributionOrder.Platform::usdPriceMinor).sum());
        assertEquals(java.util.Set.copyOf(keys), order.platforms().stream()
                .map(DistributionOrder.Platform::id).collect(java.util.stream.Collectors.toSet()));
        String path = ROOT + "/orders/" + order.id();
        assertEquals(DistributionOrder.Payment.CANCELLED, order(send(owner, "POST", path + "/cancel-payment", null)).payment());
        assertEquals(409, send(owner, "POST", path + "/simulate-payment", null).statusCode());
    }

    private record Browser(HttpClient client, String csrf, String creator) {}

    private HttpResponse<String> copyOwned(Browser browser, Object spec, byte[] audio) throws Exception {
        String beginning = "--fixture\r\nContent-Disposition: form-data; name=\"order\"\r\n"
                + "Content-Type: application/json\r\n\r\n" + json.writeValueAsString(spec)
                + "\r\n--fixture\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"song.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n";
        var body = HttpRequest.BodyPublishers.ofByteArrays(List.of(beginning.getBytes(StandardCharsets.UTF_8), audio,
                "\r\n--fixture--\r\n".getBytes(StandardCharsets.UTF_8)));
        return browser.client().send(HttpRequest.newBuilder(uri(ROOT + "/preview-owned-orders"))
                .header("X-XSRF-TOKEN", browser.csrf()).header("Content-Type", "multipart/form-data; boundary=fixture")
                .POST(body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private Browser browser() throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        var csrf = send(new Browser(client, null, null), "GET", "/api/public/csrf", null);
        var token = json.readTree(csrf.body()).path("token").asText();
        var session = send(new Browser(client, token, null), "POST", "/api/public/session", Map.of());
        assertEquals(200, session.statusCode(), session.body());
        return new Browser(client, token, json.readTree(session.body()).path("creatorId").asText());
    }

    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }

    private HttpResponse<String> send(Browser browser, String method, String path, Object body) throws Exception {
        var request = HttpRequest.newBuilder(uri(path));
        if (browser.csrf() != null) request.header("X-XSRF-TOKEN", browser.csrf());
        if (body != null) request.header("Content-Type", "application/json");
        return browser.client().send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private DistributionOrder upload(Browser browser, String path, String content) throws Exception {
        String body = "--proof\r\nContent-Disposition: form-data; name=\"file\"; filename=\"proof.pdf\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n" + content + "\r\n--proof--\r\n";
        var request = HttpRequest.newBuilder(uri(path)).header("X-XSRF-TOKEN", browser.csrf())
                .header("Content-Type", "multipart/form-data; boundary=proof").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return order(browser.client().send(request, HttpResponse.BodyHandlers.ofString()));
    }

    private DistributionOrder uploadArtwork(Browser browser, String path, long revision) throws Exception {
        var image = new java.awt.image.BufferedImage(3000, 3000, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var png = new java.io.ByteArrayOutputStream(); javax.imageio.ImageIO.write(image, "png", png); image.flush();
        var body = new java.io.ByteArrayOutputStream();
        body.writeBytes("--art\r\nContent-Disposition: form-data; name=\"file\"; filename=\"cover.png\"\r\nContent-Type: image/png\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        body.writeBytes(png.toByteArray()); body.writeBytes("\r\n--art--\r\n".getBytes(StandardCharsets.UTF_8));
        return order(browser.client().send(HttpRequest.newBuilder(uri(path + "/files/COVER?revision=" + revision))
                .header("X-XSRF-TOKEN", browser.csrf()).header("Content-Type", "multipart/form-data; boundary=art")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(), HttpResponse.BodyHandlers.ofString()));
    }

    private DistributionOrder postOrder(Browser browser, String path, Object body) {
        try { return order(send(browser, "POST", path, body)); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private DistributionOrder order(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return json.readValue(response.body(), DistributionOrder.class);
    }
}
