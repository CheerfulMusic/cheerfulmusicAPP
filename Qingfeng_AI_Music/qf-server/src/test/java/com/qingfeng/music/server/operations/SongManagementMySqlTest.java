package com.qingfeng.music.server.operations;

import com.qingfeng.music.infrastructure.persistence.credits.LocalFinancialCohort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="P0_SONG_MANAGEMENT_MYSQL_URL", matches="jdbc:mysql://127\\.0\\.0\\.1:23316/.*")
class SongManagementMySqlTest {
    @Test void listsMixedHistoricalCollationsWithoutChangingStoredTables() {
        var env=System.getenv();
        var source=new DriverManagerDataSource(env.get("P0_SONG_MANAGEMENT_MYSQL_URL"),
                env.get("P0_SONG_MANAGEMENT_MYSQL_USER"),env.get("P0_SONG_MANAGEMENT_MYSQL_PASSWORD"));
        var db=new JdbcTemplate(source);
        db.queryForObject("SELECT @@server_uuid,@@datadir",(r,n)->LocalFinancialCohort.assertServer(
                env.get("P0_SONG_MANAGEMENT_MYSQL_UUID"),r.getString(1),r.getString(2)));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()",Integer.class));
        for(String ddl:List.of(
                "CREATE TABLE music_work(id VARCHAR(80) PRIMARY KEY,owner_id VARCHAR(36),title VARCHAR(100),created_at TIMESTAMP,deleted_at TIMESTAMP)",
                "CREATE TABLE artist_profile(creator_id VARCHAR(36),stage_name VARCHAR(100))",
                "CREATE TABLE artist_song_release(id VARCHAR(80),work_id VARCHAR(80),show_on_profile BOOLEAN)",
                "CREATE TABLE media_asset(id VARCHAR(80),work_id VARCHAR(80),duration_s DOUBLE)",
                "CREATE TABLE distribution_order(id VARCHAR(80),creator_id VARCHAR(36),payload TEXT,created_at TIMESTAMP)"))
            db.execute(ddl+" DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        new ResourceDatabasePopulator(new ClassPathResource("db/operations/V1__editorial.sql"),
                new ClassPathResource("db/operations/V3__uploaded_tracks.sql"),
                new ClassPathResource("db/operations/V6__uploaded_track_library.sql")).execute(source);
        db.execute("ALTER TABLE ops_uploaded_track CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        db.execute("CREATE TABLE lyric_revision(id VARCHAR(80),work_id VARCHAR(80),lyrics TEXT,created_at TIMESTAMP)");
        SongManagementTestSchema.extend(db);
        db.update("INSERT INTO music_work(id,owner_id,title,created_at,deleted_at) VALUES ('private','owner','未公开歌曲👋',CURRENT_TIMESTAMP,NULL)");
        db.update("INSERT INTO artist_profile VALUES ('owner','艺人')");
        db.update("INSERT INTO media_asset(id,work_id) VALUES ('private-audio','private')");
        db.update("INSERT INTO creator_oidc_identity VALUES ('owner','真实昵称','Owner@example.test')");
        db.update("INSERT INTO ops_uploaded_track(id,title,artist,lyrics,storage_key,uploaded_by,uploaded_at) VALUES ('upload','后台歌曲','','歌词','oss:imports/v1/song.wav','staff',CURRENT_TIMESTAMP)");
        var media=mock(com.qingfeng.music.media.api.MediaApi.class);
        when(media.list("owner","private")).thenReturn(List.of());
        var catalog=new SongManagementCatalog(db,media,null,null,null,null,null);
        var all=catalog.list("","","",null,null,0).items();
        assertTrue(all.stream().anyMatch(s->s.id().equals("private")&&s.title().equals("未公开歌曲👋")));
        assertTrue(all.stream().anyMatch(s->s.id().equals("upload")));
        assertEquals("private",catalog.list("艺人","WORK","PRIVATE",null,null,0).items().get(0).id());
        assertEquals("private",catalog.list("","owner@example.test","WORK","",null,null,0).items().get(0).id());
        db.update("UPDATE media_asset SET finalized_title='确认歌名👋' WHERE id='private-audio'");
        assertEquals("确认歌名👋",catalog.list("确认歌名","WORK","",null,null,0).items().get(0).title());
        assertEquals("upload",catalog.list("后台歌曲","UPLOAD","",null,null,0).items().get(0).id());
        assertFalse(catalog.list("","SAMPLE","PUBLIC",null,null,0).items().isEmpty());
        var empty=catalog.detail(SongManagementCatalog.Source.WORK,"private");
        assertTrue(empty.recordings().isEmpty());assertTrue(empty.usage().isEmpty());
        var layout="{\"enabled\":true,\"items\":[{\"source\":\"UPLOADED\",\"id\":\"upload\",\"version\":0}]}";
        db.update("UPDATE ops_placement SET draft_payload=?,published_version=1 WHERE placement_key='discover.featured'",layout);
        db.update("INSERT INTO ops_placement_release(placement_key,version,published_by,published_at,payload,request_id,expected_revision,expected_version) VALUES ('discover.featured',1,'staff',CURRENT_TIMESTAMP,?,?,0,0)",layout,java.util.UUID.randomUUID().toString());
        var upload=catalog.detail(SongManagementCatalog.Source.UPLOAD,"upload");
        assertTrue(upload.recordings().get(0).nativeWav());
        assertEquals(List.of(new SongManagementCatalog.Usage("discover.featured",true,true)),upload.usage());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='ops_release'",Integer.class));
        assertEquals("utf8mb4_0900_ai_ci",db.queryForObject("SELECT table_collation FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='music_work'",String.class));
        assertEquals("utf8mb4_unicode_ci",db.queryForObject("SELECT table_collation FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='ops_uploaded_track'",String.class));
    }
}
