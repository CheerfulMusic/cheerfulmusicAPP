package com.qingfeng.music.server.web;

import com.aliyun.oss.OSS;
import com.aliyun.oss.common.comm.ResponseMessage;
import com.aliyun.oss.model.*;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.artist.ArtistProfileService;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Full servlet/security/identity HTTP path; fixtures and object writes exist only in an in-memory test context. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
    "spring.datasource.url=jdbc:h2:mem:listening_cdn;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=", "spring.flyway.target=44",
    "qingfeng.listening.guest-preview.enabled=true", "qingfeng.listening.prewarm.enabled=false",
    "qingfeng.cdn.enabled=true", "qingfeng.cdn.key-primary=local-fixture-key",
    "qingfeng.oss.bucket=", "qingfeng.media.storage=local",
    "qingfeng.invite-gate.enabled=true", "qingfeng.invite-gate.codes=LISTENING-TEST",
    "qingfeng.invite-gate.signing-key=test-only-signing-key-at-least-32-characters",
    "qingfeng.invite-gate.ip-attempts-per-minute=1000"})
@ActiveProfiles("test")
@Import(PublicListeningCdnIntegrationTest.Fixtures.class)
class PublicListeningCdnIntegrationTest {
    static final String ASSET="11111111-1111-4111-8111-111111111111";
    static final String SAMPLE="/media/sample-love-v2-preview-128.mp3";
    static final String API_SAMPLE="/api/public/listening/samples/sample-love-v2-preview-128.mp3";
    static final String SONG="/api/public/discover/songs/"+ASSET+"/1/audio";
    static final FixtureObjects OBJECTS=new FixtureObjects();
    @org.springframework.test.context.DynamicPropertySource
    static void properties(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("qingfeng.cdn.domain",()->System.getProperty("qingfeng.listening.test.cdn-origin","https://cdn.example.test"));
    }
    @Value("${local.server.port}") int port;
    @Autowired IdentityApi identity;
    @Autowired JdbcTemplate db;
    record Browser(HttpClient http,CookieManager cookies) {}
    Browser browser(){var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);return new Browser(HttpClient.newBuilder().cookieHandler(cookies).build(),cookies);}
    HttpResponse<String> send(Browser browser,String path) throws Exception {
        return browser.http().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).GET().build(),HttpResponse.BodyHandlers.ofString());
    }
    void login(Browser browser,String kind) throws Exception {
        var result=browser.http().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/__listening_test/login/"+kind))
            .POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,result.statusCode(),result.body());
        assertTrue(result.headers().allValues("Set-Cookie").stream().anyMatch(c->c.contains("Path=/api")&&c.contains("HttpOnly")));
    }
    @Test void guestCookiesNeverGrantFullAudioAndBothPathsIssueCdnUrls() throws Exception {
        var guest=browser();
        assertTrue(send(guest,"/api/public/listening/status").body().contains("\"authenticated\":false"));
        var unverified=identity.create();var cookie=new HttpCookie("QF_SESSION",unverified.token());cookie.setPath("/api");
        guest.cookies().getCookieStore().add(URI.create("http://127.0.0.1:"+port),cookie);
        assertTrue(send(guest,"/api/public/listening/status").body().contains("\"authenticated\":false"));
        long start=System.nanoTime();
        for(String path:List.of(API_SAMPLE,SONG)){
            var response=send(guest,path);assertEquals(302,response.statusCode(),response.body());
            var location=URI.create(response.headers().firstValue("Location").orElseThrow());
            assertTrue(location.getPath().startsWith("/"+GuestAudioPreviews.PREFIX),location.toString());
            assertTrue(location.getQuery().contains("auth_key="));
            assertFalse(response.headers().allValues("Vary").stream().noneMatch(v->v.contains("Cookie")));
        }
        System.out.println("LISTENING_COLD_TWO_ROUTES_MS="+(System.nanoTime()-start)/1_000_000);
        assertEquals(404,send(guest,"/api/public/listening/samples/unregistered.mp3").statusCode());
        assertEquals(403,send(guest,"/api/app/works").statusCode(),"Listening must not grant private creation access");
    }
    @Test void realCookiePathWorksForGoogleEmailAndPhoneIncludingOldLinks() throws Exception {
        for(String kind:List.of("google","email","phone")){
            var browser=browser();login(browser,kind);
            var status=send(browser,"/api/public/listening/status");
            assertEquals(200,status.statusCode());assertTrue(status.body().contains("\"authenticated\":true"));
            assertTrue(status.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            var legacy=send(browser,SAMPLE);assertEquals(302,legacy.statusCode());
            assertEquals(API_SAMPLE,legacy.headers().firstValue("Location").orElseThrow());
            for(String path:List.of(API_SAMPLE,SONG)){
                var full=send(browser,path);assertEquals(302,full.statusCode(),full.body());
                String location=full.headers().firstValue("Location").orElseThrow();
                assertFalse(location.contains(GuestAudioPreviews.PREFIX));assertTrue(location.contains("auth_key="));
            }
        }
    }
    @Test void publicIdentityStatusIsReadableWithoutAnInvitation() throws Exception {
        var guest=browser();
        for(String path:List.of("/api/public/auth/google/status","/api/public/auth/logto/status","/api/public/auth/native/status")){
            var response=send(guest,path);assertEquals(200,response.statusCode(),path+response.body());
            assertFalse(response.body().contains("INVITE_REQUIRED"));
        }
    }
    @Test @EnabledIfSystemProperty(named="qingfeng.listening.browser.marker",matches=".+")
    void browserHarness() throws Exception {
        Path marker=Path.of(System.getProperty("qingfeng.listening.browser.marker")).toAbsolutePath();
        assertTrue(marker.toString().startsWith("D:"));
        String root=OBJECTS.root.toString().replace("\\","\\\\");
        Files.writeString(marker,"{\"apiPort\":"+port+",\"objectRoot\":\""+root+"\",\"sample\":\""+SAMPLE+"\",\"song\":\""+SONG+"\"}");
        Path stop=marker.resolveSibling("browser-stop");long end=System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(12);
        while(!Files.exists(stop)&&System.nanoTime()<end)Thread.sleep(250);
        assertTrue(Files.exists(stop),"Browser verification did not finish");
    }
    @TestConfiguration(proxyBeanMethods=false)
    static class Fixtures {
        @Bean @Order(0) SecurityFilterChain fixtureSecurity(HttpSecurity http)throws Exception {
            return http.securityMatcher("/__listening_test/**").csrf(c->c.disable()).authorizeHttpRequests(a->a.anyRequest().permitAll()).build();
        }
        @Bean FixtureLogin fixtureLogin(IdentityApi identity,JdbcTemplate db){return new FixtureLogin(identity,db);}
        @Bean @Primary RecommendationOssRedirect fixtureSamples(MediaCdnSigner cdn){return new RecommendationOssRedirect(OBJECTS.oss,"test-bucket",true,java.time.Clock.systemUTC(),cdn);}
        @Bean @Primary GuestAudioPreviews fixturePreviews(MediaCdnSigner cdn){return new GuestAudioPreviews(OBJECTS.root.resolve("clips"),OBJECTS.ffmpeg,OBJECTS.oss,"test-bucket",cdn);}
        @Bean @Primary ArtistProfileService fixtureProfiles(){
            var profiles=mock(ArtistProfileService.class);
            var ref=new MediaApi.MediaRef("oss:"+ASSET+".mp3",OBJECTS.size,"audio/mpeg",ASSET+".mp3");
            when(profiles.discoverAudioRef(ASSET,1)).thenReturn(ref);
            when(profiles.discoverAudio(ASSET,1)).thenAnswer(inv->new MediaApi.Content(OBJECTS.size,"audio/mpeg",ASSET+".mp3",()->Files.newInputStream(OBJECTS.full)));
            return profiles;
        }
    }
    @RestController
    static class FixtureLogin {
        final IdentityApi identity;final JdbcTemplate db;
        FixtureLogin(IdentityApi identity,JdbcTemplate db){this.identity=identity;this.db=db;}
        @PostMapping("/__listening_test/login/{kind}") ResponseEntity<Map<String,Boolean>> login(@PathVariable String kind){
            assertTrue(List.of("google","email","phone").contains(kind));
            assertTrue(db.getDataSource()!=null);
            try(var connection=db.getDataSource().getConnection()){assertTrue(connection.getMetaData().getURL().startsWith("jdbc:h2:mem:"));}
            catch(java.sql.SQLException e){throw new IllegalStateException(e);}
            var session=identity.create();String hash=UUID.randomUUID().toString().replace("-","")+UUID.randomUUID().toString().replace("-","");
            var now=Timestamp.from(Instant.now());
            if(kind.equals("google"))db.update("INSERT INTO creator_google_identity(subject_hash,creator_id,email,display_name,created_at,updated_at) VALUES(?,?,?,?,?,?)",hash,session.creatorId(),"test@example.invalid","fixture",now,now);
            else db.update("INSERT INTO creator_oidc_identity(subject_hash,creator_id,email,phone_masked,display_name,created_at,updated_at) VALUES(?,?,?,?,?,?,?)",hash,session.creatorId(),kind.equals("email")?"test@example.invalid":null,kind.equals("phone")?"***0000":null,"fixture",now,now);
            return ResponseEntity.ok().header("Set-Cookie",ResponseCookie.from("QF_SESSION",session.token()).httpOnly(true).path("/api").sameSite("Lax").build().toString()).body(Map.of("authenticated",true));
        }
    }
    static class FixtureObjects {
        final Path root,full;final long size;final OSS oss=mock(OSS.class);
        final String ffmpeg=System.getenv().getOrDefault("QF_EDITORIAL_TEST_FFMPEG","ffmpeg");
        FixtureObjects(){try{
            root=Files.createTempDirectory("listening-test-objects-");full=root.resolve("source.mp3");
            var process=new ProcessBuilder(ffmpeg,"-nostdin","-v","error","-f","lavfi","-i","sine=frequency=440:sample_rate=44100","-t","65","-c:a","libmp3lame","-b:a","128k","-y",full.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if(process.waitFor()!=0)throw new IOException("Fixture encoder failed");size=Files.size(full);
            for(String key:List.of(RecommendationOssRedirect.PREVIEW_PREFIX+"sample-love-v2-preview-128.mp3","qingfeng/audio/"+ASSET+".mp3")){
                Path file=path(key);Files.createDirectories(file.getParent());Files.copy(full,file);
            }
            when(oss.doesObjectExist(anyString(),anyString())).thenAnswer(inv->Files.isRegularFile(path(inv.getArgument(1))));
            when(oss.getObjectMetadata(anyString(),anyString())).thenAnswer(inv->{var metadata=new ObjectMetadata();metadata.setContentLength(Files.size(path(inv.getArgument(1))));return metadata;});
            when(oss.getObject(anyString(),anyString())).thenAnswer(inv->{
                var object=new OSSObject();var input=Files.newInputStream(path(inv.getArgument(1)));object.setObjectContent(input);
                var response=mock(ResponseMessage.class);doAnswer(call->{input.close();return null;}).when(response).abort();object.setResponse(response);return object;
            });
            when(oss.getObject(any(GetObjectRequest.class))).thenAnswer(inv->{
                var request=(GetObjectRequest)inv.getArgument(0);
                assertArrayEquals(new long[]{0,-1},request.getRange());
                return oss.getObject(request.getBucketName(),request.getKey());
            });
            when(oss.putObject(any(PutObjectRequest.class))).thenAnswer(inv->{var request=(PutObjectRequest)inv.getArgument(0);Path file=path(request.getKey());Files.createDirectories(file.getParent());Files.copy(request.getInputStream(),file,StandardCopyOption.REPLACE_EXISTING);return new PutObjectResult();});
        }catch(Exception failure){throw new IllegalStateException(failure);}}
        Path path(String key){Path file=root.resolve(key).normalize();if(!file.startsWith(root))throw new IllegalArgumentException();return file;}
    }
}
