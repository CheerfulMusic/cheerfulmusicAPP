package com.qingfeng.music.server.download;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
    "spring.datasource.url=jdbc:h2:mem:browser_download_http;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "qingfeng.download.handoff-key=test-only-download-http-shared-key-123456", "qingfeng.invite-gate.enabled=false"
})
@ActiveProfiles("test")
class BrowserDownloadHttpTest {
    @Value("${local.server.port}") int port;
    @Autowired BrowserDownloadLinks links;
    @Autowired IdentityApi identity;
    @MockitoBean com.qingfeng.music.media.application.MediaService media;
    @MockitoBean DownloadEntitlements accounts;
    @MockitoBean SharedDownloadGrants gifts;
    private final HttpClient browser = HttpClient.newHttpClient();
    private HttpResponse<byte[]> get(String path, String range) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path));
        if(range!=null)request.header("Range",range);
        return browser.send(request.GET().build(),HttpResponse.BodyHandlers.ofByteArray());
    }
    @Test void externalBrowserCanOnlyReadTheSignedRecordingWithoutCookies() throws Exception {
        when(accounts.verifiedOwner(any())).thenReturn("owner");
        when(accounts.unlocked("owner","work","asset")).thenReturn(true);
        when(media.open("owner","work","asset")).thenReturn(new MediaApi.Content(6,"audio/mpeg","song.mp3",()->new ByteArrayInputStream(new byte[]{1,2,3,4,5,6})));
        var link=links.issue(new CreatorPrincipal("owner"),"app/works/work/audio/asset/download","我的歌.mp3");
        var page=get(link.path(),null);
        assertEquals(200,page.statusCode());
        assertEquals("no-referrer",page.headers().firstValue("referrer-policy").orElseThrow());
        assertEquals("no-store",page.headers().firstValue("cache-control").orElseThrow());
        var file=get(link.path()+"/file","bytes=1-3");
        assertEquals(206,file.statusCode()); assertArrayEquals(new byte[]{2,3,4},file.body());
        assertEquals("bytes 1-3/6",file.headers().firstValue("content-range").orElseThrow());
        assertEquals(401,get("/api/app/works/work/audio/asset?download=true",null).statusCode());
        assertEquals(401,get("/api/app/download-links/status",null).statusCode());
        assertEquals(410,get(link.path()+"x",null).statusCode());
        verify(accounts,never()).unlock(any(),any(),any(),any());
    }
    @Test void mintRequiresLoginAndCsrfAndDoesNotUnlockAgain() throws Exception {
        when(accounts.verifiedOwner(any())).thenReturn("owner");
        when(accounts.unlocked("owner","work","asset")).thenReturn(true);
        when(media.open("owner","work","asset")).thenReturn(new MediaApi.Content(1,"audio/mpeg","song.mp3",()->new ByteArrayInputStream(new byte[]{7})));
        var cookies = new java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL);
        var client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String base = "http://127.0.0.1:"+port;
        var csrf = client.send(HttpRequest.newBuilder(URI.create(base+"/api/public/csrf")).GET().build(),HttpResponse.BodyHandlers.ofString());
        var matcher = java.util.regex.Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"").matcher(csrf.body());
        assertTrue(matcher.find(),csrf.body()); String token = matcher.group(1);
        var request = HttpRequest.newBuilder(URI.create(base+"/api/app/download-links")).header("Content-Type","application/json")
                .header("X-XSRF-TOKEN",token).POST(HttpRequest.BodyPublishers.ofString("{\"source\":\"app/works/work/audio/asset/download\",\"filename\":\"song.mp3\"}"));
        assertEquals(401,client.send(request.build(),HttpResponse.BodyHandlers.ofString()).statusCode());
        var session = identity.create();
        var cookie = new java.net.HttpCookie("QF_SESSION",session.token()); cookie.setPath("/"); cookie.setVersion(0);
        cookies.getCookieStore().add(URI.create(base),cookie);
        var minted = client.send(request.build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,minted.statusCode(),minted.body());
        assertTrue(minted.body().contains(BrowserDownloadLinks.PUBLIC_PATH));
        var noCsrf = HttpRequest.newBuilder(URI.create(base+"/api/app/download-links")).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"source\":\"app/works/work/audio/asset/download\"}")).build();
        assertEquals(403,client.send(noCsrf,HttpResponse.BodyHandlers.ofString()).statusCode());
        verify(accounts,never()).unlock(any(),any(),any(),any());
    }
}
