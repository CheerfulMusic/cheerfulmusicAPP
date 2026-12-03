package com.qingfeng.music.server.artist;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class DiscoverShelvesTest {
    @Test
    void listsOnlyTheNewest32ManuallyPublishedSummitWorks() {
        var db = discoverShelfDatabase();
        var profiles = new ArtistProfileService(db, null, null, null, null, null, null);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V62__summit_check_in.sql"))
                .execute(java.util.Objects.requireNonNull(db.getDataSource()));
        db.update("INSERT INTO summit_participant VALUES ('owner',CURRENT_TIMESTAMP)");
        var publishedAt = Instant.parse("2026-12-10T14:00:00Z");
        for (int i = 1; i <= 35; i++) {
            String id = "summit-" + i;
            addSong(db, id, "folk");
            db.update("INSERT INTO summit_work(work_id,published_asset_id) VALUES (?,?)", id, id);
            setDiscoverPublishedAt(db, id, publishedAt.plusSeconds(i));
        }
        setDiscoverPublishedAt(db, "summit-35", null);
        db.update("INSERT INTO media_asset_annotation(asset_id,deleted_at) VALUES ('summit-34',CURRENT_TIMESTAMP)");
        addSong(db, "general", "folk");
        db.update("UPDATE music_work SET occasion='纽约 AI 峰会' WHERE id='general'");
        setDiscoverPublishedAt(db, "general", publishedAt.plusSeconds(36));
        addSong(db, "auto", "folk");
        db.update("INSERT INTO summit_work(work_id) VALUES ('auto')");
        setDiscoverPublishedAt(db, "auto", publishedAt.plusSeconds(37));

        var actual = profiles.discoverShelves().summit().stream().map(row -> row.song().id()).toList();
        assertEquals(IntStream.rangeClosed(2, 33).mapToObj(i -> "summit-" + (35 - i)).toList(), actual);
    }

    @Test
    void tracksPlaysByReleaseDayAndShowsOnlyApprovedPublicVersions() {
        var db = discoverShelfDatabase();
        addSong(db, "jazz", "爵士 / Soul");
        addSong(db, "pop", "欧美流行");
        var profiles = new ArtistProfileService(db, null, null, null, null, null, null);

        var yesterday = LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        db.update("INSERT INTO discover_daily_play VALUES (?,'pop',1,99)", yesterday);
        db.update("INSERT INTO hot_song_metric(track_id,plays) VALUES ('discover:pop',99)");
        profiles.recordDiscoverPlay("jazz", 1);
        profiles.recordDiscoverPlay("jazz", 1);
        profiles.recordDiscoverPlay("pop", 1);
        profiles.setDiscoverVocal("jazz", 1, true);
        profiles.setDiscoverVocal("jazz", 1, true);

        var shelves = profiles.discoverShelves();
        assertTrue(shelves.listeningDataAvailable());
        assertEquals(List.of("jazz", "pop"), shelves.today().stream().map(row -> row.song().id()).toList());
        assertEquals(List.of(2L, 100L), shelves.today().stream().map(ArtistProfileService.DiscoverSong::plays).toList());
        assertEquals(List.of("jazz"), shelves.vocal().stream().map(row -> row.song().id()).toList());
        assertEquals("jazz", shelves.genres().get("jazz-soul").get(0).song().id());
        assertEquals("pop", shelves.genres().get("global-pop").get(0).song().id());
        assertEquals(100L, profiles.discover(false, true, "pop", "", 0).songs().get(0).plays());

        profiles.setDiscoverVocal("jazz", 1, false);
        assertTrue(profiles.discoverShelves().vocal().isEmpty());
        profiles.setDiscoverVocal("jazz", 1, true);
        db.update("UPDATE artist_song_release SET version=2 WHERE id='jazz'");
        assertTrue(profiles.discoverShelves().vocal().isEmpty());
        assertEquals(2L, profiles.discoverShelves().today().stream()
                .filter(row -> row.song().id().equals("jazz")).findFirst().orElseThrow().plays());
        db.update("UPDATE artist_song_release SET discover_published_at=NULL WHERE id='jazz'");
        assertEquals(List.of("pop"), chartIds(profiles));
        db.update("INSERT INTO media_asset_annotation(asset_id,deleted_at) VALUES ('pop',CURRENT_TIMESTAMP)");
        assertTrue(profiles.discoverShelves().today().isEmpty());
        assertTrue(profiles.discoverShelves().genres().get("global-pop").isEmpty());
    }

    @Test
    void keepsAFullChartAcrossShanghaiMidnightAndReplacesOneSongPerNewRelease() {
        var db = discoverShelfDatabase();
        var profiles = new ArtistProfileService(db, null, null, null, null, null, null);
        var midnight = Instant.parse("2026-11-27T16:00:00Z");
        var previousDay = LocalDate.of(2026, 11, 27);
        var nextDay = previousDay.plusDays(1);
        var oldIds = IntStream.rangeClosed(1, 12).mapToObj(i -> "old-" + i).toList();
        for (int i = 0; i < oldIds.size(); i++) {
            String id = oldIds.get(i);
            addSong(db, id, "folk");
            setDiscoverPublishedAt(db, id, midnight.minusSeconds(i + 1));
            db.update("INSERT INTO discover_daily_play VALUES (?,?,1,?)", previousDay, id, 12 - i);
        }
        assertEquals(oldIds, chartIds(profiles));

        // Passing midnight, or even several quieter days, does not require a new play to keep a seat.
        db.update("INSERT INTO discover_daily_play VALUES (?,'old-12',1,100)", nextDay);
        db.update("INSERT INTO discover_daily_play VALUES (?,'old-9',1,100)", nextDay.plusDays(2));
        addSong(db, "private", "folk");
        setDiscoverPublishedAt(db, "private", null);
        assertEquals(oldIds, chartIds(profiles));

        addSong(db, "new", "folk");
        setDiscoverPublishedAt(db, "new", midnight);
        assertEquals("new", chartIds(profiles).get(0));
        assertEquals(oldIds.subList(0, 11), chartIds(profiles).subList(1, 12));
        assertEquals(0L, profiles.discoverShelves().today().get(0).plays());

        addSong(db, "second", "folk");
        setDiscoverPublishedAt(db, "second", midnight.plusSeconds(1));
        db.update("INSERT INTO discover_daily_play VALUES (?,'new',1,2)", nextDay);
        var updated = chartIds(profiles);
        assertEquals(List.of("new", "second"), updated.subList(0, 2));
        assertEquals(oldIds.subList(0, 10), updated.subList(2, 12));
        assertEquals(0L, profiles.discoverShelves().today().get(0).plays());
    }

    @Test
    void displaysAdjustedCumulativePlaysWithoutChangingPublicationDayRankingOrRawMetrics() {
        var db = discoverShelfDatabase();
        migrate((JdbcDataSource) db.getDataSource(), "V3__generation_snapshot.sql");
        db.execute("ALTER TABLE media_asset ADD COLUMN generation_task_id VARCHAR(36)");
        db.execute("ALTER TABLE media_asset ADD COLUMN duration_s DOUBLE");
        new ResourceDatabasePopulator(new ClassPathResource("db/operations/V5__song_metric_adjustments.sql"))
                .execute(java.util.Objects.requireNonNull(db.getDataSource()));
        var metrics = new com.qingfeng.music.server.operations.SongMetricAdjustments(db, true);
        var profiles = new ArtistProfileService(db, null, null, null, null, null, null, metrics);
        var publicationDay = LocalDate.of(2026, 12, 1);
        for (String id : List.of("leader", "runner-up", "clamped", "unadjusted")) {
            addSong(db, id, "folk");
            setDiscoverPublishedAt(db, id, Instant.parse("2026-12-01T02:00:00Z"));
        }
        db.update("INSERT INTO discover_daily_play VALUES (?,'leader',1,2), (?,'runner-up',1,1)",
                publicationDay, publicationDay);
        db.update("INSERT INTO hot_song_metric(track_id,plays) VALUES ('discover:leader',2),"
                + "('discover:runner-up',100),('discover:clamped',5),('discover:unadjusted',8)");
        db.update("INSERT INTO ops_song_metric_adjustment VALUES ('RELEASE','leader',200,0,1),"
                + "('RELEASE','runner-up',900,0,1),('RELEASE','clamped',-10,0,1)");

        var chart = profiles.discoverShelves().today();
        assertEquals(List.of("leader", "runner-up", "unadjusted", "clamped"), chartIds(profiles));
        assertEquals(List.of(202L, 1000L, 8L, 0L), chart.stream().map(ArtistProfileService.DiscoverSong::plays).toList());
        for (var entry : chart) {
            assertEquals(profiles.discover(false, false, "", entry.song().id(), 0).songs().get(0).plays(), entry.plays());
            assertEquals(profiles.discoverRecording(entry.song().id(), 1).release().plays(), entry.plays());
        }
        assertEquals(2L, db.queryForObject("SELECT plays FROM hot_song_metric WHERE track_id='discover:leader'", Long.class));
        assertEquals(2L, db.queryForObject("SELECT plays FROM discover_daily_play WHERE release_id='leader'", Long.class));

        // Subsequent real plays still accumulate on top of the operator's adjustment.
        profiles.recordDiscoverPlay("leader", 1);
        assertEquals(203L, profiles.discoverShelves().today().get(0).plays());
        assertEquals(3L, db.queryForObject("SELECT plays FROM hot_song_metric WHERE track_id='discover:leader'", Long.class));
        db.update("DELETE FROM ops_song_metric_adjustment WHERE song_id='leader'");
        assertEquals(3L, profiles.discoverShelves().today().get(0).plays());
    }

    private static List<String> chartIds(ArtistProfileService profiles) {
        return profiles.discoverShelves().today().stream().map(row -> row.song().id()).toList();
    }

    private static void setDiscoverPublishedAt(JdbcTemplate db, String id, Instant publishedAt) {
        db.update("UPDATE artist_song_release SET discover_published_at=? WHERE id=?",
                publishedAt == null ? null : Timestamp.from(publishedAt), id);
    }

    @Test
    void bareCore44KeepsItsOriginalFeedButOnlyVerifiedRecordingsCanEnterSearch() {
        var source = discover44DataSource();
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE flyway_schema_history(installed_rank INT, version VARCHAR(20), script VARCHAR(200), success BOOLEAN)");
        db.update("INSERT INTO flyway_schema_history VALUES (44,'44','V44__discover_song_publication.sql',TRUE)");
        db.update("INSERT INTO creator VALUES ('owner',CURRENT_TIMESTAMP)");
        db.update("INSERT INTO artist_profile(creator_id,public_id,stage_name,tagline,published) VALUES ('owner','artist','歌手','',TRUE)");
        addSong(db, "legacy", "folk");
        var profiles = new ArtistProfileService(db, null, null, null, null, null, null);
        assertEquals(1, profiles.discover(false, false, "", "", 0).songs().size());
        assertTrue(profiles.latestCatalogSongs(false, 24).isEmpty());
        assertTrue(profiles.catalogSong("legacy", 1).isEmpty());
        db.update("INSERT INTO flyway_schema_history VALUES (56,'56','V56__discover_song_community.sql',TRUE)");
        assertThrows(org.springframework.jdbc.BadSqlGrammarException.class,
                () -> profiles.discover(false, false, "", "", 0));
        new ResourceDatabasePopulator(new ClassPathResource("db/test/audio_version_annotations.sql")).execute(source);
        assertTrue(profiles.catalogSong("legacy", 1).isPresent());
        db.update("INSERT INTO media_asset_annotation(asset_id,deleted_at) VALUES ('legacy',CURRENT_TIMESTAMP)");
        assertTrue(profiles.catalogSong("legacy", 1).isEmpty());
        assertTrue(profiles.discover(false, false, "", "", 0).songs().isEmpty());
    }

    private static JdbcDataSource discover44DataSource() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:discover-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        migrate(source, "V1__creator_and_work.sql", "V2__lyrics_media_and_sharing.sql",
                "V26__hot_song_engagement.sql", "V27__work_soft_delete.sql");
        new JdbcTemplate(source).execute("CREATE TABLE cover_asset (id VARCHAR(36) PRIMARY KEY)");
        migrate(source, "V40__artist_profiles_and_releases.sql", "V44__discover_song_publication.sql");
        return source;
    }

    private static JdbcTemplate discoverShelfDatabase() {
        var source = discover44DataSource();
        var db = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/test/audio_version_annotations.sql")).execute(source);
        // H2 exercises the service queries; MySQL V50 resolves the production column collation.
        db.execute("""
                CREATE TABLE discover_daily_play (
                    play_day DATE NOT NULL,
                    release_id VARCHAR(36) NOT NULL,
                    release_version BIGINT NOT NULL,
                    plays BIGINT NOT NULL,
                    PRIMARY KEY (play_day, release_id, release_version)
                )
                """);
        db.execute("""
                CREATE TABLE discover_vocal_approval (
                    release_id VARCHAR(36) NOT NULL,
                    release_version BIGINT NOT NULL,
                    PRIMARY KEY (release_id, release_version)
                )
                """);
        db.update("INSERT INTO creator VALUES ('owner',CURRENT_TIMESTAMP)");
        db.update("INSERT INTO artist_profile(creator_id,public_id,stage_name,tagline,published) VALUES ('owner','artist','歌手','',TRUE)");
        return db;
    }

    private static void migrate(JdbcDataSource source, String... names) {
        var scripts = new ResourceDatabasePopulator();
        for (String name : names) scripts.addScript(new ClassPathResource("db/migration/" + name));
        scripts.execute(source);
    }

    private static void addSong(JdbcTemplate db, String id, String style) {
        db.update("""
                INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
                VALUES (?,'owner','','','','',?,?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, style, id);
        db.update("""
                INSERT INTO media_asset(id,work_id,storage_key,origin,content_type,byte_size,sha256,created_at)
                VALUES (?,?,'audio','TEST','audio/wav',1,'sha',CURRENT_TIMESTAMP)
                """, id, id);
        db.update("""
                INSERT INTO artist_song_release(id,creator_id,work_id,asset_id,title,version,show_on_profile,published_at,discover_published_at)
                VALUES (?,'owner',?,?,?,1,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, id, id, id);
    }
}
