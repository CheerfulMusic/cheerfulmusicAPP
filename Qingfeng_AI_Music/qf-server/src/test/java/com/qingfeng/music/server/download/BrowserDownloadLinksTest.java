package com.qingfeng.music.server.download;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.app.BrowserDownloadController;
import java.io.ByteArrayInputStream;
import java.time.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class BrowserDownloadLinksTest {
    private final MediaApi media = mock(MediaApi.class);
    private final DownloadEntitlements accounts = mock(DownloadEntitlements.class);
    private final SharedDownloadGrants gifts = mock(SharedDownloadGrants.class);
    private final String key = "test-only-shared-download-key-32-characters";
    private final Instant now = Instant.parse("2026-12-08T00:00:00Z");
    private final String source = "app/works/work/audio/asset/download";
    private BrowserDownloadLinks service(long elapsed) { return new BrowserDownloadLinks(media, accounts, gifts, key, Clock.fixed(now.plusSeconds(elapsed), ZoneOffset.UTC)); }
    private final MediaApi.Content content = new MediaApi.Content(8, "audio/mpeg", "stored.mp3", () -> new ByteArrayInputStream(new byte[]{1,2,3,4,5,6,7,8}));
    @BeforeEach void setup() {
        when(accounts.verifiedOwner(any())).thenAnswer(call -> ((CreatorPrincipal)call.getArgument(0)).id());
        when(accounts.unlocked("owner", "work", "asset")).thenReturn(true);
        when(media.open("owner", "work", "asset")).thenReturn(content);
    }
    private String token() { return service(0).issue(new CreatorPrincipal("owner"), source, "阴天小雨.mp3").path().substring(BrowserDownloadLinks.PUBLIC_PATH.length() + 1); }
    @Test void worksAcrossNodesWithoutBrowserSessionAndNeverCharges() throws Exception {
        String token = token();
        assertEquals("阴天小雨.mp3", service(899).resolve(token).filename());
        var controller = new BrowserDownloadController(service(0));
        assertEquals(200, controller.page(token).getStatusCode().value());
        assertTrue(controller.page(token).getBody().contains("无需重新登录"));
        var response = controller.file(token, "bytes=2-4");
        assertEquals(206, response.getStatusCode().value());
        assertEquals("bytes 2-4/8", response.getHeaders().getFirst("Content-Range"));
        assertArrayEquals(new byte[]{3,4,5}, response.getBody().getInputStream().readAllBytes());
        assertTrue(response.getHeaders().getFirst("Content-Disposition").startsWith("attachment;"));
        assertEquals("no-store", response.getHeaders().getFirst("Cache-Control"));
        verify(accounts, never()).unlock(any(), any(), any(), any());
    }
    @Test void rejectsExpiryTamperingAndAnotherNodeKey() {
        String token = token();
        assertThrows(DomainException.class, () -> service(900).resolve(token));
        assertThrows(DomainException.class, () -> service(0).resolve("x" + token));
        assertThrows(DomainException.class, () -> service(0).resolve(token.replace('.', '_')));
        var other = new BrowserDownloadLinks(media, accounts, gifts, "different-long-enough-secret", Clock.fixed(now, ZoneOffset.UTC));
        assertThrows(DomainException.class, () -> other.resolve(token));
        assertEquals(410, new BrowserDownloadController(service(900)).page(token).getStatusCode().value());
    }
    @Test void cannotMintForLockedOrForeignRecordingAndRechecksOnRead() {
        when(accounts.unlocked("owner", "work", "asset")).thenReturn(false);
        assertThrows(DomainException.class, this::token);
        when(accounts.unlocked("owner", "work", "asset")).thenReturn(true);
        String token = token();
        when(media.get("owner", "work", "asset")).thenThrow(new DomainException("MEDIA_NOT_FOUND", "missing"));
        assertThrows(DomainException.class, () -> service(0).resolve(token));
        assertThrows(DomainException.class, this::token);
    }
    @Test void rejectsOtherSourcesMissingKeyAndUnauthenticatedOwner() {
        for (String source : new String[]{"https://evil.test/file", "app/works/work/audio/other/download", "../../secret"})
            assertThrows(DomainException.class, () -> service(0).issue(new CreatorPrincipal("owner"), source, "x"));
        assertFalse(new BrowserDownloadLinks(media, accounts, gifts, "", Clock.systemUTC()).available());
        doThrow(new DomainException("DOWNLOAD_LOGIN_REQUIRED", "login")).when(accounts).verifiedOwner(null);
        assertThrows(DomainException.class, () -> service(0).issue(null, source, "x"));
    }
    @Test void giftTokenUsesExistingPaidGrantAndValidatesItAgain() {
        String gift = "a".repeat(43);
        when(gifts.contentForToken("owner", gift)).thenReturn(content);
        String path = service(0).issue(new CreatorPrincipal("owner"), "public/gifts/" + gift + "/download", "<script>.wav").path();
        String token = path.substring(BrowserDownloadLinks.PUBLIC_PATH.length()+1);
        assertEquals("_script_.mp3", service(0).resolve(token).filename());
        when(gifts.contentForToken("owner", gift)).thenThrow(new DomainException("SHARE_NOT_FOUND", "gone"));
        assertThrows(DomainException.class, () -> service(0).resolve(token));
        verify(gifts, never()).unlock(any(), any());
    }
    @Test void downloadReadPassesInvitationGateButNotOtherPrivateOperations() throws Exception {
        var settings = new com.qingfeng.music.server.invite.InviteGateSettings(true, java.util.List.of("test-invitation-code"), key, Duration.ofHours(1), 10, false);
        var gate = new com.qingfeng.music.server.invite.InviteGateFilter(new com.qingfeng.music.server.invite.InviteGateService(settings));
        for (String method : new String[]{"GET", "HEAD"}) {
            var request = new org.springframework.mock.web.MockHttpServletRequest(method, "/");
            request.setServletPath(BrowserDownloadLinks.PUBLIC_PATH + "/" + token() + "/file");
            var response = new org.springframework.mock.web.MockHttpServletResponse();
            var passed = new java.util.concurrent.atomic.AtomicBoolean();
            gate.doFilter(request, response, (req, res) -> passed.set(true));
            assertTrue(passed.get());
        }
        var request = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/app/download-links");
        request.setServletPath("/api/app/download-links");
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        gate.doFilter(request, response, (req, res) -> fail("private mint bypassed invitation gate"));
        assertEquals(403, response.getStatus());
    }
}
