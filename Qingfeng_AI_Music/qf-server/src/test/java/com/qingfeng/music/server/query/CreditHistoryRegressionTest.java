package com.qingfeng.music.server.query;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.lyrics.playback.PlaybackLyricsRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Isolated fixtures: never connect these writes to the daily/production data source. */
class CreditHistoryRegressionTest {
    JdbcTemplate db; CreditsLedger ledger; CreditHistoryQuery query;
    final String owner=UUID.randomUUID().toString(),work=UUID.randomUUID().toString();
    final Instant now=Instant.now(),from=now.minusSeconds(86400*30L),to=now.plusSeconds(60);
    @BeforeEach void setup(){
        db=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:history_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa",""));
        for(String ddl:List.of(
            "CREATE TABLE credit_ledger(entry_type VARCHAR(16),reference_id VARCHAR(160),owner_id VARCHAR(36),amount BIGINT,created_at TIMESTAMP(6),PRIMARY KEY(entry_type,reference_id))",
            "CREATE TABLE music_work(id VARCHAR(36),owner_id VARCHAR(36),title VARCHAR(100),deleted_at TIMESTAMP)",
            "CREATE TABLE lyrics_composition_request(work_id VARCHAR(36),request_key VARCHAR(36),status VARCHAR(32))",
            "CREATE TABLE generation_task(work_id VARCHAR(36),request_key VARCHAR(36),status VARCHAR(32),last_error_code VARCHAR(80))",
            "CREATE TABLE rewrite_consumption(creator_id VARCHAR(36),request_key VARCHAR(36),status VARCHAR(32))",
            "CREATE TABLE cover_edit_task(work_id VARCHAR(36),request_key VARCHAR(36),status VARCHAR(32))",
            "CREATE TABLE media_lyrics_timeline(work_id VARCHAR(36),asset_id VARCHAR(36),request_key VARCHAR(36),state VARCHAR(32))",
            "CREATE TABLE avatar_generation_task(id VARCHAR(36),creator_id VARCHAR(36),status VARCHAR(32))",
            "CREATE TABLE agent_request_admission(id VARCHAR(64),creator_id VARCHAR(36),state VARCHAR(32))",
            "CREATE TABLE music_video_project(id VARCHAR(36),creator_id VARCHAR(36),work_id VARCHAR(36),state VARCHAR(32))"
        ))db.execute(ddl);
        db.update("INSERT INTO music_work VALUES(?,?,?,NULL)",work,owner,"我的歌曲");
        ledger=mock(CreditsLedger.class);when(ledger.balance(owner)).thenReturn(123L);
        query=new CreditHistoryQuery(db,ledger);
    }
    void entry(String type,String reference,long amount,Instant at){db.update("INSERT INTO credit_ledger VALUES(?,?,?,?,?)",type,reference,owner,amount,Timestamp.from(at));}
    CreditHistoryQuery.Page read(String scope){return query.list(owner,from,to,scope,"ALL","ALL",0);}
    @Test void allActivityIncludesRecentRefundWhenItsDebitIsOutsideTheRange(){
        String ref="music:"+work+":"+UUID.randomUUID();
        entry("DEBIT",ref,-5,from.minusSeconds(1));entry("REFUND",ref,5,now);
        var all=read("ALL");assertEquals(1,all.total());assertEquals("REFUND",all.items().get(0).kind());
        assertEquals(5,all.items().get(0).amount());assertEquals(5,all.summary().returned());assertEquals(-5,all.summary().spent());
        assertEquals(0,read("CONSUMPTION").total());
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM credit_ledger",Integer.class));
        verify(ledger,times(2)).balance(owner);verifyNoMoreInteractions(ledger);
    }
    @Test void journalSeparatesBothEventsWithoutDoubleCountingAndConsumptionCombinesThem(){
        String ref="cover:"+work+":"+UUID.randomUUID();entry("DEBIT",ref,-8,now.minusSeconds(5));entry("REFUND",ref,8,now);
        var all=read("ALL");assertEquals(2,all.total());assertEquals(8,all.summary().charged());assertEquals(8,all.summary().returned());
        assertEquals(0,all.items().stream().mapToLong(CreditHistoryQuery.Entry::amount).sum());assertEquals(0,all.summary().spent());
        var spending=read("CONSUMPTION");assertEquals(1,spending.total());assertEquals(0,spending.items().get(0).amount());
        assertEquals(8,spending.items().get(0).returned());
    }
    @Test void annualAllocationsExposeAvailabilityAndNeverClaimAllTwelveAreAvailable(){
        db.execute("CREATE TABLE p0_credit_batch(reference VARCHAR(160),owner_id VARCHAR(36),source_type VARCHAR(24),membership_period_ref VARCHAR(160),status VARCHAR(16),held BIGINT,available_from TIMESTAMP(6),available_until TIMESTAMP(6))");
        db.execute("CREATE TABLE membership_period(invoice_ref VARCHAR(160),owner_id VARCHAR(36),starts_at TIMESTAMP(6),ends_at TIMESTAMP(6))");
        db.update("INSERT INTO membership_period VALUES('invoice',?,?,?)",owner,Timestamp.from(now.minusSeconds(86400)),Timestamp.from(now.plusSeconds(86400*370L)));
        for(int month=0;month<12;month++){
            String ref="member:invoice:invoice:"+month;entry("CREDIT",ref,100,now);
            db.update("INSERT INTO p0_credit_batch VALUES(?,?,'MONTHLY','invoice','TIMED',0,?,?)",ref,owner,
                Timestamp.from(now.minusSeconds(86400).plusSeconds(month*86400*30L)),Timestamp.from(now.minusSeconds(86400).plusSeconds((month+1)*86400*30L)));
        }
        var all=read("ALL");assertEquals(12,all.total());assertEquals(123,all.balance());
        assertEquals(11,all.items().stream().filter(e->e.status().equals("SCHEDULED")).count());
        assertEquals(1,all.items().stream().filter(e->e.status().equals("ACTIVE")).count());
        assertTrue(all.items().stream().allMatch(e->e.availableFrom()!=null&&e.availableUntil()!=null));
        assertEquals(11,query.list(owner,from,to,"ALL","MEMBERSHIP","SCHEDULED",0).total());
        db.update("UPDATE p0_credit_batch SET available_until=? WHERE reference=?",Timestamp.from(now.minusSeconds(1)),"member:invoice:invoice:0");
        assertEquals(1,query.list(owner,from,to,"ALL","MEMBERSHIP","EXPIRED",0).total());
        db.update("UPDATE p0_credit_batch SET status='UNFUNDED' WHERE reference=?","member:invoice:invoice:0");
        assertEquals(1,query.list(owner,from,to,"ALL","MEMBERSHIP","UNAVAILABLE",0).total());
    }
    @Test void completedCoverAvatarVideoAssistantAndTimingLinkToOwnedTasks(){
        String key=UUID.randomUUID().toString(),avatar=UUID.randomUUID().toString(),video=UUID.randomUUID().toString(),asset=UUID.randomUUID().toString();
        db.update("INSERT INTO cover_edit_task VALUES(?,?,'SUCCEEDED')",work,key);
        db.update("INSERT INTO avatar_generation_task VALUES(?,?,'SUCCEEDED')",avatar,owner);
        db.update("INSERT INTO music_video_project VALUES(?,?,?,'READY')",video,owner,work);
        db.update("INSERT INTO agent_request_admission VALUES('chat',?,'DONE')",owner);
        db.update("INSERT INTO media_lyrics_timeline VALUES(?,?,?,'READY')",work,asset,key);
        for(String ref:List.of("cover:"+work+":"+key,"avatar:"+avatar,"music-video:"+video,"agent-chat:chat",
            "timing:"+work+":"+PlaybackLyricsRepository.reservationKey(asset,key)))entry("DEBIT",ref,-1,now);
        var all=query.list(owner,from,to,"CONSUMPTION","ALL","COMPLETED",0);
        assertEquals(5,all.total());assertEquals(5,all.summary().spent());
        assertTrue(all.items().stream().filter(e->Set.of("COVER","VIDEO","TIMING").contains(e.kind())).allMatch(e->work.equals(e.workId())));
        db.update("UPDATE music_video_project SET state='ASSEMBLY_FAILED'");
        assertEquals(1,query.list(owner,from,to,"CONSUMPTION","VIDEO","ACTION_REQUIRED",0).total());
        assertEquals(0,query.list(owner,from,to,"CONSUMPTION","VIDEO","REFUND_PENDING",0).total());
        db.update("UPDATE music_video_project SET creator_id=?",UUID.randomUUID().toString());
        var hidden=query.list(owner,from,to,"CONSUMPTION","VIDEO","ALL",0).items().get(0);
        assertNull(hidden.workId());assertEquals("RECORDED",hidden.status());
    }
    @Test void membershipHistoryWorksBeforeV84AndRespectsHeldCredits(){
        db.execute("CREATE TABLE p0_credit_batch(reference VARCHAR(160),owner_id VARCHAR(36),source_type VARCHAR(24),membership_period_ref VARCHAR(160),status VARCHAR(16),held BIGINT)");
        db.execute("CREATE TABLE membership_period(invoice_ref VARCHAR(160),owner_id VARCHAR(36),starts_at TIMESTAMP(6),ends_at TIMESTAMP(6))");
        db.update("INSERT INTO membership_period VALUES('legacy',?,?,?)",owner,Timestamp.from(now.minusSeconds(60)),Timestamp.from(now.plusSeconds(86400)));
        entry("CREDIT","member:legacy",100,now);
        db.update("INSERT INTO p0_credit_batch VALUES('member:legacy',?,'MONTHLY','legacy','ACTIVE',0)",owner);
        var active=read("ALL").items().get(0);assertEquals("ACTIVE",active.status());assertNotNull(active.availableUntil());
        db.update("UPDATE p0_credit_batch SET held=50");assertEquals("UNAVAILABLE",read("ALL").items().get(0).status());
        assertEquals(123,read("ALL").balance());
    }
    @Test void cursorPagesSurviveNewChargesAndTimestampTiesAndRejectAnotherOwnersCursor(){
        for(int i=0;i<32;i++)entry("DEBIT","unknown:"+String.format("%02d",i),-1,now.minusSeconds(10));
        var first=read("CONSUMPTION");assertNotNull(first.nextCursor());
        entry("DEBIT","unknown:new",-1,now);
        var next=query.list(owner,from,to,"CONSUMPTION","ALL","ALL",1,first.nextCursor());
        var ids=new HashSet<String>();first.items().forEach(e->assertTrue(ids.add(e.id())));next.items().forEach(e->assertTrue(ids.add(e.id())));
        assertEquals(32,ids.size());assertEquals(12,next.items().size());assertNull(next.nextCursor());
        assertThrows(RuntimeException.class,()->query.list(UUID.randomUUID().toString(),from,to,"CONSUMPTION","ALL","ALL",1,first.nextCursor()));
        assertThrows(RuntimeException.class,()->query.list(owner,from,to,"CONSUMPTION","ALL","ALL",1,"invalid"));
        assertThrows(RuntimeException.class,()->query.list(owner,from,to,"CONSUMPTION","ALL","ALL",1));
    }
}
