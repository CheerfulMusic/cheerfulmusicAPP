package com.qingfeng.music.server.summit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.work.api.WorkApi;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class SummitParticipationTest {
    private static final String KEY = "fixture-summit-key-for-one-venue-qr-image";
    private static final Instant START = Instant.parse("2026-12-09T14:00:00Z");
    private static final Instant END = START.plusSeconds(3600);
    private final JdbcTemplate db;
    private final ArtistProfileService profiles = mock(ArtistProfileService.class);
    private final WorkApi works = mock(WorkApi.class);
    private final EventClock clock = new EventClock();
    private final SummitParticipation summit;

    SummitParticipationTest() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:summit-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__creator_and_work.sql"),
                new ClassPathResource("db/migration/V62__summit_check_in.sql")).execute(source);
        db = new JdbcTemplate(source);
        db.update("INSERT INTO creator VALUES ('guest',CURRENT_TIMESTAMP),('registered',CURRENT_TIMESTAMP),('other',CURRENT_TIMESTAMP)");
        when(profiles.hasAccount("registered")).thenReturn(true);
        when(profiles.hasAccount("other")).thenReturn(true);
        summit = new SummitParticipation(db, profiles, works, KEY, START, END, clock);
    }

    @Test
    void scanCanBeClaimedOnlyOnceAndOnlyAfterAccountLoginEvenIfTheWindowCloses() {
        assertFalse(summit.status("registered", null).qualified());
        assertFailure("SUMMIT_INVALID_QR", () -> summit.scan(KEY + "-invalid"));
        String ticket = summit.scan(KEY);
        assertTrue(summit.status("guest", ticket).awaitingLogin());
        assertFalse(summit.status("guest", ticket).signedIn());
        assertFailure("SUMMIT_LOGIN_REQUIRED", () -> summit.checkIn("guest", ticket));

        clock.now = END;
        assertFailure("SUMMIT_CLOSED", () -> summit.scan(KEY));
        assertTrue(summit.status("registered", ticket).signedIn());
        assertTrue(summit.checkIn("registered", ticket).qualified());
        assertTrue(summit.checkIn("registered", ticket).qualified());
        assertFalse(summit.status("other", ticket).awaitingLogin());
        assertFailure("SUMMIT_SCAN_EXPIRED", () -> summit.checkIn("other", ticket));
        assertFailure("SUMMIT_CLOSED", () -> summit.startWork("registered", UUID.randomUUID().toString(), true));
    }

    @Test
    void aPreviousWindowDoesNotQualifyTheSameAccountOrCarryOverItsScan() {
        var rehearsal = new SummitParticipation(db, profiles, works, KEY, START.minusSeconds(3600), START, clock);
        clock.now = START.minusSeconds(1);
        rehearsal.checkIn("registered", rehearsal.scan(KEY));
        String oldTicket = rehearsal.scan(KEY);
        clock.now = START;
        assertFalse(summit.status("registered", oldTicket).qualified());
        assertFalse(summit.status("registered", oldTicket).awaitingLogin());
        assertFailure("SUMMIT_CHECK_IN_REQUIRED", () -> summit.startWork("registered", UUID.randomUUID().toString(), true));
        assertFailure("SUMMIT_SCAN_EXPIRED", () -> summit.checkIn("registered", oldTicket));
        assertTrue(summit.checkIn("registered", summit.scan(KEY)).qualified());
        assertEquals(Timestamp.from(START), db.queryForObject(
                "SELECT checked_in_at FROM summit_participant WHERE creator_id='registered'", Timestamp.class));
    }

    @Test
    void startWorkRequiresACheckInAndKeepsItsOriginAfterClosing() {
        String ticket = summit.scan(KEY);
        String expired = summit.scan(KEY);
        String key = UUID.randomUUID().toString();
        assertFailure("SUMMIT_CHECK_IN_REQUIRED", () -> summit.startWork("registered", key, true));
        summit.checkIn("registered", ticket);
        clock.now = END.plus(SummitParticipation.LOGIN_WINDOW);
        assertFailure("SUMMIT_SCAN_EXPIRED", () -> summit.checkIn("other", expired));
        clock.now = START.plusSeconds(60);
        db.update("""
                INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
                VALUES ('existing','registered','','纽约 AI 峰会','','','','',0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        assertFailure("SUMMIT_WORK_ALREADY_EXISTS", () -> summit.startWork("registered", "existing", true));

        var work = new WorkApi.Work(key, "", "纽约 AI 峰会", "", "", "", "", 0, START, START, "AUTO", null);
        when(works.create(eq("registered"), any(WorkApi.Draft.class), eq(key))).thenAnswer(call -> {
            assertEquals("纽约 AI 峰会", call.getArgument(1, WorkApi.Draft.class).occasion());
            db.update("""
                    INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
                    VALUES (?,'registered','','纽约 AI 峰会','','','','',0,?,?)
                    """, key, Timestamp.from(START), Timestamp.from(START));
            return work;
        });
        when(works.get("registered", key)).thenReturn(work);
        assertEquals(work, summit.startWork("registered", key, true));
        clock.now = END.plusSeconds(3600);
        assertEquals(work, summit.startWork("registered", key, true));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM summit_work", Integer.class));
        verify(works, times(1)).create(eq("registered"), any(WorkApi.Draft.class), eq(key));
    }

    private static void assertFailure(String code, org.junit.jupiter.api.function.Executable operation) {
        assertEquals(code, assertThrows(DomainException.class, operation).code());
    }

    private static final class EventClock extends Clock {
        Instant now = END.minusSeconds(1);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
