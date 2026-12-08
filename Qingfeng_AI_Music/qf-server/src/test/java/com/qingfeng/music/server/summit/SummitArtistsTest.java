package com.qingfeng.music.server.summit;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class SummitArtistsTest {
    @Test void groupsByAccountAndCountsOnlyPublicManuallyPublishedSummitSongs() {
        var db = database();
        artist(db, "one", true);
        song(db, "first", "one", 1);
        song(db, "second", "one", 2);
        artist(db, "two", true); // Same stage name is still a separate account.
        song(db, "third", "two", 3);
        var page = new SummitArtists(db).list(true, 1);
        assertEquals(2, page.total());
        assertEquals(List.of("public-two", "public-one"), ids(page));
        assertEquals(List.of(1L, 2L), page.artists().stream().map(SummitArtists.Artist::songs).toList());
    }

    @Test void hidesAfterLastWithdrawalAndReappearsWhenPublishedAgain() {
        var db = database();
        artist(db, "owner", true);
        song(db, "first", "owner", 1);
        song(db, "second", "owner", 2);
        var artists = new SummitArtists(db);
        db.update("UPDATE artist_song_release SET discover_published_at=NULL WHERE id='first'");
        assertEquals(1L, artists.list(true, 1).artists().get(0).songs());
        db.update("UPDATE summit_work SET published_asset_id=NULL WHERE work_id='second'");
        assertEquals(0, artists.list(true, 1).total());
        db.update("UPDATE summit_work SET published_asset_id='second' WHERE work_id='second'");
        assertEquals(1, artists.list(true, 1).total());
        db.update("UPDATE artist_profile SET published=FALSE");
        assertEquals(0, artists.list(true, 1).total());
    }

    @Test void excludesDraftsOrdinaryWorksDeletedAudioHiddenReleasesAndAccountsWithoutCheckin() {
        var db = database();
        for (String owner : List.of("draft", "ordinary", "auto", "deleted", "audio", "hidden", "unjoined", "mismatch")) {
            artist(db, owner, true);
            song(db, owner, owner, 1);
        }
        db.update("UPDATE artist_song_release SET discover_published_at=NULL WHERE id='draft'");
        db.update("DELETE FROM summit_work WHERE work_id='ordinary'");
        db.update("UPDATE summit_work SET published_asset_id=NULL WHERE work_id='auto'");
        db.update("UPDATE music_work SET deleted_at=CURRENT_TIMESTAMP WHERE id='deleted'");
        db.update("INSERT INTO media_asset_annotation(asset_id,deleted_at) VALUES ('audio',CURRENT_TIMESTAMP)");
        db.update("UPDATE artist_song_release SET show_on_profile=FALSE WHERE id='hidden'");
        db.update("DELETE FROM summit_participant WHERE creator_id='unjoined'");
        db.update("UPDATE summit_work SET published_asset_id='draft' WHERE work_id='mismatch'");
        assertTrue(new SummitArtists(db).list(true, 1).artists().isEmpty());
    }

    @Test void keepsFirstReleaseOrderWhenPublishingMoreOrWithdrawingAnOlderSong() {
        var db = database();
        artist(db, "old", true);
        song(db, "old-first", "old", 1);
        artist(db, "new", true);
        song(db, "new-first", "new", 2);
        song(db, "old-next", "old", 3);
        var artists = new SummitArtists(db);
        assertEquals(List.of("public-new", "public-old"), ids(artists.list(true, 1)));
        db.update("UPDATE artist_song_release SET discover_published_at=NULL WHERE id='old-first'");
        assertEquals(List.of("public-new", "public-old"), ids(artists.list(true, 1)));
    }

    @Test void boundsPreviewToEightAndPaginates24UniqueAccountsWithStableTies() {
        var db = database();
        for (int i = 1; i <= 49; i++) {
            String id = String.format("%02d", i);
            artist(db, id, true);
            song(db, id, id, 1);
        }
        var artists = new SummitArtists(db);
        assertEquals(8, artists.list(true, 88).artists().size());
        assertEquals(1, artists.list(true, 88).page());
        var first = artists.list(false, 1);
        var second = artists.list(false, 2);
        var last = artists.list(false, 3);
        assertEquals(49, first.total());
        assertEquals(24, first.artists().size());
        assertEquals(24, second.artists().size());
        assertEquals(List.of("public-49"), ids(last));
        assertEquals(IntStream.rangeClosed(1, 24).mapToObj(i -> String.format("public-%02d", i)).toList(), ids(first));
        assertEquals(49, java.util.stream.Stream.of(first, second, last).flatMap(p -> ids(p).stream()).distinct().count());
        assertEquals(last, artists.list(false, 100000));
        db.update("UPDATE artist_song_release SET discover_published_at=NULL WHERE creator_id='49'");
        assertEquals(2, artists.list(false, 3).page());
    }

    private static List<String> ids(SummitArtists.Page page) {
        return page.artists().stream().map(SummitArtists.Artist::artistId).toList();
    }

    private static JdbcTemplate database() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:summit-artists-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var db = new JdbcTemplate(source);
        migrate(source, "V1__creator_and_work.sql", "V2__lyrics_media_and_sharing.sql", "V27__work_soft_delete.sql");
        db.execute("CREATE TABLE cover_asset(id VARCHAR(36) PRIMARY KEY)");
        migrate(source, "V40__artist_profiles_and_releases.sql", "V44__discover_song_publication.sql", "V62__summit_check_in.sql");
        new ResourceDatabasePopulator(new ClassPathResource("db/test/audio_version_annotations.sql")).execute(source);
        com.qingfeng.music.server.TestMediaSchemaConfiguration.ensure(source);
        return db;
    }

    private static void migrate(JdbcDataSource source, String... names) {
        var scripts = new ResourceDatabasePopulator();
        for (String name : names) scripts.addScript(new ClassPathResource("db/migration/" + name));
        scripts.execute(source);
    }

    private static void artist(JdbcTemplate db, String owner, boolean published) {
        db.update("INSERT INTO creator VALUES (?,CURRENT_TIMESTAMP)", owner);
        db.update("INSERT INTO artist_profile(creator_id,public_id,stage_name,tagline,published) VALUES (?,?,'Same artist','',?)",
                owner, "public-" + owner, published);
        db.update("INSERT INTO summit_participant VALUES (?,CURRENT_TIMESTAMP)", owner);
    }

    private static void song(JdbcTemplate db, String id, String owner, int seconds) {
        db.update("""
                INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
                VALUES (?,?,'','','','','',?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, owner, id);
        db.update("""
                INSERT INTO media_asset(id,work_id,storage_key,origin,content_type,byte_size,sha256,created_at)
                VALUES (?,?,'audio','TEST','audio/wav',1,'sha',CURRENT_TIMESTAMP)
                """, id, id);
        var when = Timestamp.from(Instant.parse("2026-12-09T14:00:00Z").plusSeconds(seconds));
        db.update("""
                INSERT INTO artist_song_release(id,creator_id,work_id,asset_id,title,version,show_on_profile,published_at,discover_published_at)
                VALUES (?,?,?,?,?,1,TRUE,?,?)
                """, id, owner, id, id, id, when, when);
        db.update("INSERT INTO summit_work VALUES (?,?)", id, id);
    }
}
