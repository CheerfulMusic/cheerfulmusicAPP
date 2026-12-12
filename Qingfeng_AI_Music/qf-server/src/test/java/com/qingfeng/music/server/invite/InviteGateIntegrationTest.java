package com.qingfeng.music.server.invite;

import java.net.*;
import java.net.http.*;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.sharing.api.SharingApi;
import com.qingfeng.music.work.api.WorkApi;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;

@Import(LegacyInviteGateTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "qingfeng.invite-gate.codes=QF-TEST-INVITATION-2026",
    "qingfeng.invite-gate.signing-key=test-only-private-signing-key-with-more-than-32-characters", "qingfeng.invite-gate.attempts-per-minute=100",
    "qingfeng.invite-gate.ip-attempts-per-minute=150", "spring.flyway.target=44"
})
@ActiveProfiles("test")
class InviteGateIntegrationTest {
    @Value("${local.server.port}") int port;
    @Autowired org.springframework.security.web.FilterChainProxy securityFilters;
    private static final String ARTIST_PROFILE = "/api/app/artist-profile";
    record Browser(HttpClient http, CookieManager cookies, String csrf) {}
    private record ArtistSession(HttpClient http, String csrf, String creator) {}
    private record ArtistRelease(String work, String id) {}
    private HttpResponse<String> send(HttpClient client, String method, String path, String body, String csrf) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (csrf != null) builder.header("X-XSRF-TOKEN", csrf);
        if (body != null) builder.header("Content-Type", "application/json");
        return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    private String field(String json, String key) {
        var matcher = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        assertTrue(matcher.find(), json); return matcher.group(1);
    }
    private Browser browser() throws Exception {
        var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        var http = HttpClient.newBuilder().cookieHandler(cookies).build();
        var response = send(http, "GET", "/api/public/invite/status", null, null);
        assertEquals(200, response.statusCode()); assertTrue(response.body().contains("\"admitted\":false"));
        assertEquals("no-store", response.headers().firstValue("cache-control").orElseThrow());
        assertFalse(response.body().contains("QF-TEST-INVITATION")); assertFalse(response.body().contains("signing-key"));
        return new Browser(http, cookies, field(response.body(), "csrfToken"));
    }
    private HttpResponse<String> enter(Browser browser) throws Exception { return send(browser.http(), "POST", "/api/public/invite/enter", "{\"code\":\" qf-test-invitation-2026 \"}", browser.csrf()); }

    @Test void firstVenueVisitSetsBothCookiesAndCanEnterWithoutRefreshing() throws Exception {
        var first = browser();
        var cookies = first.cookies().getCookieStore().getCookies();
        var browserTicket = cookies.stream().filter(c -> InviteGateService.BROWSER_COOKIE.equals(c.getName())).findFirst().orElseThrow();
        assertTrue(browserTicket.isHttpOnly());
        assertEquals("/api/public/invite", browserTicket.getPath());
        var csrfCookie = cookies.stream().filter(c -> "XSRF-TOKEN".equals(c.getName())).findFirst().orElseThrow();
        assertEquals(first.csrf(), csrfCookie.getValue());
        assertEquals(200, enter(first).statusCode());
    }

    @Test void noInvitationKeepsCreationPrivateWhileAllowingListeningAndLogin() throws Exception {
        var browser = browser();
        for (String path : List.of("/api/public/system/info", "/api/app/works", "/api/public/gifts/some-token")) {
            var response = send(browser.http(), "GET", path, null, null);
            assertEquals(403, response.statusCode(), path); assertTrue(response.body().contains("INVITE_REQUIRED"), response.body());
            assertNotEquals(302, response.statusCode(), path + " 门禁下不得签发 302");
        }
        for (String path : List.of("/api/public/session", "/api/public/auth/google/start")) {
            var response = send(browser.http(), "POST", path, "{}", browser.csrf());
            assertFalse(response.body().contains("INVITE_REQUIRED"), path + response.body());
        }
        assertEquals(200, send(browser.http(), "GET", "/api/public/auth/google/status", null, null).statusCode());
        assertEquals(302, send(browser.http(), "HEAD", "/media/sample-love-v2.mp3", null, null).statusCode());
        var summit = send(browser.http(), "GET", "/api/public/editorial?surface=summit", null, null);
        assertEquals(200, summit.statusCode());
        assertEquals("{}", summit.body());
        var unavailableEditorialAudio = send(browser.http(), "GET",
                "/api/public/editorial/uploads/29650fee-19f2-4e66-b536-0faa04e92835/audio", null, null);
        assertEquals(404, unavailableEditorialAudio.statusCode());
        var filters = securityFilters.getFilters("/media/sample-love-v2.mp3");
        int gate = -1, authorization = -1, redirect = -1;
        for (int i = 0; i < filters.size(); i++) {
            if (filters.get(i) instanceof InviteGateFilter) gate = i;
            if (filters.get(i) instanceof org.springframework.security.web.access.intercept.AuthorizationFilter) authorization = i;
            if (filters.get(i) instanceof com.qingfeng.music.server.web.RecommendationOssFilter) redirect = i;
        }
        assertTrue(gate >= 0 && gate < redirect, "invite gate must run before redirect");
        assertTrue(authorization >= 0 && authorization < redirect, "security authorization must run before redirect");
        assertEquals(200, send(browser.http(), "GET", "/actuator/health", null, null).statusCode());
        var callback = send(browser.http(), "GET", "/api/public/auth/google/callback?code=not-real&state=not-real", null, null);
        assertFalse(callback.body().contains("INVITE_REQUIRED"));
    }
    @Test void logoutStillRevokesOnlyTheCurrentSessionAfterInvitationExpires() throws Exception {
        var browser = browser();
        assertEquals(200, enter(browser).statusCode());
        var session = send(browser.http(), "POST", "/api/public/session", "{}", browser.csrf());
        assertEquals(200, session.statusCode(), session.body());
        String original = browser.cookies().getCookieStore().getCookies().stream()
                .filter(cookie -> "QF_SESSION".equals(cookie.getName())).findFirst().orElseThrow().getValue();
        var otherDevice = identity.create();
        long creatorsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM creator", Long.class);
        browser.cookies().getCookieStore().getCookies().stream()
                .filter(cookie -> InviteGateService.COOKIE.equals(cookie.getName())).forEach(cookie -> cookie.setValue("expired"));

        var csrfResponse = send(browser.http(), "GET", "/api/public/csrf", null, null);
        assertEquals(200, csrfResponse.statusCode(), csrfResponse.body());
        String csrf = field(csrfResponse.body(), "token");
        var noCsrf = send(browser.http(), "POST", "/api/public/session/logout", "{}", null);
        assertEquals(403, noCsrf.statusCode());
        assertTrue(identity.resolve(original).isPresent());
        for (String path : List.of("/api/public/session/logout/other")) {
            var blocked = send(browser.http(), "POST", path, "{}", csrf);
            assertEquals(403, blocked.statusCode());
            assertTrue(blocked.body().contains("INVITE_REQUIRED"));
        }
        assertEquals(403, send(browser.http(), "GET", "/api/public/session/logout", null, null).statusCode());

        var loggedOut = send(browser.http(), "POST", "/api/public/session/logout", "{}", csrf);
        assertEquals(200, loggedOut.statusCode(), loggedOut.body());
        assertEquals("{\"loggedOut\":true}", loggedOut.body());
        assertEquals("no-store", loggedOut.headers().firstValue("cache-control").orElseThrow());
        assertTrue(loggedOut.headers().allValues("set-cookie").stream().anyMatch(cookie ->
                cookie.startsWith("QF_SESSION=") && cookie.contains("Max-Age=0") && cookie.contains("Path=/api")));
        assertTrue(identity.resolve(original).isEmpty());
        assertTrue(identity.resolve(otherDevice.token()).isPresent());
        assertEquals(creatorsBefore, jdbc.queryForObject("SELECT COUNT(*) FROM creator", Long.class));
    }
    @Test void retiredWorkRecoveryRoutesAreUnavailableAfterAdmission() throws Exception {
        var browser = browser();
        assertEquals(200, enter(browser).statusCode());
        assertEquals(200, send(browser.http(), "POST", "/api/public/session", "{}", browser.csrf()).statusCode());

        var recovery = send(browser.http(), "POST", "/api/public/session/recover", "{\"code\":\"old-code\"}", browser.csrf());
        assertEquals(403, recovery.statusCode());
        assertTrue(recovery.headers().allValues("set-cookie").stream().noneMatch(cookie -> cookie.startsWith("QF_SESSION=")));
        for (String method : List.of("GET", "POST")) {
            var response = send(browser.http(), method, "/api/app/identity/recovery",
                method.equals("POST") ? "{}" : null, browser.csrf());
            assertEquals(404, response.statusCode());
        }
    }

    @Test void invitationRequiresCsrfAndWrongCodeNeverCreatesAdmission() throws Exception {
        var browser = browser();
        assertEquals(403, send(browser.http(), "POST", "/api/public/invite/enter", "{\"code\":\"QF-TEST-INVITATION-2026\"}", null).statusCode());
        var wrong = send(browser.http(), "POST", "/api/public/invite/enter", "{\"code\":\"incorrect\"}", browser.csrf());
        assertEquals(403, wrong.statusCode()); assertTrue(wrong.body().contains("INVITE_INVALID"));
        assertFalse(wrong.headers().allValues("set-cookie").stream().anyMatch(cookie -> cookie.startsWith(InviteGateService.COOKIE + "=")));
        assertTrue(send(browser.http(), "GET", "/api/public/invite/status", null, null).body().contains("\"admitted\":false"));
    }
    @Test void admittedBrowserRemainsAdmittedAndStillNeedsItsOwnCreatorSession() throws Exception {
        var browser = browser(); var entered = enter(browser); assertEquals(200, entered.statusCode(), entered.body());
        String cookie = entered.headers().allValues("set-cookie").stream().filter(value -> value.startsWith(InviteGateService.COOKIE + "=")).findFirst().orElseThrow();
        assertTrue(cookie.contains("HttpOnly")); assertTrue(cookie.contains("SameSite=Lax")); assertTrue(cookie.contains("Path=/"));
        assertTrue(send(browser.http(), "GET", "/api/public/invite/status", null, null).body().contains("\"admitted\":true"));
        assertEquals(200, send(browser.http(), "GET", "/api/public/system/info", null, null).statusCode());
        assertEquals(401, send(browser.http(), "GET", "/api/app/works", null, null).statusCode());
        assertEquals(200, send(browser.http(), "POST", "/api/public/session", "{}", browser.csrf()).statusCode());
        assertEquals(200, send(browser.http(), "GET", "/api/app/works", null, null).statusCode());
        var another = browser(); assertTrue(send(another.http(), "GET", "/api/public/invite/status", null, null).body().contains("\"admitted\":false"));
        String creatorCookie = browser.cookies().getCookieStore().getCookies().stream().filter(value -> value.getName().equals("QF_SESSION")).findFirst().orElseThrow().getValue();
        var forged = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/app/works")).header("Cookie", "QF_SESSION=" + creatorCookie).build();
        var denied = HttpClient.newHttpClient().send(forged, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, denied.statusCode()); assertTrue(denied.body().contains("INVITE_REQUIRED"));
        browser.cookies().getCookieStore().getCookies().stream().filter(value -> value.getName().equals(InviteGateService.COOKIE)).forEach(value -> value.setValue("forged"));
        assertEquals(403, send(browser.http(), "GET", "/api/app/works", null, null).statusCode());
    }
    @Test void providerWebhooksAreNotMistakenForInteractiveVisitors() throws Exception {
        for (String path : List.of("/api/public/payments/airwallex/webhook", "/api/public/paypal/webhook", "/api/public/stripe/webhook"))
            assertFalse(send(HttpClient.newHttpClient(), "POST", path, "{}", null).body().contains("INVITE_REQUIRED"));
        var wrongMethod = send(HttpClient.newHttpClient(), "GET", "/api/public/stripe/webhook", null, null);
        assertEquals(403, wrongMethod.statusCode());
        assertTrue(wrongMethod.body().contains("INVITE_REQUIRED"));
        var wrongPath = send(HttpClient.newHttpClient(), "POST", "/api/public/stripe/webhook/other", "{}", null);
        assertEquals(403, wrongPath.statusCode());
        assertTrue(wrongPath.body().contains("INVITE_REQUIRED"));
    }

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired IdentityApi identity;
    @Autowired LyricsApi lyrics;
    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @Autowired ArtistProfileService artistProfiles;
    @Autowired SharingApi sharing;
    @Autowired CreditsLedger credits;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.qingfeng.music.server.payment.CoverMembershipAccess coverMembership;

    @Test void sharedSongIsReadableWithoutInvitationOrSessionButOwnerRoutesStayPrivate() throws Exception {
        var owner = browser(); assertEquals(200, enter(owner).statusCode());
        String csrf = field(send(owner.http(), "GET", "/api/public/csrf", null, null).body(), "token");
        assertEquals(200, send(owner.http(), "POST", "/api/public/session", "{}", csrf).statusCode());
        String work = field(send(owner.http(), "POST", "/api/app/works", "{\"recipient\":\"朋友\",\"occasion\":\"生日\",\"story\":\"private-source-story\",\"message\":\"生日快乐\",\"style\":\"民谣\",\"title\":\"公开收听测试\"}", csrf).body(), "id");
        String base = "/api/app/works/" + work;
        String revision = field(send(owner.http(), "POST", base + "/lyrics", "{\"workVersion\":0,\"title\":\"公开收听测试\",\"lyrics\":\"愿你一直快乐\"}", csrf).body(), "id");
        assertEquals(200, send(owner.http(), "POST", base + "/lyrics/" + revision + "/confirm", "{}", csrf).statusCode());
        var wav = java.nio.ByteBuffer.allocate(48).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes()).putInt(40).put("WAVEfmt ".getBytes()).putInt(16).putShort((short)1).putShort((short)1).putInt(8000).putInt(16000).putShort((short)2).putShort((short)16).put("data".getBytes()).putInt(4).putInt(0);
        String asset = field(upload(owner, csrf, base + "/audio", "audio/wav", "sample.wav", wav.array()).body(), "id");
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(48,48,java.awt.image.BufferedImage.TYPE_INT_RGB), "png", image);
        String creator = jdbc.queryForObject("SELECT owner_id FROM music_work WHERE id=?", String.class, work);
        org.mockito.Mockito.doReturn(true).when(coverMembership).allowed(creator);
        String cover = field(upload(owner, csrf, base + "/covers", "image/png", "cover.png", image.toByteArray()).body(), "id");
        assertEquals(200, send(owner.http(), "PUT", base + "/covers/selection", "{\"coverId\":\"" + cover + "\",\"expectedVersion\":0}", csrf).statusCode());
        String token = field(send(owner.http(), "POST", base + "/shares", "{\"revisionId\":\"" + revision + "\",\"assetId\":\"" + asset + "\"}", csrf).body(), "token");
        String gift = "/api/public/gifts/" + token;
        // This client never enters an invitation and never creates an account/session.
        var guest = HttpClient.newHttpClient();
        assertEquals(200, send(guest, "GET", "/brand/share-default-cover.png", null, null).statusCode());
        assertEquals(200, send(guest, "HEAD", "/brand/share-default-cover.png", null, null).statusCode());
        assertEquals(200, send(guest, "GET", "/gift/" + token, null, null).statusCode());
        var snapshot = send(guest, "GET", gift, null, null);
        assertEquals(200, snapshot.statusCode(), snapshot.body());
        assertTrue(snapshot.body().contains("愿你一直快乐"));
        assertFalse(snapshot.body().contains("private-source-story"));
        assertFalse(snapshot.body().contains("ownerId"));
        assertEquals(200, send(guest, "HEAD", gift + "/audio", null, null).statusCode());
        assertEquals(200, send(guest, "GET", gift + "/cover", null, null).statusCode());
        var audio = guest.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + gift + "/audio")).header("Range", "bytes=0-11").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, audio.statusCode()); assertEquals(12, audio.body().length);
        for (String privatePath : List.of(base, base + "/audio/" + asset, base + "/covers/" + cover))
            assertEquals(403, send(guest, "GET", privatePath, null, null).statusCode());
        for (String path : List.of(gift + "/edit", gift + "/audio/extra", gift))
            assertEquals(403, send(guest, "POST", path, "{}", null).statusCode());
        assertEquals(200, send(owner.http(), "DELETE", base + "/shares", null, csrf).statusCode());
        for (String path : List.of(gift, gift + "/audio", gift + "/cover"))
            assertEquals(404, send(guest, "GET", path, null, null).statusCode());
        String nextToken = field(send(owner.http(), "POST", base + "/shares", "{\"revisionId\":\"" + revision + "\",\"assetId\":\"" + asset + "\"}", csrf).body(), "token");
        jdbc.update("UPDATE share_link SET expires_at=? WHERE work_id=?", java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(60)), work);
        assertEquals(404, send(guest, "GET", "/api/public/gifts/" + nextToken, null, null).statusCode());
        assertEquals(404, send(guest, "GET", "/api/public/gifts/" + nextToken + "/audio", null, null).statusCode());
    }

    @Test void giftDownloadRequiresAdmissionVerifiedIdentityAndCsrf() throws Exception {
        String owner = identity.create().creatorId();
        var work = works.create(owner, new WorkApi.Draft("Friend", "生日", "Story", "Message", "民谣", "Gift"));
        var revision = lyrics.save(owner, work.id(), work.version(), "Gift", "A line to sing");
        lyrics.confirm(owner, work.id(), revision.id());
        byte[] sample = wav(17);
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(sample));
        String gift = "/api/public/gifts/" + sharing.create(owner, work.id(), revision.id(), asset.id()).token();
        String unlock = gift + "/download";
        String attachment = gift + "/audio?download=true";

        var visitor = HttpClient.newHttpClient();
        var publicAudio = readBytes(visitor, gift + "/audio?download=false");
        assertEquals(200, publicAudio.statusCode());
        assertArrayEquals(sample, publicAudio.body());
        assertTrue(send(visitor, "GET", unlock, null, null).body().contains("INVITE_REQUIRED"));
        assertTrue(send(visitor, "GET", gift + "/audio?download=on", null, null).body().contains("INVITE_REQUIRED"));

        var recipient = browser();
        assertEquals(200, enter(recipient).statusCode());
        String csrf = field(send(recipient.http(), "GET", "/api/public/csrf", null, null).body(), "token");
        var session = send(recipient.http(), "POST", "/api/public/session", "{}", csrf);
        assertEquals(200, session.statusCode(), session.body());
        String creator = field(session.body(), "creatorId");
        var guest = send(recipient.http(), "GET", unlock, null, null);
        assertEquals(409, guest.statusCode(), guest.body());
        assertTrue(guest.body().contains("DOWNLOAD_LOGIN_REQUIRED"));
        linkFixtureAccount(creator);
        credits.credit(creator, 20, "gift-download-test:" + creator);
        long before = credits.balance(creator);
        var locked = send(recipient.http(), "GET", unlock, null, null);
        assertEquals(200, locked.statusCode(), locked.body());
        assertTrue(locked.body().contains("\"unlocked\":false"));
        assertTrue(locked.body().contains("\"price\":15"));
        assertEquals(404, readBytes(recipient.http(), attachment).statusCode());
        assertEquals(403, send(recipient.http(), "POST", unlock, "{}", null).statusCode());
        assertEquals(before, credits.balance(creator));

        for (int attempt = 0; attempt < 2; attempt++) {
            var unlocked = send(recipient.http(), "POST", unlock, "{}", csrf);
            assertEquals(200, unlocked.statusCode(), unlocked.body());
            assertTrue(unlocked.body().contains("\"unlocked\":true"));
            assertEquals(before - 15, credits.balance(creator));
        }
        var downloaded = readBytes(recipient.http(), attachment);
        assertEquals(200, downloaded.statusCode());
        assertTrue(downloaded.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment"));
        assertArrayEquals(sample, downloaded.body());

        var other = artistSession("Other download recipient");
        assertEquals(404, readBytes(other.http(), attachment).statusCode());
        sharing.revokeAll(owner, work.id());
        assertEquals(404, readBytes(visitor, gift + "/audio").statusCode());
        assertArrayEquals(sample, readBytes(recipient.http(), attachment).body());
    }

    @Test void artistPublicationPinsTheAudioAndClosesGuestAccessWhenRemovedOrHidden() throws Exception {
        String mine = "/api/app/artist-profile";
        var owner = browser();
        assertEquals(200, enter(owner).statusCode());
        String csrf = field(send(owner.http(), "GET", "/api/public/csrf", null, null).body(), "token");
        String creator = field(send(owner.http(), "POST", "/api/public/session", "{}", csrf).body(), "creatorId");
        assertEquals(403, send(owner.http(), "GET", mine, null, null).statusCode());
        linkFixtureAccount(creator);

        var visitor = HttpClient.newHttpClient();
        var initial = send(owner.http(), "GET", mine, null, null);
        assertEquals(200, initial.statusCode());
        assertTrue(initial.body().contains("\"publicId\":null"));
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(300, 200, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", image);
        assertEquals(400, saveArtist(owner, csrf, "Artist", "<svg/>".getBytes(StandardCharsets.UTF_8)).statusCode());
        var saved = saveArtist(owner, csrf, "Artist", image.toByteArray());
        assertEquals(200, saved.statusCode(), saved.body());
        String artist = field(saved.body(), "publicId");
        String publicPath = "/api/public/artists/" + artist;
        String avatarKey = field(saved.body(), "avatarKey");
        String avatar = publicPath + "/avatar/" + avatarKey;
        assertEquals(404, send(visitor, "GET", publicPath, null, null).statusCode());
        assertEquals(404, send(visitor, "GET", avatar, null, null).statusCode());
        assertEquals(200, send(owner.http(), "GET", mine + "/avatar/" + avatarKey, null, null).statusCode());
        assertEquals(403, send(owner.http(), "PUT", mine + "/visibility", "{\"published\":true}", null).statusCode());
        assertEquals(200, send(owner.http(), "PUT", mine + "/visibility", "{\"published\":true}", csrf).statusCode());
        var publicAvatar = visitor.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + avatar))
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, publicAvatar.statusCode());
        assertEquals(192, javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(publicAvatar.body())).getWidth());
        assertEquals(403, send(visitor, "GET", mine, null, null).statusCode());

        String work = works.create(creator, new WorkApi.Draft("private-recipient", "生日", "private-story",
                "private-message", "民谣", "Song")).id();
        byte[] firstBytes = wav(0);
        byte[] secondBytes = wav(7);
        String first = media.importAudio(creator, work, new java.io.ByteArrayInputStream(firstBytes)).id();
        String second = media.importAudio(creator, work, new java.io.ByteArrayInputStream(secondBytes)).id();
        org.mockito.Mockito.doReturn(true).when(coverMembership).allowed(creator);
        String cover = field(upload(owner, csrf, "/api/app/works/" + work + "/covers", "image/png", "cover.png",
                image.toByteArray()).body(), "id");
        String releasePath = mine + "/releases/" + work;
        String firstRequest = songRequest(first, cover);
        var other = browser();
        assertEquals(200, enter(other).statusCode());
        String otherCsrf = field(send(other.http(), "GET", "/api/public/csrf", null, null).body(), "token");
        String otherCreator = field(send(other.http(), "POST", "/api/public/session", "{}", otherCsrf).body(), "creatorId");
        linkFixtureAccount(otherCreator);
        assertEquals(200, saveArtist(other, otherCsrf, "Artist", null).statusCode());
        assertEquals(404, send(other.http(), "PUT", releasePath, firstRequest, otherCsrf).statusCode());

        var published = send(owner.http(), "PUT", releasePath, firstRequest, csrf);
        assertEquals(200, published.statusCode(), published.body());
        assertEquals(published.body(), send(owner.http(), "PUT", releasePath, firstRequest, csrf).body());
        String songPath = publicPath + "/songs/" + field(published.body(), "id");
        assertEquals(200, send(visitor, "GET", songPath + "/1/profile-cover", null, null).statusCode());
        var page = send(visitor, "GET", publicPath, null, null);
        assertEquals(200, page.statusCode(), page.body());
        assertTrue(page.body().contains("\"title\":\"Song\""));
        for (String secret : List.of("private-recipient", "private-story", "private-message", creator, work, first, cover))
            assertFalse(page.body().contains(secret));
        media.select(creator, work, second, media.selection(creator, work).version());
        assertArrayEquals(firstBytes, readBytes(visitor, songPath + "/1/profile-audio").body());
        var replacement = send(owner.http(), "PUT", releasePath, songRequest(second, cover), csrf);
        assertEquals(200, replacement.statusCode(), replacement.body());
        assertEquals(404, readBytes(visitor, songPath + "/1/profile-audio").statusCode());
        var ranged = visitor.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + songPath + "/2/profile-audio"))
                .header("Range", "bytes=44-47").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, ranged.statusCode());
        assertArrayEquals(new byte[]{7, 0, 0, 0}, ranged.body());

        assertEquals(artist, field(saveArtist(owner, csrf, "New name", null).body(), "publicId"));
        assertTrue(send(visitor, "GET", publicPath, null, null).body().contains("New name"));
        assertEquals(200, send(owner.http(), "PUT", mine + "/visibility", "{\"published\":false}", csrf).statusCode());
        for (String path : List.of(publicPath, avatar, songPath + "/2/profile-audio", songPath + "/2/profile-cover"))
            assertEquals(404, send(visitor, "GET", path, null, null).statusCode(), path);
        assertEquals(200, send(owner.http(), "PUT", mine + "/visibility", "{\"published\":true}", csrf).statusCode());
        assertEquals(200, readBytes(visitor, songPath + "/2/profile-audio").statusCode());
        assertEquals(200, send(owner.http(), "DELETE", releasePath, null, csrf).statusCode());
        assertEquals(404, readBytes(visitor, songPath + "/2/profile-audio").statusCode());
        assertTrue(send(visitor, "GET", publicPath, null, null).body().contains("\"songs\":[]"));
        assertEquals(second, media.selection(creator, work).assetId());
        assertEquals(200, send(owner.http(), "PUT", releasePath, songRequest(second, cover), csrf).statusCode());
        assertEquals(200, readBytes(visitor, songPath + "/4/profile-audio").statusCode());
        works.delete(creator, work, true);
        assertEquals(404, readBytes(visitor, songPath + "/4/profile-audio").statusCode());
        assertTrue(send(visitor, "GET", publicPath, null, null).body().contains("\"songs\":[]"));
    }

    @Test void artistHomepageCoverAndFeaturedSongRespectPublicationAndOwnership() throws Exception {
        var owner = artistSession("Custom artist");
        var older = releaseArtistSong(owner, "Older song", 7);
        var latest = releaseArtistSong(owner, "Latest song", 8);
        // Give the ordering fixture distinct times; rapid requests can share the
        // Windows clock tick, in which case the documented ID tie-breaker applies.
        jdbc.update("UPDATE artist_song_release SET published_at=? WHERE id=?",
                java.sql.Timestamp.from(java.time.Instant.parse("2026-01-01T00:00:00Z")), older.id());
        jdbc.update("UPDATE artist_song_release SET published_at=? WHERE id=?",
                java.sql.Timestamp.from(java.time.Instant.parse("2026-01-02T00:00:00Z")), latest.id());
        var other = artistSession("Other artist");
        var foreign = releaseArtistSong(other, "Foreign song", 9);
        byte[] cover = bannerImage(Color.PINK);
        byte[] replacementCover = bannerImage(Color.BLUE);
        var pinned = postArtistProfile(owner.http(), owner.csrf(), Map.of(
                "stageName", "Custom artist", "tagline", "Custom tagline", "featuredReleaseId", older.id()), "cover", cover);
        assertEquals(200, pinned.statusCode(), pinned.body());
        assertEquals(older.id(), field(pinned.body(), "featuredReleaseId"));
        String coverKey = field(pinned.body(), "coverKey");
        String publicPath = "/api/public/artists/" + field(pinned.body(), "publicId");
        String publicCover = publicPath + "/cover/" + coverKey;
        String privateCover = ARTIST_PROFILE + "/cover/" + coverKey;

        var visitor = HttpClient.newHttpClient();
        var ownerImage = readBytes(owner.http(), privateCover);
        assertEquals(200, ownerImage.statusCode());
        assertEquals("image/jpeg", ownerImage.headers().firstValue("content-type").orElse(""));
        var decodedCover = ImageIO.read(new ByteArrayInputStream(ownerImage.body()));
        assertNotNull(decodedCover);
        assertEquals(640, decodedCover.getWidth());
        assertEquals(240, decodedCover.getHeight());
        assertEquals(404, send(other.http(), "GET", privateCover, null, null).statusCode());
        assertEquals(403, send(visitor, "GET", privateCover, null, null).statusCode());
        assertEquals(404, send(visitor, "GET", publicPath, null, null).statusCode());
        assertEquals(404, send(visitor, "GET", publicCover, null, null).statusCode());
        assertEquals(404, send(visitor, "HEAD", publicCover, null, null).statusCode());

        assertEquals(200, send(owner.http(), "PUT", ARTIST_PROFILE + "/visibility",
                "{\"published\":true}", owner.csrf()).statusCode());
        var published = send(visitor, "GET", publicPath, null, null);
        assertEquals(200, published.statusCode(), published.body());
        assertEquals(older.id(), field(published.body(), "featuredReleaseId"));
        assertEquals(coverKey, field(published.body(), "coverKey"));
        assertEquals(latest.id(), field(published.body(), "id"), "Pinning should not change the order of songs");
        var guestImage = readBytes(visitor, publicCover);
        assertEquals(200, guestImage.statusCode());
        assertArrayEquals(ownerImage.body(), guestImage.body());
        assertEquals(200, send(visitor, "HEAD", publicCover, null, null).statusCode());

        var ordinaryEdit = postArtistProfile(owner.http(), owner.csrf(), Map.of(
                "stageName", "Renamed artist", "tagline", "Renamed tagline"), "cover", null);
        assertEquals(200, ordinaryEdit.statusCode(), ordinaryEdit.body());
        assertEquals(coverKey, field(ordinaryEdit.body(), "coverKey"));
        assertEquals(older.id(), field(ordinaryEdit.body(), "featuredReleaseId"));
        assertFeaturedUpdateRejected(owner, foreign.id(), replacementCover);
        assertArrayEquals(ownerImage.body(), readBytes(visitor, publicCover).body());

        var automatic = postArtistProfile(owner.http(), owner.csrf(), Map.of(
                "stageName", "Renamed artist", "tagline", "Renamed tagline", "featuredReleaseId", ""), "cover", null);
        assertEquals(200, automatic.statusCode(), automatic.body());
        assertTrue(automatic.body().contains("\"featuredReleaseId\":null"), automatic.body());
        var publicAutomatic = send(visitor, "GET", publicPath, null, null);
        assertEquals(200, publicAutomatic.statusCode(), publicAutomatic.body());
        assertTrue(publicAutomatic.body().contains("\"featuredReleaseId\":null"), publicAutomatic.body());
        assertEquals(latest.id(), field(publicAutomatic.body(), "id"));

        var repinned = postArtistProfile(owner.http(), owner.csrf(), Map.of(
                "stageName", "Renamed artist", "tagline", "Renamed tagline", "featuredReleaseId", older.id()), "cover", null);
        assertEquals(200, repinned.statusCode(), repinned.body());
        assertEquals(older.id(), field(repinned.body(), "featuredReleaseId"));
        assertEquals(200, send(owner.http(), "DELETE", ARTIST_PROFILE + "/releases/" + older.work(),
                null, owner.csrf()).statusCode());
        var afterRemoval = send(visitor, "GET", publicPath, null, null);
        assertEquals(200, afterRemoval.statusCode(), afterRemoval.body());
        assertTrue(afterRemoval.body().contains("\"featuredReleaseId\":null"), afterRemoval.body());
        assertEquals(latest.id(), field(afterRemoval.body(), "id"));
        assertFeaturedUpdateRejected(owner, older.id(), replacementCover);
        assertArrayEquals(ownerImage.body(), readBytes(visitor, publicCover).body());

        var resetCover = postArtistProfile(owner.http(), owner.csrf(), Map.of(
                "stageName", "Renamed artist", "tagline", "Renamed tagline", "removeCover", "true"), "cover", null);
        assertEquals(200, resetCover.statusCode(), resetCover.body());
        assertTrue(resetCover.body().contains("\"coverKey\":null"), resetCover.body());
        var publicReset = send(visitor, "GET", publicPath, null, null);
        assertEquals(200, publicReset.statusCode(), publicReset.body());
        assertTrue(publicReset.body().contains("\"coverKey\":null"), publicReset.body());
        assertEquals(404, send(visitor, "GET", publicCover, null, null).statusCode());
        assertEquals(404, send(visitor, "HEAD", publicCover, null, null).statusCode());
        assertEquals(404, send(owner.http(), "GET", privateCover, null, null).statusCode());
    }

    @Autowired com.qingfeng.music.cover.api.CoverApi fixtureCovers;

    @Test void withdrawnDiscoverCoverAndLyricsRespectTheLinkThatWasIssued() throws Exception {
        var owner = artistSession("Cover scope");
        var visitor = HttpClient.newHttpClient();
        String work = works.create(owner.creator(), new WorkApi.Draft("Friend", "生日", "Story", "Message", "民谣", "Scoped cover")).id();
        String asset = media.importAudio(owner.creator(), work, new ByteArrayInputStream(wav(3))).id();
        String cover = fixtureCovers.upload(owner.creator(), work, new ByteArrayInputStream(bannerImage(Color.BLUE))).id();
        String release = ARTIST_PROFILE + "/releases/" + work;
        var published = send(owner.http(), "PUT", release, songRequest(asset, cover), owner.csrf());
        assertEquals(200, published.statusCode(), published.body());
        String song = field(published.body(), "id");
        String artist = field(send(owner.http(), "GET", ARTIST_PROFILE, null, null).body(), "publicId");
        String artistSong = "/api/public/artists/" + artist + "/songs/" + song + "/1/";
        String discoverSong = "/api/public/discover/songs/" + song + "/1/";
        assertEquals(200, send(owner.http(), "PUT", ARTIST_PROFILE + "/visibility", "{\"published\":true}", owner.csrf()).statusCode());
        assertEquals(200, send(owner.http(), "PUT", release + "/discover", "{\"version\":1}", owner.csrf()).statusCode());
        var shared = List.of(artistSong + "cover", artistSong + "lyrics", discoverSong + "cover", discoverSong + "lyrics");
        var profileOnly = List.of(artistSong + "profile-cover", artistSong + "profile-lyrics");
        for (String path : shared) assertEquals(200, readBytes(visitor, path).statusCode(), path);
        assertEquals(200, send(owner.http(), "DELETE", release + "/discover", null, owner.csrf()).statusCode());
        for (String path : shared) {
            assertEquals(404, readBytes(visitor, path).statusCode(), path);
            assertEquals(404, send(visitor, "HEAD", path, null, null).statusCode(), path);
        }
        for (String path : profileOnly) assertEquals(200, readBytes(visitor, path).statusCode(), path);
        assertEquals(200, send(owner.http(), "PUT", ARTIST_PROFILE + "/visibility", "{\"published\":false}", owner.csrf()).statusCode());
        for (String path : profileOnly) assertEquals(404, readBytes(visitor, path).statusCode(), path);
    }

    @Test void discoverRequiresExplicitPublicationAndTracksArtistVisibility() throws Exception {
        var owner = artistSession("Discover artist");
        var other = artistSession("Another artist");
        var visitor = HttpClient.newHttpClient();
        var song = releaseArtistSong(owner, "First Discover song", 7);
        var profile = send(owner.http(), "GET", ARTIST_PROFILE, null, null);
        String artistId = field(profile.body(), "publicId");
        String publicArtist = "/api/public/artists/" + artistId;
        String releasePath = ARTIST_PROFILE + "/releases/" + song.work();
        String publishPath = releasePath + "/discover";
        String feed = "/api/public/discover";
        String version = "{\"version\":1}";

        for (String path : java.util.List.of(feed, feed + "?view=shelves")) {
            assertEquals(200, send(visitor, "GET", path, null, null).statusCode());
            assertEquals(200, send(visitor, "HEAD", path, null, null).statusCode());
            assertFalse(send(visitor, "GET", path, null, null).body().contains(song.id()));
        }
        assertEquals(403, send(visitor, "POST", feed + "/songs/" + song.id() + "/1/play", null, null).statusCode());
        assertEquals(200, send(owner.http(), "GET", feed, null, null).statusCode());
        assertFalse(send(owner.http(), "GET", feed, null, null).body().contains(song.id()));
        assertEquals(409, send(owner.http(), "PUT", publishPath, version, owner.csrf()).statusCode());
        assertEquals(200, send(owner.http(), "PUT", ARTIST_PROFILE + "/visibility",
                "{\"published\":true}", owner.csrf()).statusCode());
        assertEquals(200, send(other.http(), "PUT", ARTIST_PROFILE + "/visibility",
                "{\"published\":true}", other.csrf()).statusCode());
        assertTrue(send(visitor, "GET", publicArtist, null, null).body().contains(song.id()));
        assertFalse(send(owner.http(), "GET", feed, null, null).body().contains(song.id()));
        assertEquals(403, send(owner.http(), "PUT", publishPath, version, null).statusCode());
        assertEquals(404, send(other.http(), "PUT", publishPath, version, other.csrf()).statusCode());
        assertEquals(409, send(owner.http(), "PUT", publishPath, "{\"version\":2}", owner.csrf()).statusCode());

        var published = send(owner.http(), "PUT", publishPath, version, owner.csrf());
        assertEquals(200, published.statusCode(), published.body());
        assertTrue(published.body().contains("\"onDiscover\":true"));
        var firstFeed = send(visitor, "GET", feed, null, null);
        assertEquals("no-store", firstFeed.headers().firstValue("cache-control").orElseThrow());
        assertTrue(firstFeed.body().contains(song.id()));
        assertTrue(firstFeed.body().contains(artistId));
        assertFalse(firstFeed.body().contains(song.work()));
        assertFalse(firstFeed.body().contains(owner.creator()));
        assertEquals(200, send(owner.http(), "PUT", publishPath, version, owner.csrf()).statusCode());
        assertEquals(firstFeed.body(), send(owner.http(), "GET", feed, null, null).body());
        assertTrue(send(owner.http(), "GET", feed + "?genre=folk&q=discover", null, null).body().contains(song.id()));
        assertTrue(send(owner.http(), "GET", feed + "?q=Discover%20artist", null, null).body().contains(song.id()));
        assertFalse(send(owner.http(), "GET", feed + "?genre=rock", null, null).body().contains(song.id()));
        assertFalse(send(owner.http(), "GET", feed + "?q=%25", null, null).body().contains(song.id()));
        assertFalse(firstFeed.body().contains("民谣"), "Private style text should not be returned");
        var shelves = send(owner.http(), "GET", feed + "?view=shelves", null, null);
        assertEquals(200, shelves.statusCode(), shelves.body());
        assertTrue(shelves.body().contains("\"listeningDataAvailable\":false"), shelves.body());
        assertTrue(shelves.body().contains(song.id()), shelves.body());
        String playPath = feed + "/songs/" + song.id() + "/1/play";
        assertEquals(204, send(owner.http(), "POST", playPath, null, null).statusCode());
        assertEquals(404, send(owner.http(), "POST", playPath.replace("/1/", "/2/"), null, null).statusCode());
        var popular = send(owner.http(), "GET", feed + "?popular=true", null, null);
        assertTrue(popular.body().contains("\"plays\":1"), popular.body());
        assertTrue(popular.body().contains("\"artists\":[{\"artistId\":\"" + artistId + "\""), popular.body());
        assertFalse(send(owner.http(), "GET", feed + "?featured=true", null, null).body().contains(song.id()));
        assertEquals(403, send(owner.http(), "PUT", "/api/app/discover/editor/songs/" + song.id(),
                "{\"featured\":true}", owner.csrf()).statusCode());
        artistProfiles.setDiscoverFeatured(song.id(), true);
        assertTrue(send(owner.http(), "GET", feed + "?featured=true", null, null).body().contains(song.id()));

        String thumbnail = feed + "/songs/" + song.id() + "/1/thumbnail.png";
        var cardImage = readBytes(visitor, thumbnail);
        assertEquals(200, cardImage.statusCode());
        assertEquals("image/png", cardImage.headers().firstValue("content-type").orElseThrow());
        assertNotNull(ImageIO.read(new ByteArrayInputStream(cardImage.body())));

        String legacy = publicArtist + "/songs/" + song.id() + "/1/audio";
        String audio = publicArtist + "/songs/" + song.id() + "/1/profile-audio";
        String discover = feed + "/songs/" + song.id() + "/1";
        for (String path : List.of(legacy, discover + "/audio", discover + "/lyrics")) {
            assertEquals(200, send(visitor, "GET", path, null, null).statusCode(), path);
        }
        assertEquals(200, readBytes(visitor, audio).statusCode());
        assertEquals(200, send(owner.http(), "DELETE", publishPath, null, owner.csrf()).statusCode());
        assertFalse(send(owner.http(), "GET", feed, null, null).body().contains(song.id()));
        assertEquals(404, send(owner.http(), "POST", playPath, null, null).statusCode());
        assertEquals(404, readBytes(visitor, thumbnail).statusCode());
        for (String path : List.of(legacy, discover + "/audio", discover + "/lyrics")) {
            assertEquals(404, send(visitor, "GET", path, null, null).statusCode(), path);
            assertEquals(404, send(visitor, "HEAD", path, null, null).statusCode(), path);
        }
        assertEquals(200, readBytes(visitor, audio).statusCode());
        assertEquals(200, send(owner.http(), "PUT", publishPath, version, owner.csrf()).statusCode());
        assertFalse(send(owner.http(), "GET", feed + "?featured=true", null, null).body().contains(song.id()));

        assertEquals(200, send(owner.http(), "PUT", ARTIST_PROFILE + "/visibility",
                "{\"published\":false}", owner.csrf()).statusCode());
        assertFalse(send(owner.http(), "GET", feed, null, null).body().contains(song.id()));
        assertEquals(404, readBytes(visitor, audio).statusCode());
        assertEquals(200, send(owner.http(), "PUT", ARTIST_PROFILE + "/visibility",
                "{\"published\":true}", owner.csrf()).statusCode());
        assertFalse(send(owner.http(), "GET", feed, null, null).body().contains(song.id()));
        assertEquals(200, readBytes(visitor, audio).statusCode());

        assertEquals(200, send(owner.http(), "PUT", publishPath, version, owner.csrf()).statusCode());
        String replacement = media.importAudio(owner.creator(), song.work(), new ByteArrayInputStream(wav(9))).id();
        assertEquals(200, send(owner.http(), "PUT", releasePath,
                "{\"assetId\":\"" + replacement + "\",\"title\":\"Updated Discover song\"}", owner.csrf()).statusCode());
        assertFalse(send(owner.http(), "GET", feed, null, null).body().contains(song.id()));
        assertEquals(404, readBytes(visitor, audio).statusCode());
        assertEquals(409, send(owner.http(), "PUT", publishPath, version, owner.csrf()).statusCode());
        assertEquals(200, send(owner.http(), "PUT", publishPath, "{\"version\":2}", owner.csrf()).statusCode());
        assertTrue(send(owner.http(), "GET", feed, null, null).body().contains("Updated Discover song"));
        assertEquals(200, send(owner.http(), "DELETE", releasePath, null, owner.csrf()).statusCode());
        assertFalse(send(owner.http(), "GET", feed, null, null).body().contains(song.id()));
        assertEquals(404, readBytes(visitor, audio.replace("/1/", "/2/")).statusCode());
        assertNotNull(media.locate(owner.creator(), song.work(), replacement));
    }

    @Test void anonymousCatalogOnlyIndexesCurrentExplicitPublicationsAndSupportsRangeListening() throws Exception {
        var owner = artistSession("Catalog artist");
        var visitor = HttpClient.newHttpClient();
        var release = releaseArtistSong(owner, "Fixture <Duet> & Song", 21);
        String asset = jdbc.queryForObject("SELECT asset_id FROM artist_song_release WHERE id=?", String.class, release.id());
        String artist = field(send(owner.http(), "GET", ARTIST_PROFILE, null, null).body(), "publicId");
        String selection = ARTIST_PROFILE + "/releases/" + release.work() + "/discover";
        String page = "/discover/songs/" + release.id() + "/1";
        String audio = "/api/public" + page + "/audio";
        assertEquals(200, send(owner.http(), "PUT", ARTIST_PROFILE + "/visibility", "{\"published\":true}", owner.csrf()).statusCode());
        var privatePage = send(visitor, "GET", page, null, null);
        assertEquals(404, privatePage.statusCode());
        assertEquals("noindex", privatePage.headers().firstValue("X-Robots-Tag").orElseThrow());
        assertFalse(send(visitor, "GET", "/sitemap.xml", null, null).body().contains(release.id()));
        assertEquals(200, send(owner.http(), "PUT", selection, "{\"version\":1}", owner.csrf()).statusCode());
        artistProfiles.setDiscoverFeatured(release.id(), true);

        for (String path : List.of(page, "/en" + page)) {
            var rendered = send(visitor, "GET", path, null, null);
            assertEquals(200, rendered.statusCode(), rendered.body());
            String body = rendered.body();
            assertTrue(body.contains("id=\"app\""));
            assertTrue(body.contains("Fixture &lt;Duet&gt; &amp; Song"));
            assertFalse(body.contains("<Duet>"));
            assertTrue(body.contains("MusicRecording"));
            assertTrue(body.contains("rel=\"canonical\" href=\"https://cheerfulmusic.com" + path + "\""));
            assertTrue(body.contains("hreflang=\"en\""));
            assertTrue(body.contains("hreflang=\"zh-CN\""));
            assertFalse(body.contains(release.work()));
            assertFalse(body.contains(owner.creator()));
            assertFalse(body.contains(asset));
            assertTrue(body.contains(audio));
            assertTrue(send(visitor, "HEAD", path, null, null).body().isEmpty());
        }
        for (String listing : List.of("/", "/zh/", "/discover", "/en/discover")) {
            var response = send(visitor, "GET", listing, null, null);
            assertEquals(200, response.statusCode(), listing);
            String href = listing.equals("/") || listing.equals("/en/discover") ? "/en" + page : page;
            assertTrue(response.body().contains("href=\"" + href + "\""), listing);
            assertFalse(response.body().contains("/gift/") || response.body().contains("/song/"), listing);
        }
        var sitemap = send(visitor, "GET", "/sitemap.xml", null, null);
        assertEquals(200, sitemap.statusCode());
        for (String path : List.of(page, "/en" + page)) {
            assertTrue(sitemap.body().contains("<loc>https://cheerfulmusic.com" + path + "</loc>"), path);
        }
        assertFalse(sitemap.body().contains("/gift/") || sitemap.body().contains("/song/"));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + audio))
                .header("Range", "bytes=0-3").GET().build();
        var range = visitor.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, range.statusCode());
        assertEquals(4, range.body().length);
        assertTrue(range.headers().firstValue("Content-Range").orElseThrow().startsWith("bytes 0-3/"));
        for (String invalid : List.of(page + "0", page + "/unknown", "/discover/songs/" + release.id(),
                "/en/discover/songs/" + "a".repeat(43) + "/1", page.replace("/1", "/9999999999999999999"))) {
            var miss = send(visitor, "GET", invalid, null, null);
            assertEquals(404, miss.statusCode(), invalid);
            assertEquals("noindex", miss.headers().firstValue("X-Robots-Tag").orElseThrow(), invalid);
        }

        jdbc.update("INSERT INTO media_asset_annotation(asset_id,deleted_at) VALUES (?,CURRENT_TIMESTAMP)", asset);
        for (String listing : List.of("/", "/zh/", "/discover", "/api/public/discover", "/api/public/discover?view=shelves",
                "/sitemap.xml")) {
            assertFalse(send(visitor, "GET", listing, null, null).body().contains(release.id()), listing);
        }
        for (String path : List.of(page, "/en" + page, "/api/public" + page, audio)) {
            assertEquals(404, send(visitor, "GET", path, null, null).statusCode(), path);
        }
    }

    private ArtistSession artistSession(String name) throws Exception {
        var browser = browser();
        assertEquals(200, enter(browser).statusCode());
        String csrf = field(send(browser.http(), "GET", "/api/public/csrf", null, null).body(), "token");
        var session = send(browser.http(), "POST", "/api/public/session", "{}", csrf);
        assertEquals(200, session.statusCode(), session.body());
        String creator = field(session.body(), "creatorId");
        linkFixtureAccount(creator);
        var profile = saveArtist(browser, csrf, name, null);
        assertEquals(200, profile.statusCode(), profile.body());
        return new ArtistSession(browser.http(), csrf, creator);
    }

    private ArtistRelease releaseArtistSong(ArtistSession owner, String title, int sample) throws Exception {
        String work = works.create(owner.creator(),
                new WorkApi.Draft("Friend", "生日", "Story", "Message", "民谣", title)).id();
        String asset = media.importAudio(owner.creator(), work, new ByteArrayInputStream(wav(sample))).id();
        var release = send(owner.http(), "PUT", ARTIST_PROFILE + "/releases/" + work,
                "{\"assetId\":\"" + asset + "\",\"title\":\"" + title + "\"}", owner.csrf());
        assertEquals(200, release.statusCode(), release.body());
        return new ArtistRelease(work, field(release.body(), "id"));
    }

    private void assertFeaturedUpdateRejected(ArtistSession owner, String release, byte[] cover) throws Exception {
        var before = send(owner.http(), "GET", ARTIST_PROFILE, null, null);
        assertEquals(200, before.statusCode(), before.body());
        var rejected = postArtistProfile(owner.http(), owner.csrf(), Map.of(
                "stageName", "Rejected name", "tagline", "Rejected tagline", "featuredReleaseId", release), "cover", cover);
        assertEquals(400, rejected.statusCode(), rejected.body());
        assertTrue(rejected.body().contains("INVALID_ARTIST_FEATURED_RELEASE"), rejected.body());
        var after = send(owner.http(), "GET", ARTIST_PROFILE, null, null);
        assertEquals(200, after.statusCode(), after.body());
        assertEquals(before.body(), after.body(), "Rejected update should preserve all profile fields");
    }

    private static byte[] bannerImage(Color color) throws Exception {
        var image = new BufferedImage(640, 240, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
        } finally {
            graphics.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    private void linkFixtureAccount(String creator) {
        jdbc.update("""
                INSERT INTO creator_oidc_identity(subject_hash,creator_id,display_name,created_at,updated_at)
                VALUES (?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, UUID.randomUUID().toString(), creator, "Fixture account");
    }

    private HttpResponse<String> saveArtist(Browser browser, String csrf, String name, byte[] avatar) throws Exception {
        return postArtistProfile(browser.http(), csrf, Map.of("stageName", name, "tagline", "A test tagline"), "avatar", avatar);
    }

    private HttpResponse<String> postArtistProfile(HttpClient client, String csrf, Map<String, String> fields,
            String imageField, byte[] image) throws Exception {
        String boundary = "ArtistBoundary";
        var body = new ByteArrayOutputStream();
        for (var field : fields.entrySet()) {
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field.getKey() + "\"\r\n\r\n"
                    + field.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        if (image != null) {
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + imageField + "\"; filename=\"image.png\"\r\n"
                    + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(image);
            body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ARTIST_PROFILE))
                .header("X-XSRF-TOKEN", csrf).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String songRequest(String asset, String cover) {
        return "{\"assetId\":\"" + asset + "\",\"coverId\":\"" + cover + "\",\"title\":\"Song\"}";
    }

    private static byte[] wav(int sample) {
        return ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(40)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(4).putInt(sample).array();
    }

    private HttpResponse<byte[]> readBytes(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> upload(Browser browser, String csrf, String path, String type, String filename, byte[] data) throws Exception {
        String boundary = "ShareBoundary";
        byte[] prefix = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\nContent-Type: " + type + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] body = java.nio.ByteBuffer.allocate(prefix.length + data.length + suffix.length).put(prefix).put(data).put(suffix).array();
        var response = browser.http().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("X-XSRF-TOKEN", csrf).header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body()); return response;
    }
}
