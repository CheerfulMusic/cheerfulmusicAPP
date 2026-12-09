package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.lyrics.application.FallbackPhotoLyricsWriter;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import com.qingfeng.music.lyrics.application.PhotoLyricsWriter;
import com.qingfeng.music.settings.CreativePlan;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
    "qingfeng.lyrics.photo.enabled=true", "qingfeng.providers.byteplus.api-key=offline-test",
    "qingfeng.credits.enabled=true", "qingfeng.credits.lyrics-cost=5",
    "spring.sql.init.schema-locations=classpath:db/test/audio_version_annotations.sql,classpath:db/migration/V63__creation_quotes.sql",
    "spring.datasource.url=jdbc:h2:mem:photo_lyrics;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "qingfeng.generation.enabled=true", "qingfeng.invite-gate.enabled=false"
})
@ActiveProfiles("test")
@Import({PhotoLyricsIntegrationTest.OfflinePhoto.class,GenerationSubmissionIntegrationTest.Providers.class})
class PhotoLyricsIntegrationTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String ARRANGEMENT="Warm folk, acoustic guitar, slow tempo";
    @Value("${local.server.port}") int port;
    @Autowired AtomicInteger photoCalls;
    @Autowired AtomicInteger qwenPhotoCalls;
    @Autowired JdbcTemplate jdbc;
    @Autowired CreditsLedger credits;
    @Autowired com.qingfeng.music.lyrics.application.CompositionRequests requests;

    @TestConfiguration(proxyBeanMethods=false)
    static class OfflinePhoto {
        @Bean AtomicInteger photoCalls(){return new AtomicInteger();}
        @Bean AtomicInteger qwenPhotoCalls(){return new AtomicInteger();}
        @Bean @Primary PhotoLyricsWriter offlinePhotoWriter(AtomicInteger photoCalls, AtomicInteger qwenPhotoCalls){
            PhotoLyricsWriter primary = (work,language,images,direction,structure)->{
                photoCalls.incrementAndGet();
                String expected = work.story().startsWith("粤语照片") ? "custom:粤语"
                    : "法语照片".equals(work.story()) ? "custom:français canadien" : "zh-CN";
                assertEquals(expected, language);
                try{
                    for (byte[] image : images) {
                        var decoded=ImageIO.read(new ByteArrayInputStream(image));
                        assertEquals(1600,decoded.getWidth());
                        assertEquals(800,decoded.getHeight());
                    }
                    if ("照片故事".equals(work.story())) {
                        assertEquals(5,images.size());
                        var first=ImageIO.read(new ByteArrayInputStream(images.get(0)));
                        var last=ImageIO.read(new ByteArrayInputStream(images.get(4)));
                        assertTrue(new Color(first.getRGB(0,0)).getRed() > 200);
                        assertTrue(new Color(last.getRGB(0,0)).getBlue() > 200);
                    } else {
                        assertEquals(1,images.size());
                    }
                }catch(java.io.IOException invalid){throw new AssertionError(invalid);}
                if (work.story().equals("结果未确认")) {
                    throw new DomainException("LYRICS_PROVIDER_TIMEOUT", "豆包测试超时");
                }
                if (work.story().startsWith("兜底")) {
                    throw new DomainException("LYRICS_PROVIDER_REJECTED", "豆包测试拒绝");
                }
                var draft = photoDraft("BYTEPLUS");
                if (work.story().equals("选了歌词模板")) {
                    String lyrics = structure.sections().stream()
                        .map(section -> "[" + section + "]" + ("Interlude".equals(section) ? "" : "\n和你一起看海"))
                        .collect(java.util.stream.Collectors.joining("\n"));
                    return new LyricsWriter.Draft(draft.title(), lyrics, draft.plan(), draft.source());
                }
                if (work.story().equals("段落顺序不符")) {
                    return new LyricsWriter.Draft(draft.title(), "[Chorus]\n和你一起看海\n[Verse]\n风吹过海面", draft.plan(), draft.source());
                }
                if ("粤语照片合格".equals(work.story())) {
                    return new LyricsWriter.Draft(draft.title(), draft.lyrics().replace("风吹过海面", "我喺佢屋企等"),
                        draft.plan(), draft.source());
                }
                return draft;
            };
            return new FallbackPhotoLyricsWriter(primary, (work,language,images,direction,structure)->{
                qwenPhotoCalls.incrementAndGet();
                if (work.story().equals("兜底也失败")) {
                    throw new DomainException("LYRICS_RESPONSE_INVALID", "千问测试拒绝");
                }
                var draft = photoDraft("QWEN");
                if ("粤语照片合格".equals(work.story())) {
                    String colloquial = draft.lyrics()
                        .replace("风吹过海面", "海風喺我耳邊吹過")
                        .replace("把脚印留在沙滩", "我啲腳印留咗喺沙灘")
                        .replace("和你一起看海", "同你一齊睇海，我唔捨得返去")
                        .replace("等天边慢慢亮起来", "等到天邊慢慢光返")
                        .replace("明天也记得这一刻", "聽日都會記得嗰一刻");
                    return new LyricsWriter.Draft(draft.title(), colloquial, draft.plan(), draft.source());
                }
                return draft;
            });
        }

        private static LyricsWriter.Draft photoDraft(String source) {
                return new LyricsWriter.Draft("海边","""
                    [Verse]
                    风吹过海面
                    [Pre-Chorus]
                    把脚印留在沙滩
                    [Chorus]
                    和你一起看海
                    [Interlude]
                    [Pre-Chorus]
                    等天边慢慢亮起来
                    [Chorus]
                    和你一起看海
                    [Bridge]
                    明天也记得这一刻
                    [Chorus]
                    和你一起看海
                    """,
                    new CreativePlan("",ARRANGEMENT,"","温暖民谣","Warm folk","AUTO","两个人坐在海边。"),source);
        }
    }

    @Test void uploadCreatesOneUnconfirmedRevisionAndItsPlanReachesTheMusicTask() throws Exception {
        int initialCalls=photoCalls.get();
        var session=session();
        var capabilities=JSON.readTree(call(session,"GET","/api/public/system/info",null).body()).path("capabilities");
        assertTrue(capabilities.path("photoLyrics").asBoolean());
        String work=field(call(session,"POST","/api/app/works",Map.of(
            "recipient","","occasion","","story","","message","","style","自动推荐","title","照片创作")),"id");
        credits.credit(owner(work), 30, "photo-music-test-" + work);
        String root="/api/app/works/"+work;
        String key=UUID.randomUUID().toString();
        byte[] png=withTextChunk(photo(Color.ORANGE),10*1024*1024);
        assertEquals(400,upload(session,root,key,new byte[]{1,2,3}).statusCode());
        assertEquals(400,upload(session,root,key,Arrays.copyOf(png,png.length+1)).statusCode());
        assertEquals(404,upload(session(),root,key,png).statusCode());
        assertEquals(initialCalls,photoCalls.get());

        var created=upload(session,root,key,png);
        String revision=field(created,"id");
        assertEquals("海边",field(created,"title"));
        assertFalse(JSON.readTree(created.body()).path("confirmed").asBoolean());
        assertEquals("BYTEPLUS",field(created,"source"));
        assertEquals("ABCD",field(created,"templateId"));
        assertFalse(JSON.readTree(created.body()).path("chorusFirst").asBoolean());
        PhotoLyricsWriter.DEFAULT_STRUCTURE.validate(field(created,"lyrics"));
        assertEquals(revision,field(upload(session,root,key,png),"id"));
        assertEquals(409,upload(session,root,key,photo(Color.BLUE)).statusCode());
        assertEquals(initialCalls+1,photoCalls.get());
        assertEquals(revision,field(call(session,"GET",root+"/lyrics/requests/"+key,null),"revisionId"));
        var settings=JSON.readTree(call(session,"GET",root+"/music-settings",null).body());
        assertEquals("两个人坐在海边。",settings.path("photoInspiration").path("summary").asText());
        assertEquals(ARRANGEMENT,settings.path("direction").path("preferences").path("freeText").asText());

        var generate=Map.of("revisionId",revision,"requestKey",UUID.randomUUID().toString());
        assertEquals(409,call(session,"POST",root+"/generations",generate).statusCode());
        assertEquals(200,call(session,"POST",root+"/lyrics/"+revision+"/confirm",Map.of()).statusCode());
        var generation=call(session,"POST",root+"/generations",generate);
        String task=field(generation,"id");
        assertEquals("海边",field(generation,"title"));
        var snapshot=call(session,"GET",root+"/generations/"+task+"/music-settings",null);
        assertTrue(field(snapshot,"style").contains(ARRANGEMENT));
    }

    @Test void appliesTheCustomTemplateAndBindsItToTheOriginalPhotoRequest() throws Exception {
        var session = session();
        String work = field(call(session, "POST", "/api/app/works", Map.of(
            "recipient", "", "occasion", "", "story", "选了歌词模板", "message", "", "style", "自动推荐", "title", "照片创作")), "id");
        String root = "/api/app/works/" + work;
        String key = UUID.randomUUID().toString();
        byte[] image = photo(Color.BLUE);
        var sections = List.of("Chorus", "Verse", "Chorus");
        var created = uploadWithTemplate(session, root, key, "photo", "zh-CN",
            Map.of("templateId", List.of("CUSTOM"), "customSections", sections), image);
        assertEquals("CUSTOM", field(created, "templateId"));
        var revision = JSON.readTree(created.body());
        assertEquals(sections, revision.path("customSections").values().stream().map(node -> node.asText()).toList());
        assertTrue(field(created, "lyrics").startsWith("[Chorus]"));
        var changed = uploadWithTemplate(session, root, key, "photo", "zh-CN",
            Map.of("templateId", List.of("ABB"), "chorusFirst", List.of("true")), image);
        assertEquals(409, changed.statusCode(), changed.body());
    }

    @Test void validatesMultiPhotoUploadsAndReplaysOnlyTheSameOrderedBatch() throws Exception {
        int initialCalls=photoCalls.get();
        var session=session();
        String work=field(call(session,"POST","/api/app/works",Map.of(
            "recipient","","occasion","","story","照片故事","message","","style","自动推荐","title","照片创作")),"id");
        String root="/api/app/works/"+work;
        String key=UUID.randomUUID().toString();
        byte[] first=photo(Color.ORANGE), last=photo(Color.BLUE), other=photo(Color.GREEN);
        assertEquals(400,uploadParts(session,root,key,"photos").statusCode());
        assertEquals(400,uploadParts(session,root,key,"photos",first,last,other,other,other,other).statusCode());
        assertEquals(400,uploadParts(session,root,key,"photo",first,last).statusCode());
        assertEquals(400,uploadParts(session,root,key,"photos",first,new byte[]{1,2,3}).statusCode());
        assertEquals(400,uploadParts(session,root,key,"photos",withTextChunk(first,5*1024*1024),last).statusCode());
        assertEquals(initialCalls,photoCalls.get());

        String revision=field(uploadParts(session,root,key,"photos",first,other,other,other,last),"id");
        assertEquals(revision,field(uploadParts(session,root,key,"photos",first,other,other,other,last),"id"));
        assertEquals(409,uploadParts(session,root,key,"photos",last,other,other,other,first).statusCode());
        assertEquals(initialCalls+1,photoCalls.get());
    }

    @ParameterizedTest @ValueSource(strings={"兜底成功", "段落顺序不符"})
    void fallbackAndReplayChargeOnlyOnceForTheSamePhotoRequest(String story) throws Exception {
        var session = session();
        String work = createPaidWork(session, story);
        String owner = owner(work);
        long balanceBefore = credits.balance(owner);
        int primaryBefore = photoCalls.get();
        int fallbackBefore = qwenPhotoCalls.get();
        String root = "/api/app/works/" + work;
        String key = UUID.randomUUID().toString();
        byte[] image = photo(Color.BLUE);
        var result = upload(session, root, key, image);
        assertEquals("QWEN", field(result, "source"));
        assertEquals("ABCD", field(result, "templateId"));
        PhotoLyricsWriter.DEFAULT_STRUCTURE.validate(field(result, "lyrics"));
        assertEquals(field(result, "id"), field(upload(session, root, key, image), "id"));
        assertEquals(primaryBefore + 1, photoCalls.get());
        assertEquals(fallbackBefore + 1, qwenPhotoCalls.get());
        assertEquals(balanceBefore - 5, credits.balance(owner));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM credit_consumption WHERE work_id=? AND request_key=? AND amount=5 AND refunded=0", Integer.class, work, key));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM lyric_revision WHERE work_id=?", Integer.class, work));
    }

    @Test void definiteFailureOfBothProvidersRefundsTheCharge() throws Exception {
        var session = session();
        String work = createPaidWork(session, "兜底也失败");
        String owner = owner(work);
        long balanceBefore = credits.balance(owner);
        String root = "/api/app/works/" + work;
        String key = UUID.randomUUID().toString();
        var failed = upload(session, root, key, photo(Color.BLUE));
        assertTrue(failed.statusCode() >= 400);
        assertEquals("FAILED", field(call(session, "GET", root + "/lyrics/requests/" + key, null), "status"));
        assertEquals(balanceBefore, credits.balance(owner));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM credit_consumption WHERE work_id=? AND request_key=? AND refunded=1", Integer.class, work, key));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM lyric_revision WHERE work_id=?", Integer.class, work));
        int callsAfterFailure = photoCalls.get();
        int backupsAfterFailure = qwenPhotoCalls.get();
        requests.failed(work, key, "LYRICS_RESPONSE_INVALID");
        requests.failed(work, key, "LYRICS_RESPONSE_INVALID");
        assertTrue(upload(session, root, key, photo(Color.BLUE)).statusCode() >= 400);
        assertEquals(balanceBefore, credits.balance(owner));
        assertEquals(callsAfterFailure, photoCalls.get());
        assertEquals(backupsAfterFailure, qwenPhotoCalls.get());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM credit_consumption WHERE work_id=? AND request_key=? AND refunded=1", Integer.class, work, key));
    }

    @Test void ambiguousTimeoutKeepsTheOriginalRequestWithNoSecondProvider() throws Exception {
        var session = session();
        String work = createPaidWork(session, "结果未确认");
        int fallbackBefore = qwenPhotoCalls.get();
        String root = "/api/app/works/" + work;
        String key = UUID.randomUUID().toString();
        assertTrue(upload(session, root, key, photo(Color.BLUE)).statusCode() >= 400);
        assertEquals("UNKNOWN", field(call(session, "GET", root + "/lyrics/requests/" + key, null), "status"));
        assertEquals(fallbackBefore, qwenPhotoCalls.get());
    }

    private String createPaidWork(Session session, String story) throws Exception {
        String work = field(call(session, "POST", "/api/app/works", Map.of(
            "recipient", "", "occasion", "", "story", story, "message", "", "style", "自动推荐", "title", "照片创作")), "id");
        String owner = owner(work);
        jdbc.update("INSERT INTO model_usage_reservation(kind,work_id,request_key,owner_id,usage_day,created_at) VALUES('LYRIC_GRANT',?, '00000000-0000-0000-0000-000000000000',?,CURRENT_DATE,CURRENT_TIMESTAMP)", work, owner);
        jdbc.update("INSERT INTO model_usage_reservation(kind,work_id,request_key,owner_id,usage_day,created_at) VALUES('LYRIC_REDEEM',?,?,?,CURRENT_DATE,CURRENT_TIMESTAMP)", work, UUID.randomUUID().toString(), owner);
        credits.credit(owner, 20, "photo-test-fund-" + owner);
        return work;
    }

    private String owner(String work) {
        return jdbc.queryForObject("SELECT owner_id FROM music_work WHERE id=?", String.class, work);
    }

    private byte[] photo(Color color) throws Exception {
        var image=new BufferedImage(1800,900,BufferedImage.TYPE_INT_RGB);
        var graphics=image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0,0,image.getWidth(),image.getHeight());
        graphics.dispose();
        var bytes=new ByteArrayOutputStream();
        ImageIO.write(image,"png",bytes);
        return bytes.toByteArray();
    }

    private byte[] withTextChunk(byte[] png,int size) {
        // A valid ancillary chunk grows the upload without changing the decoded pixels.
        int endChunk=png.length-12;
        byte[] text=new byte[size-png.length-12];
        Arrays.fill(text,(byte)'a');
        text[1]=0;
        var padded=ByteBuffer.allocate(size);
        padded.put(png,0,endChunk).putInt(text.length).putInt(0x74455874).put(text);
        var checksum=new CRC32();
        checksum.update(padded.array(),endChunk+4,4+text.length);
        padded.putInt((int)checksum.getValue()).put(png,endChunk,12);
        return padded.array();
    }

    private record Session(HttpClient client,String csrf){}
    private Session session() throws Exception {
        var client=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
        String csrf=field(call(new Session(client,""),"GET","/api/public/csrf",null),"token");
        var session=new Session(client,csrf);
        assertEquals(200,call(session,"POST","/api/public/session",Map.of()).statusCode());
        return session;
    }
    private String field(HttpResponse<String> response,String name){
        assertEquals(200,response.statusCode(),response.body());
        var value=JSON.readTree(response.body()).path(name).asText();
        assertFalse(value.isBlank(),name);
        return value;
    }
    private HttpResponse<String> call(Session session,String method,String path,Object body) throws Exception {
        var request=request(session,path);
        if(body!=null)request.header("Content-Type","application/json");
        return CommercialTestClient.send(session.client(),request.method(method,body==null?HttpRequest.BodyPublishers.noBody()
            :HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build());
    }
    private HttpResponse<String> upload(Session session,String root,String key,byte[] photo) throws Exception {
        return uploadParts(session,root,key,"photo",photo);
    }
    @Test void customPhotoLanguageReachesWriterAndIsPersisted() throws Exception {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V57__extended_lyric_languages.sql"))
            .execute(jdbc.getDataSource());
        var session = session();
        String work = field(call(session, "POST", "/api/app/works", Map.of(
            "recipient", "", "occasion", "", "story", "法语照片", "message", "", "style", "自动推荐", "title", "照片创作")), "id");
        String root = "/api/app/works/" + work;
        String key = UUID.randomUUID().toString();
        var image = photo(Color.BLUE);
        assertEquals(400, uploadInLanguage(session, root, key, "photo", "custom:", image).statusCode());
        var created = uploadInLanguage(session, root, key, "photo", "custom:français canadien", image);
        assertEquals("custom:français canadien", field(created, "language"));
        assertEquals("custom:français canadien",
            field(call(session, "GET", root + "/lyrics/" + field(created, "id"), null), "language"));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void cantonesePhotoRejectsWrittenChineseAndUsesTheColloquialFallbackWhenAvailable(boolean fallbackMatches) throws Exception {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("db/migration/V57__extended_lyric_languages.sql"))
            .execute(jdbc.getDataSource());
        var session = session();
        String work = createPaidWork(session, fallbackMatches ? "粤语照片合格" : "粤语照片不合格");
        String root = "/api/app/works/" + work;
        String key = UUID.randomUUID().toString();
        long balanceBefore = credits.balance(owner(work));
        int fallbackBefore = qwenPhotoCalls.get();

        var response = uploadInLanguage(session, root, key, "photo", "custom:粤语", photo(Color.BLUE));
        assertEquals(fallbackBefore + 1, qwenPhotoCalls.get());
        if (fallbackMatches) {
            assertEquals("QWEN", field(response, "source"));
            assertEquals("custom:粤语", field(response, "language"));
            assertTrue(field(response, "lyrics").contains("我啲腳印留咗喺沙灘"));
            assertEquals(balanceBefore - 5, credits.balance(owner(work)));
        } else {
            assertTrue(response.statusCode() >= 400);
            assertEquals("LYRICS_LANGUAGE_MISMATCH", JSON.readTree(response.body()).path("code").asText());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM lyric_revision WHERE work_id=?", Integer.class, work));
            assertEquals(balanceBefore, credits.balance(owner(work)));
        }
    }

    private HttpResponse<String> uploadParts(Session session,String root,String key,String field,byte[]... photos) throws Exception {
        return uploadInLanguage(session, root, key, field, "zh-CN", photos);
    }

    private HttpResponse<String> uploadInLanguage(Session session,String root,String key,String field,String language,byte[]... photos) throws Exception {
        return uploadWithTemplate(session, root, key, field, language, Map.of(), photos);
    }

    private HttpResponse<String> uploadWithTemplate(Session session, String root, String key, String field, String language,
            Map<String, List<String>> template, byte[]... photos) throws Exception {
        String boundary="PhotoIntegrationBoundary";
        var prefix=new StringBuilder();
        var fields = new java.util.HashMap<>(template);
        fields.put("workVersion", List.of("0"));
        fields.put("requestKey", List.of(key));
        fields.put("language", List.of(language));
        fields.forEach((name, values) -> values.forEach(value ->
            prefix.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"").append(name)
                .append("\"\r\n\r\n").append(value).append("\r\n")));
        var body=new ArrayList<HttpRequest.BodyPublisher>();
        body.add(HttpRequest.BodyPublishers.ofString(prefix.toString()));
        for(byte[] photo : photos) {
            body.add(HttpRequest.BodyPublishers.ofString("--"+boundary+"\r\nContent-Disposition: form-data; name=\""+field
                +"\"; filename=\"photo.png\"\r\nContent-Type: image/png\r\n\r\n"));
            body.add(HttpRequest.BodyPublishers.ofByteArray(photo));
            body.add(HttpRequest.BodyPublishers.ofString("\r\n"));
        }
        body.add(HttpRequest.BodyPublishers.ofString("--"+boundary+"--\r\n"));
        return CommercialTestClient.send(session.client(),request(session,root+"/lyrics/generate-photo")
            .header("Content-Type","multipart/form-data; boundary="+boundary)
            .POST(HttpRequest.BodyPublishers.concat(body.toArray(HttpRequest.BodyPublisher[]::new)))
            .build());
    }
    private HttpRequest.Builder request(Session session,String path){
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("X-XSRF-TOKEN",session.csrf());
    }
}
