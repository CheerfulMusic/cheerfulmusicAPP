package com.qingfeng.music.server.operations;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Query fixtures shared by H2 and the isolated MySQL collation regression. */
final class SongManagementTestSchema {
    static void extend(JdbcTemplate db) {
        for (String ddl : List.of(
                "ALTER TABLE music_work ADD COLUMN version BIGINT DEFAULT 0",
                "ALTER TABLE artist_song_release ADD COLUMN title VARCHAR(200)",
                "ALTER TABLE lyric_revision ADD COLUMN title VARCHAR(200)",
                "ALTER TABLE lyric_revision ADD COLUMN work_version BIGINT DEFAULT 0",
                "ALTER TABLE media_asset ADD COLUMN storage_key VARCHAR(300) DEFAULT 'fixture.mp3'",
                "ALTER TABLE media_asset ADD COLUMN content_type VARCHAR(80) DEFAULT 'audio/mpeg'",
                "ALTER TABLE media_asset ADD COLUMN byte_size BIGINT DEFAULT 128",
                "ALTER TABLE media_asset ADD COLUMN origin VARCHAR(20) DEFAULT 'GENERATED'",
                "ALTER TABLE media_asset ADD COLUMN finalized_title VARCHAR(200)",
                "ALTER TABLE media_asset ADD COLUMN finalization_required BOOLEAN DEFAULT FALSE",
                "ALTER TABLE media_asset ADD COLUMN generation_task_id VARCHAR(80)",
                "ALTER TABLE media_asset ADD COLUMN created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP",
                "CREATE TABLE media_asset_annotation(asset_id VARCHAR(80),deleted_at TIMESTAMP)",
                "CREATE TABLE work_audio_selection(work_id VARCHAR(80),asset_id VARCHAR(80))",
                "CREATE TABLE generation_task(id VARCHAR(80),work_id VARCHAR(80),title VARCHAR(200),revision_id VARCHAR(80),status VARCHAR(30))",
                "CREATE TABLE section_edit(task_id VARCHAR(80))",
                "CREATE TABLE creator_oidc_identity(creator_id VARCHAR(36),display_name VARCHAR(200),email VARCHAR(320))",
                "CREATE TABLE creator_authing_identity(creator_id VARCHAR(36),display_name VARCHAR(200),email VARCHAR(320))",
                "CREATE TABLE creator_google_identity(creator_id VARCHAR(36),display_name VARCHAR(200),email VARCHAR(320))")) db.execute(ddl);
    }
}
