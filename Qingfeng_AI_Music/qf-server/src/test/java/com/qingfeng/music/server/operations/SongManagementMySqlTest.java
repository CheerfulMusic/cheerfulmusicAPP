package com.qingfeng.music.server.operations;

import com.qingfeng.music.infrastructure.persistence.credits.LocalFinancialCohort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="P0_INTEGRATED_CREDITS_MYSQL_URL", matches="jdbc:mysql://127\\.0\\.0\\.1:23316/.*")
class SongManagementMySqlTest {
    @Test void listsMixedHistoricalCollationsWithoutChangingStoredTables() {
        var env=System.getenv();
        var source=new DriverManagerDataSource(env.get("P0_INTEGRATED_CREDITS_MYSQL_URL"),
                env.get("P0_INTEGRATED_CREDITS_MYSQL_USER"),env.get("P0_INTEGRATED_CREDITS_MYSQL_PASSWORD"));
        var db=new JdbcTemplate(source);
        db.queryForObject("SELECT @@server_uuid,@@datadir",(r,n)->LocalFinancialCohort.assertServer(
                env.get("P0_INTEGRATED_CREDITS_MYSQL_UUID"),r.getString(1),r.getString(2)));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()",Integer.class));
        for(String ddl:List.of(
                "CREATE TABLE music_work(id VARCHAR(80) PRIMARY KEY,owner_id VARCHAR(36),title VARCHAR(100),created_at TIMESTAMP,deleted_at TIMESTAMP)",
                "CREATE TABLE artist_profile(creator_id VARCHAR(36),stage_name VARCHAR(100))",
                "CREATE TABLE artist_song_release(id VARCHAR(80),work_id VARCHAR(80),show_on_profile BOOLEAN)",
                "CREATE TABLE media_asset(id VARCHAR(80),work_id VARCHAR(80),duration_s DOUBLE)"))
            db.execute(ddl+" DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        db.execute("CREATE TABLE ops_uploaded_track(id VARCHAR(80),title VARCHAR(120),artist VARCHAR(120),uploaded_at TIMESTAMP) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        db.update("INSERT INTO music_work VALUES ('private','owner','未公开歌曲👋',CURRENT_TIMESTAMP,NULL)");
        db.update("INSERT INTO artist_profile VALUES ('owner','艺人')");
        db.update("INSERT INTO ops_uploaded_track VALUES ('upload','后台歌曲','',CURRENT_TIMESTAMP)");
        var catalog=new SongManagementCatalog(db,null,null,null,null,null,null);
        var all=catalog.list("","","",null,null,0).items();
        assertTrue(all.stream().anyMatch(s->s.id().equals("private")&&s.title().equals("未公开歌曲👋")));
        assertTrue(all.stream().anyMatch(s->s.id().equals("upload")));
        assertEquals("private",catalog.list("艺人","WORK","PRIVATE",null,null,0).items().get(0).id());
        assertEquals("upload",catalog.list("后台歌曲","UPLOAD","",null,null,0).items().get(0).id());
        assertFalse(catalog.list("","SAMPLE","PUBLIC",null,null,0).items().isEmpty());
        assertEquals("utf8mb4_0900_ai_ci",db.queryForObject("SELECT table_collation FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='music_work'",String.class));
        assertEquals("utf8mb4_unicode_ci",db.queryForObject("SELECT table_collation FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='ops_uploaded_track'",String.class));
    }
}
