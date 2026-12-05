package com.qingfeng.music.server.operations;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.generation.application.ExecutionRepository;
import com.qingfeng.music.generation.application.GenerationWorker;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.media.application.MediaService;
import java.io.ByteArrayInputStream;
import java.time.*;
import java.net.*;
import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:h2:mem:receipt_review_http;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "server.address=127.0.0.1","qingfeng.operations.enabled=true","qingfeng.operations.employee-login.enabled=true",
    "spring.sql.init.schema-locations=classpath:db/test/audio_version_annotations.sql,classpath:db/operations/V1__editorial.sql,classpath:db/operations/V7__employee_rbac.sql,classpath:db/operations/V8__employee_passwords.sql"
}) @ActiveProfiles("test")
class MusicReceiptReviewHttpTest {
    @Autowired JdbcTemplate db; @Autowired StaffPasswords passwords; @Autowired IdentityApi identity;
    @Autowired WorkApi works; @Autowired LyricsApi lyrics;
    @Autowired ExecutionRepository repository; @Autowired MediaService media;
    @Value("${local.server.port}") int port;
    final ObjectMapper json=new ObjectMapper();
    final HttpClient browser=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
    final String path="/api/admin/music-receipts";
    HttpResponse<String> send(String path,String body,String csrf) throws Exception {
        var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path));
        if(body==null)req.GET();else {
            req.header("Content-Type",path.equals(StaffPasswords.PATH)?"application/x-www-form-urlencoded":"application/json");
            if(csrf!=null)req.header("X-CSRF-TOKEN",csrf);
            req.POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return browser.send(req.build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void onlySystemAdministratorCanRecheckAnUnchangedOriginalReceiptOnce() throws Exception {
        var owner=identity.create().creatorId(); var work=works.create(owner,new WorkApi.Draft("朋友","毕业","故事","祝福","民谣","歌曲"));
        var revision=lyrics.save(owner,work.id(),0,"离线曲目","[副歌]一起向前");
        String task=UUID.randomUUID().toString(), staff=UUID.randomUUID().toString(), receipt="original-"+task;
        db.update("INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,provider,status,created_at,updated_at,provider_task_id,last_error_code) "
                +"VALUES (?,?,?,0,?,'fixture','fixture','test','offline','SUBMISSION_UNKNOWN',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),?,'PROVIDER_DELAYED')",
                task,work.id(),revision.id(),UUID.randomUUID().toString(),receipt);
        assertEquals(401,send(path,null,null).statusCode());
        db.update("INSERT INTO ops_staff(id,identity_key,display_name) VALUES(?,?,?)",staff,StaffPasswords.identity(staff),"复核值班员");
        db.update("INSERT INTO ops_staff_password(staff_id,username,password_hash) VALUES(?,?,?)",staff,"receipt.staff",passwords.hash("FixturePassword_123"));
        db.update("INSERT INTO ops_access_employee(staff_id) VALUES(?)",staff);
        var challenge=java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(send(StaffPasswords.PATH,null,null).body());
        assertTrue(challenge.find()); assertEquals(302,send(StaffPasswords.PATH,"username=receipt.staff&password=FixturePassword_123&_csrf="+URLEncoder.encode(challenge.group(1),java.nio.charset.StandardCharsets.UTF_8),null).statusCode());
        assertEquals(403,send(path,null,null).statusCode());
        db.update("INSERT INTO ops_access_employee_role(staff_id,role_id) VALUES(?,'administrator')",staff);
        String csrf=json.readTree(send("/api/admin/session",null,null).body()).path("csrfToken").asString();
        var listed=send(path,null,null); assertEquals(200,listed.statusCode(),listed.body());
        var row=json.readTree(listed.body()).get(0); assertEquals(receipt,row.path("providerTaskId").asString());
        assertEquals(0,json.readTree(send(path+"?after="+task,null,null).body()).size());
        var command=new HashMap<>(Map.of("requestId",UUID.randomUUID().toString(),"providerTaskId",receipt,"updatedAt",row.path("updatedAt").asString()));
        String url=path+"/"+task+"/query", body=json.writeValueAsString(command);
        assertEquals(403,send(url,body,null).statusCode());
        command.put("providerTaskId",receipt.toUpperCase(java.util.Locale.ROOT));assertEquals(409,send(url,json.writeValueAsString(command),csrf).statusCode());
        command.put("providerTaskId",receipt); command.put("updatedAt","2000-01-01T00:00:00Z");assertEquals(409,send(url,json.writeValueAsString(command),csrf).statusCode());
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var one=pool.submit(()->send(url,body,csrf)); var two=pool.submit(()->send(url,body,csrf));
            var results=new HashSet<String>();
            for(var pending:List.of(one,two)) {
                var response=pending.get(20,java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(200,response.statusCode(),response.body()); results.add(json.readTree(response.body()).path("result").asString());
            }
            assertEquals(Set.of("REQUESTED","ALREADY_REQUESTED"),results);
        } finally { pool.shutdownNow(); }
        assertEquals("ALREADY_REQUESTED",json.readTree(send(url,body,csrf).body()).path("result").asString());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM generation_attempt WHERE task_id=? AND phase='MANUAL_QUERY'",Integer.class,task));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM ops_access_audit WHERE actor_id=? AND target_id=? AND action='REQUEST_QUERY'",Integer.class,staff,task));
        assertEquals(receipt,db.queryForObject("SELECT provider_task_id FROM generation_task WHERE id=? AND last_error_code='MANUAL_QUERY_REQUESTED'",String.class,task));
        var checks=new java.util.concurrent.atomic.AtomicInteger();
        var provider=new MusicProvider() {
            public String name(){return "offline";}
            public boolean isConfigured(){return true;}
            public Submission submit(Request input,String key){throw new AssertionError("Second generation");}
            public Result query(String id){assertEquals(receipt,id);checks.incrementAndGet();return new Result(id,GenerationStatus.SAVING,"https://audio.test/receipt.wav");}
        };
        byte[] wav=Base64.getDecoder().decode("UklGRigAAABXQVZFZm10IBAAAAABAAEAQB8AAIA+AAACABAAZGF0YQQAAAAAAAAA");
        try(var worker=new GenerationWorker(repository,provider,urlToRead->new ByteArrayInputStream(wav),media,
                Clock.offset(Clock.systemUTC(),Duration.ofSeconds(2)),Duration.ofMinutes(2),2)) {
            assertTrue(worker.runOnce(ExecutionRepository.Phase.QUERY)); assertTrue(worker.runOnce(ExecutionRepository.Phase.ARCHIVE));
            assertFalse(worker.runOnce(ExecutionRepository.Phase.QUERY)); assertEquals(1,checks.get());
        }
        var asset=media.list(owner,work.id()).get(0);
        try(var stream=media.open(owner,work.id(),asset.id()).source().open()){assertArrayEquals(wav,stream.readAllBytes());}
        assertEquals("ALREADY_REQUESTED",json.readTree(send(url,body,csrf).body()).path("result").asString());
        db.update("DELETE FROM ops_access_employee_role WHERE staff_id=?",staff);assertEquals(403,send(url,body,csrf).statusCode());
    }
}
