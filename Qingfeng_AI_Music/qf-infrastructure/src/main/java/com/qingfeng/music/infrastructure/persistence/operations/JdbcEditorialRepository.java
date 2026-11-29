package com.qingfeng.music.infrastructure.persistence.operations;

import com.qingfeng.music.operations.EditorialRepository;
import com.qingfeng.music.operations.EditorialService;
import com.qingfeng.music.operations.EditorialService.Layout;
import com.qingfeng.music.operations.EditorialService.Placement;
import com.qingfeng.music.operations.EditorialService.Release;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

public final class JdbcEditorialRepository implements EditorialRepository {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json = new ObjectMapper();
    private final RowMapper<Placement> placement = (row, n) -> new Placement(row.getString("placement_key"),
            row.getLong("draft_revision"), row.getLong("published_version"),
            json.readValue(row.getString("draft_payload"), Layout.class));
    private final RowMapper<Release> release = (row, n) -> new Release(row.getString("placement_key"),
            row.getLong("version"), row.getString("published_by"), row.getTimestamp("published_at").toInstant(),
            json.readValue(row.getString("payload"), Layout.class), row.getObject("restored_from", Long.class),
            UUID.fromString(row.getString("request_id")), row.getLong("expected_revision"), row.getLong("expected_version"));

    public JdbcEditorialRepository(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    @Override
    public <T> T edit(String key, Function<Placement, T> change) {
        return Objects.requireNonNull(transactions.execute(transaction -> {
            var current = jdbc.query("SELECT * FROM ops_placement WHERE placement_key=? FOR UPDATE", placement, key)
                    .stream().findFirst().orElseThrow(() -> EditorialService.invalid("栏目不存在"));
            return change.apply(current);
        }));
    }

    @Override public List<Placement> list() {
        return jdbc.query("SELECT * FROM ops_placement ORDER BY placement_key", placement);
    }

    @Override public Optional<Release> release(String key, long version) {
        return jdbc.query("SELECT * FROM ops_placement_release WHERE placement_key=? AND version=?", release, key, version)
                .stream().findFirst();
    }

    @Override public Optional<Release> request(String key, UUID requestId) {
        return jdbc.query("SELECT * FROM ops_placement_release WHERE placement_key=? AND request_id=?",
                release, key, requestId.toString()).stream().findFirst();
    }

    @Override public List<Release> history(String key, int page) {
        return jdbc.query("SELECT * FROM ops_placement_release WHERE placement_key=? AND version>0 ORDER BY version DESC LIMIT 20 OFFSET ?",
                release, key, page * 20);
    }

    @Override public void save(Placement entry) {
        jdbc.update("UPDATE ops_placement SET draft_revision=?, published_version=?, draft_payload=? WHERE placement_key=?",
                entry.revision(), entry.publishedVersion(), json.writeValueAsString(entry.draft()), entry.key());
    }

    @Override public void insertBanner(UUID id, String actor, Instant uploadedAt, byte[] image) {
        jdbc.update("INSERT INTO ops_carousel_image (id,uploaded_by,uploaded_at,image_bytes) VALUES (?,?,?,?)",
                id.toString(), actor, Timestamp.from(uploadedAt), image);
    }

    @Override public boolean hasBanner(UUID id) {
        return !jdbc.queryForList("SELECT id FROM ops_carousel_image WHERE id=?", String.class, id.toString()).isEmpty();
    }

    @Override public Optional<byte[]> banner(UUID id) {
        return jdbc.query("SELECT image_bytes FROM ops_carousel_image WHERE id=?", (row, n) -> row.getBytes(1), id.toString())
                .stream().findFirst();
    }

    @Override public void insert(Release entry) {
        jdbc.update("""
                INSERT INTO ops_placement_release(placement_key,version,published_by,published_at,payload,
                    restored_from,request_id,expected_revision,expected_version)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, entry.key(), entry.version(), entry.actor(), Timestamp.from(entry.publishedAt()),
                json.writeValueAsString(entry.layout()), entry.restoredFrom(), entry.requestId().toString(),
                entry.expectedRevision(), entry.expectedVersion());
    }
}
