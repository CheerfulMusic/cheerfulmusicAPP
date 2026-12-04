package com.qingfeng.music.server;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.work.api.WorkApi;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "spring.datasource.url=jdbc:h2:mem:creation_quotes;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.credits.enabled=true","qingfeng.credits.music-cost=5","qingfeng.generation.enabled=true",
        "qingfeng.lyrics.enabled=true","qingfeng.quick.accept-enabled=true","qingfeng.quick.scheduler-enabled=false",
        "qingfeng.invite.enabled=false","spring.flyway.target=44"})
@ActiveProfiles("test") @Import({CreditsIntegrationTest.Offline.class,CreationQuoteIntegrationTest.LyricsFixture.class})
class CreationQuoteIntegrationTest {
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    static class LyricsFixture {
        @org.springframework.context.annotation.Bean @org.springframework.context.annotation.Primary
        QuickCreationIntegrationTest.FakeWriter quoteWriter(){return new QuickCreationIntegrationTest.FakeWriter();}
    }
    @Autowired com.qingfeng.music.creation.QuickCreationService quick;
    @Autowired QuickCreationIntegrationTest.FakeWriter writer;
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired com.qingfeng.music.generation.api.GenerationApi generation;
    @Autowired CreditsLedger ledger;
    @Autowired ObjectMapper json;
    @Autowired org.springframework.core.env.ConfigurableEnvironment environment;
    @Autowired com.qingfeng.music.server.web.app.CreationQuotes quotes;
    final HttpClient http=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
    String csrf,owner,work,revision,key,path;

    @BeforeEach void setup() throws Exception {
        try (var connection=db.getDataSource().getConnection();
             var tables=connection.getMetaData().getTables(connection.getCatalog(),connection.getSchema(),"creation_quote",null)) {
            if (!tables.next()) {
                assertEquals("H2",connection.getMetaData().getDatabaseProductName(),"MySQL must install the migration through Flyway");
                new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource("db/migration/V63__creation_quotes.sql")).execute(db.getDataSource());
            }
        }
        csrf=field(send("/api/public/csrf",null,null),"token");
        owner=field(send("/api/public/session",Map.of(),null),"creatorId");
        ledger.credit(owner,25,"fixture-"+owner);
        work=works.create(owner,new WorkApi.Draft("朋友","生日","故事","祝福","民谣","合成测试")).id();
        revision=lyrics.save(owner,work,0,"歌曲","歌词").id();lyrics.confirm(owner,work,revision);
        key=UUID.randomUUID().toString();
        path="/api/app/works/"+work+"/generations";
    }
    HttpResponse<String> send(String path,Object body,String receipt) throws Exception {
        return send(http,csrf,path,body,receipt);
    }
    HttpResponse<String> send(HttpClient browser,String csrfToken,String path,Object body,String receipt) throws Exception {
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15));
        if (csrfToken!=null) b.header("X-XSRF-TOKEN",csrfToken);
        if (receipt!=null) b.header("X-Creation-Confirmation",receipt);
        if (body!=null) b.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        return browser.send(b.build(),HttpResponse.BodyHandlers.ofString());
    }
    String field(HttpResponse<String> response,String name) {
        assertEquals(200,response.statusCode(),response.body());
        return json.readTree(response.body()).get(name).asString();
    }
    Map<String,Object> request(boolean publish){return Map.of("revisionId",revision,"requestKey",key,"publishToDiscover",publish);}
    String quote(Map<String,Object> body) throws Exception {
        var response=send(path,body,null);assertEquals(428,response.statusCode(),response.body());
        var payload=json.readTree(response.body());assertEquals("CREATION_QUOTE_REQUIRED",payload.get("code").asString());
        assertEquals(5,payload.get("quote").get("total").asInt());return payload.get("quote").get("id").asString();
    }
    int tasks(){return db.queryForObject("SELECT COUNT(*) FROM generation_task WHERE work_id=?",Integer.class,work);}
    @Test void ownerCanRetryArchiveOnceWithoutAnotherQuoteOrCharge() throws Exception {
        var body = request(false);
        String receipt = quote(body);
        String task = field(send(path, body, receipt), "id");
        assertEquals(1, db.update("""
                UPDATE generation_task SET status='FAILED', last_error_code='AUDIO_ARCHIVE_FAILED',
                  archive_attempts=5, provider_task_id=?, audio_url=? WHERE id=?
                """, "fixture-" + task, "https://audio.invalid/synthetic.wav", task));
        String retry = path + "/" + task + "/retry-archive";
        var visitor = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String visitorCsrf = field(send(visitor, null, "/api/public/csrf", null, null), "token");
        assertEquals(401, send(visitor, visitorCsrf, retry, Map.of(), null).statusCode());
        String other = field(send(visitor, visitorCsrf, "/api/public/session", Map.of(), null), "creatorId");
        assertNotEquals(owner, other);
        var foreign = send(visitor, visitorCsrf, retry, Map.of(), null);
        assertEquals(404, foreign.statusCode(), foreign.body());
        assertEquals("WORK_NOT_FOUND", json.readTree(foreign.body()).get("code").asString());
        assertEquals(403, send(http, null, retry, Map.of(), null).statusCode());
        assertEquals("FAILED", db.queryForObject("SELECT status FROM generation_task WHERE id=?", String.class, task));

        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            Callable<HttpResponse<String>> click = () -> {
                start.await();
                return send(retry, Map.of(), null);
            };
            var first = pool.submit(click);
            var second = pool.submit(click);
            start.countDown();
            var responses = java.util.List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
            assertEquals(java.util.List.of(200, 409), responses.stream().map(HttpResponse::statusCode).sorted().toList());
            assertTrue(responses.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow().body().isEmpty());
        } finally {
            pool.shutdownNow();
        }
        var repeated = send(retry, Map.of(), null);
        assertEquals(409, repeated.statusCode(), repeated.body());
        assertEquals("ARCHIVE_RETRY_CONFLICT", json.readTree(repeated.body()).get("code").asString());
        assertEquals("SAVING", db.queryForObject("SELECT status FROM generation_task WHERE id=?", String.class, task));
        assertEquals(1, tasks());
        assertEquals(20, ledger.balance(owner));
        assertEquals(java.util.List.of(-5), db.queryForList(
                "SELECT amount FROM credit_ledger WHERE owner_id=? AND entry_type='DEBIT'", Integer.class, owner));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM creation_quote_use WHERE quote_id=?", Integer.class, receipt));
    }
    @Test void inquiryAndConcurrentConfirmationProduceOneDebitAndOneTask() throws Exception {
        var body=request(false);String receipt=quote(body);
        assertEquals(receipt,quote(body));assertEquals(25,ledger.balance(owner));assertEquals(0,tasks());
        assertEquals(409,send(path,request(true),receipt).statusCode());assertEquals(0,tasks());
        var pool=Executors.newFixedThreadPool(2);
        try {
            var start=new CountDownLatch(1);
            Callable<String> confirm=()->{start.await();return field(send(path,body,receipt),"id");};
            var one=pool.submit(confirm);var two=pool.submit(confirm);start.countDown();
            assertEquals(one.get(20,TimeUnit.SECONDS),two.get(20,TimeUnit.SECONDS));
        } finally {pool.shutdownNow();}
        assertEquals(1,tasks());assertEquals(20,ledger.balance(owner));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM creation_quote_use WHERE quote_id=?",Integer.class,receipt));
        assertEquals(409,send(path,request(true),receipt).statusCode());
    }
    @Test void quickWorkerUsesConfirmedLineItemsAcrossRequestsAndDoesNotRepurchaseOnRetry() throws Exception {
        String route="/api/app/works/"+work+"/quick-creations";
        var body=Map.of("workVersion",0,"language","zh-CN","requestKey",key);
        var first=send(route,body,null);
        assertEquals(428,first.statusCode(),first.body());
        var quote=json.readTree(first.body()).get("quote");
        assertEquals(0,quote.get("items").get("LYRICS").asInt());
        assertEquals(5,quote.get("items").get("MUSIC").asInt());
        String id=field(send(route,body,quote.get("id").asString()),"id");
        assertEquals(25,ledger.balance(owner));
        writer.failureCode="LYRICS_PROVIDER_CONNECT_FAILED";
        try {assertTrue(quick.runOnce());} finally {writer.failureCode=null;}
        assertEquals("FAILED",quick.get(owner,work,id).status());
        var retryBody=Map.of("requestKey",UUID.randomUUID().toString());
        String retry=route+"/"+id+"/retry";
        var preview=send(retry,retryBody,null);
        assertEquals(428,preview.statusCode(),preview.body());
        String receipt=json.readTree(preview.body()).get("quote").get("id").asString();
        var competing=Map.of("requestKey",UUID.randomUUID().toString());
        var competingQuote=send(retry,competing,null);
        assertEquals(428,competingQuote.statusCode());
        String other=json.readTree(competingQuote.body()).get("quote").get("id").asString();
        assertEquals(id,field(send(retry,retryBody,receipt),"id"));
        assertEquals(id,field(send(retry,retryBody,receipt),"id"));
        assertEquals(409,send(retry,competing,other).statusCode());
        assertTrue(quick.runOnce());
        assertNotNull(quick.get(owner,work,id).taskId());
        assertEquals(20,ledger.balance(owner));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM creation_quote_use WHERE quote_id=?",Integer.class,receipt));
        assertEquals(1,tasks());
    }

    @Test void textLyricsRewritesAndSectionEditingQuoteWithoutReservingOrSubmitting() throws Exception {
        String base="/api/app/works/"+work;
        var probes=Map.of(
            base+"/lyrics/generate/submit", Map.of("workVersion",0,"language","zh-CN","requestKey",UUID.randomUUID()),
            base+"/lyrics/rewrite-line/submit", Map.of("requestId",UUID.randomUUID(),"action","REWRITE","line","合成歌词","language","zh-CN"),
            base+"/lyrics/rewrite-selection/submit",Map.of("requestId",UUID.randomUUID(),"workVersion",0,"lyrics","第一行\\n第二行","keptLines",java.util.List.of(0),"language","zh-CN"),
            "/api/app/inspiration/rewrite/submit",Map.of("requestKey",UUID.randomUUID(),"text","测试灵感","language","zh-CN"),
            base+"/section-edits/submit",Map.of("sourceAssetId",UUID.randomUUID(),"workVersion",0,"requestKey",UUID.randomUUID(),"start",0,"end",2,"textStart",0,"textEnd",1,"replacementLyrics","新"));
        for(var probe:probes.entrySet()) {
            var response=send(probe.getKey(),probe.getValue(),null);
            assertEquals(428,response.statusCode(),probe.getKey()+" "+response.body());
        }
        assertEquals(0,tasks());assertEquals(25,ledger.balance(owner));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM model_usage_reservation WHERE work_id=?",Integer.class,work));
    }

    @Test void conversationalQuickApprovalCanBeResumedByAnIndependentWorker() {
        var action=com.qingfeng.music.server.web.app.CreationQuotes.Action.QUICK;
        var intent=Map.of("conversation","synthetic","language","zh-CN","work",work);
        var offer=quotes.offerForConversation(action,owner,work,key,intent,null);
        assertEquals(5,offer.total());assertEquals(0,tasks());
        var approval=quotes.confirmForConversation(action,owner,work,key,intent,null,offer.id());
        var flow=approval.dispatch(()->quick.start(owner,work,0,key,"zh-CN"));
        assertNull(com.qingfeng.music.credits.CreationSpending.current());
        assertTrue(quick.runOnce());
        assertNotNull(quick.get(owner,work,flow.id()).taskId());
        assertEquals(1,tasks());assertEquals(20,ledger.balance(owner));
        assertEquals(offer.id(),db.queryForObject("SELECT quote_id FROM quick_creation WHERE id=?",String.class,flow.id()));
    }

    @Test void theChargeTransactionAlsoRequiresAuthorityForCustomerRequests() {
        try (var boundary=com.qingfeng.music.credits.CreationSpending.requireApproval()) {
            var failure=assertThrows(com.qingfeng.music.common.exception.DomainException.class,
                    ()->generation.submit(owner,work,revision,key));
            assertEquals("CREATION_QUOTE_REQUIRED",failure.code());
        }
        assertEquals(25,ledger.balance(owner));assertEquals(0,tasks());
    }

    @Test void expiredOrRepricedOffersNeedFreshConsent() throws Exception {
        var body=request(false);String receipt=quote(body);
        db.update("UPDATE creation_quote SET expires_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",receipt);
        assertEquals(409,send(path,body,receipt).statusCode());
        String next=quote(body);assertNotEquals(receipt,next);
        assertEquals(409,send(path,body,receipt).statusCode());
        var sources=environment.getPropertySources();
        sources.addFirst(new org.springframework.core.env.MapPropertySource("reprice-fixture",Map.of("qingfeng.credits.music-cost",7)));
        try {assertEquals(409,send(path,body,next).statusCode());}
        finally {sources.remove("reprice-fixture");}
        assertEquals(25,ledger.balance(owner));assertEquals(0,tasks());
    }
}
