package com.qingfeng.music.server;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.server.query.CreditHistoryQuery;
import java.net.URI;
import java.net.http.*;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:h2:mem:credit_history;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "qingfeng.invite-gate.enabled=false"})
class CreditHistoryIntegrationTest {
 @Autowired IdentityApi identity; @Autowired WorkApi works; @Autowired CreditsLedger credits;
 @Autowired CreditHistoryQuery history; @Autowired JdbcTemplate db;
 @Value("${local.server.port}") int port;
 final Instant from=Instant.now().minusSeconds(172800),to=Instant.now().plusSeconds(172800);
 CreditHistoryQuery.Page read(String owner){return history.list(owner,from,to,"CONSUMPTION","ALL","ALL",0);}
 String work(String owner){return works.create(owner,new WorkApi.Draft("","","story","","pop","海边来信")).id();}
 String debit(String owner,String work,String state,long amount){
  String key=UUID.randomUUID().toString(),ref="lyrics:"+work+":"+key;
  credits.debit(owner,amount,ref);
  db.update("INSERT INTO lyrics_composition_request(work_id,request_key,status,created_at) VALUES(?,?,?,CURRENT_TIMESTAMP)",work,key,state);
  return ref;
 }
 @Test void showsOneChargeWithItsRealRefundAndNeverChangesTheLedger() {
  var owner=identity.create().creatorId();var work=work(owner);credits.credit(owner,100,"fund:"+owner);
  String ref=debit(owner,work,"FAILED",5);
  var pending=read(owner);assertEquals("REFUND_PENDING",pending.items().get(0).status());
  assertEquals(0,pending.summary().returned());assertEquals(95,pending.balance());
  credits.refund(owner,ref);credits.refund(owner,ref);
  long count=db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE owner_id=?",Long.class,owner);
  var page=read(owner);assertEquals(1,page.total());var entry=page.items().get(0);
  assertEquals("REFUNDED",entry.status());assertEquals(0,entry.amount());assertEquals(5,entry.charged());assertEquals(5,entry.returned());
  assertEquals("海边来信",entry.workTitle());assertEquals(work,entry.workId());assertNotNull(entry.returnedAt());
  assertEquals(100,page.balance());assertEquals(0,page.summary().spent());
  assertEquals(count,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE owner_id=?",Long.class,owner));
 }
 @Test void scopesEveryJoinAndHttpRequestToTheSessionOwner() throws Exception {
  var a=identity.create();var b=identity.create();String wa=work(a.creatorId()),wb=work(b.creatorId());
  credits.credit(a.creatorId(),100,"fund:"+wa);credits.credit(b.creatorId(),100,"fund:"+wb);
  debit(a.creatorId(),wa,"SUCCEEDED",7);debit(b.creatorId(),wb,"PENDING",13);
  // A reference containing another user's work ID must never reveal their title or status.
  credits.debit(a.creatorId(),3,"lyrics:"+wb+":"+UUID.randomUUID());
  var own=read(a.creatorId());assertEquals(2,own.total());assertEquals(10,own.summary().spent());
  assertTrue(own.items().stream().filter(e->e.charged()==3).allMatch(e->e.workId()==null&&e.workTitle()==null&&"RECORDED".equals(e.status())));
  String path="/api/app/credits/history?from="+from+"&to="+to+"&owner="+b.creatorId();
  var reply=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path))
    .header("Cookie","QF_SESSION="+a.token()).GET().build(),HttpResponse.BodyHandlers.ofString());
  assertEquals(200,reply.statusCode(),reply.body());var json=new ObjectMapper().readTree(reply.body());
  assertEquals(2,json.path("total").asInt());assertFalse(reply.body().contains(b.creatorId()));assertFalse(reply.body().contains("reference_id"));
 }
 @Test void paginatesStablyFiltersAndKeepsDeletedWorkHistory() {
  String owner=identity.create().creatorId(),work=work(owner);credits.credit(owner,200,"gift:"+owner);
  for(int i=0;i<23;i++)credits.debit(owner,1,"unknown:"+UUID.randomUUID());
  debit(owner,work,"SUCCEEDED",5);
  var first=read(owner);var next=history.list(owner,from,to,"CONSUMPTION","ALL","ALL",1,first.nextCursor());
  assertEquals(24,first.total());assertEquals(20,first.items().size());assertEquals(4,next.items().size());
  assertTrue(first.items().stream().noneMatch(e->next.items().stream().anyMatch(n->n.id().equals(e.id()))));
  assertEquals(28,first.summary().charged());
  db.update("UPDATE music_work SET deleted_at=CURRENT_TIMESTAMP WHERE id=?",work);
  var deleted=history.list(owner,from,to,"CONSUMPTION","LYRICS","COMPLETED",0).items().get(0);
  assertTrue(deleted.workDeleted());assertNull(deleted.workId());assertNull(deleted.workTitle());
  assertEquals(25,history.list(owner,from,to,"ALL","ALL","ALL",0).total());
 }
 @Test void usesOriginalChargeDateForRefundsAndRejectsInvalidFilters() {
  String owner=identity.create().creatorId(),work=work(owner);credits.credit(owner,100,"gift:"+owner);String ref=debit(owner,work,"FAILED",5);credits.refund(owner,ref);
  db.update("UPDATE credit_ledger SET created_at=? WHERE entry_type='REFUND' AND reference_id=?",Timestamp.from(to.plusSeconds(1)),ref);
  assertEquals(5,read(owner).summary().returned());
  assertThrows(RuntimeException.class,()->history.list(owner,to,from,"ALL","ALL","ALL",0));
  assertThrows(RuntimeException.class,()->history.list(owner,from,to,"ALL","MUSIC' OR 1=1","ALL",0));
  assertThrows(RuntimeException.class,()->history.list(owner,from,to,"ALL","ALL","ALL",-1));
 }
 @Test void distinguishesKnownIncomeSourcesWithoutTreatingThemAsSpending() {
  String owner=identity.create().creatorId();
  credits.credit(owner,40,"payment:"+UUID.randomUUID());credits.credit(owner,20,"first-login:"+owner);
  credits.credit(owner,30,"member:"+UUID.randomUUID());
  assertEquals(0,read(owner).total());
  assertEquals(1,history.list(owner,from,to,"ALL","TOPUP","ALL",0).total());
  assertEquals(1,history.list(owner,from,to,"ALL","GIFT","ALL",0).total());
  var all=history.list(owner,from,to,"ALL","ALL","ALL",0);
  assertEquals(3,all.total());assertEquals(0,all.summary().spent());assertEquals(90,all.balance());
 }
}
