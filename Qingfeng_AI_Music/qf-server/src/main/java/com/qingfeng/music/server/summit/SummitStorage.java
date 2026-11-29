package com.qingfeng.music.server.summit;

import org.springframework.jdbc.core.JdbcTemplate;

public final class SummitStorage {
    private final JdbcTemplate db;

    public SummitStorage(JdbcTemplate db) {
        this.db = db;
    }

    public boolean ready() {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT COUNT(*)=3 FROM information_schema.tables WHERE table_schema=SCHEMA()
                  AND table_name IN ('summit_pending_check_in','summit_participant','summit_work')
                """, Boolean.class));
    }

    public boolean contains(String work, String owner) {
        return ready() && !db.queryForList("""
                SELECT s.work_id FROM summit_work s JOIN music_work w ON w.id=s.work_id
                WHERE w.id=? AND w.owner_id=? AND w.deleted_at IS NULL
                """, String.class, work, owner).isEmpty();
    }

    public void updatePublication(String work, String asset) {
        if (ready()) db.update("UPDATE summit_work SET published_asset_id=? WHERE work_id=?", asset, work);
    }
}
