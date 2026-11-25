package com.qingfeng.music.infrastructure.persistence.distribution;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.qingfeng.music.distribution.DistributionOrder.*;

public final class JdbcDistributionRepository implements DistributionRepository {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json = new ObjectMapper();

    public JdbcDistributionRepository(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    @Override
    public List<DistributionOrder> previewReviewQueue(int page) {
        return jdbc.query("""
                SELECT o.payload FROM distribution_order o
                WHERE EXISTS (SELECT 1 FROM distribution_submission s WHERE s.order_id=o.id)
                ORDER BY o.created_at DESC, o.id DESC LIMIT 20 OFFSET ?
                """, (row, n) -> json.readValue(row.getString(1), DistributionOrder.class), Math.multiplyExact(page, 20));
    }

    @Override
    public Optional<ReviewEntry> previewReviewEntry(String id) {
        return jdbc.query("""
                SELECT o.creator_id, o.payload, s.payload FROM distribution_order o
                JOIN distribution_submission s ON s.order_id=o.id
                WHERE o.id=? ORDER BY s.revision DESC LIMIT 1
                """, (row, n) -> new ReviewEntry(row.getString(1),
                json.readValue(row.getString(2), DistributionOrder.class),
                json.readValue(row.getString(3), DistributionOrder.class)), id).stream().findFirst();
    }

    @Override
    public Optional<Binary> previewReviewFile(String id, long submission, FileKind kind) {
        var bytes = kind == FileKind.AUDIO ? "o.audio_data" : "s." + column(kind);
        return jdbc.query("""
                SELECT %s, s.payload, o.audio_type FROM distribution_submission s
                JOIN distribution_order o ON o.id=s.order_id
                WHERE s.order_id=? AND s.revision=?
                """.formatted(bytes), (org.springframework.jdbc.core.ResultSetExtractor<Optional<Binary>>)
                row -> readBinary(row, kind), id, submission);
    }

    @Override
    public boolean updateReview(String owner, DistributionOrder order, String staff, String action, String platform) {
        return Boolean.TRUE.equals(transactions.execute(transaction -> {
            if (!update(owner, order, null, null)) return false;
            jdbc.update("""
                    INSERT INTO distribution_review_audit (order_id, revision, staff_id, action, platform_id, created_at)
                    VALUES (?,?,?,?,?,?)
                    """, order.id(), order.revision(), staff, action, platform,
                    java.sql.Timestamp.from(order.events().get(order.events().size() - 1).at()));
            return true;
        }));
    }

    @Override
    public Optional<DistributionOrder> find(String owner, String id) {
        return read("SELECT payload FROM distribution_order WHERE creator_id = ? AND id = ?", owner, id);
    }

    @Override
    public Optional<DistributionOrder> findRequest(String owner, String requestKey) {
        return read("SELECT payload FROM distribution_order WHERE creator_id = ? AND request_key = ?", owner, requestKey);
    }

    private Optional<DistributionOrder> read(String query, String owner, String key) {
        return jdbc.query(query, (row, n) -> json.readValue(row.getString(1), DistributionOrder.class), owner, key)
                .stream().findFirst();
    }

    @Override
    public List<DistributionOrder> list(String owner, int page) {
        return jdbc.query("""
                SELECT payload FROM distribution_order WHERE creator_id = ?
                ORDER BY created_at DESC, id DESC LIMIT 20 OFFSET ?
                """, (row, n) -> json.readValue(row.getString(1), DistributionOrder.class), owner, Math.multiplyExact(page, 20));
    }

    @Override
    public DistributionOrder insertOrRead(String owner, String requestKey, DistributionOrder order, Map<FileKind, Binary> files) {
        var audio = files.get(FileKind.AUDIO);
        var cover = files.get(FileKind.COVER);
        try {
            jdbc.update("""
                    INSERT INTO distribution_order
                      (id, creator_id, request_key, created_at, revision, payload, audio_type, audio_data, cover_data)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, order.id(), owner, requestKey, java.sql.Timestamp.from(order.createdAt()), order.revision(),
                    json.writeValueAsString(order), audio.attachment().contentType(), audio.bytes(), cover == null ? null : cover.bytes());
            return order;
        } catch (DuplicateKeyException error) {
            return findRequest(owner, requestKey).orElseThrow(() -> error);
        }
    }

    @Override
    public boolean update(String owner, DistributionOrder order, FileKind kind, Binary binary) {
        return Boolean.TRUE.equals(transactions.execute(transaction -> {
            String payload = json.writeValueAsString(order);
            long expected = order.revision() - 1;
            int changed;
            if (kind == null) {
                changed = jdbc.update("""
                        UPDATE distribution_order SET revision = ?, payload = ?
                        WHERE creator_id = ? AND id = ? AND revision = ?
                        """, order.revision(), payload, owner, order.id(), expected);
            } else {
                changed = jdbc.update("""
                        UPDATE distribution_order SET revision = ?, payload = ?, %s = ?
                        WHERE creator_id = ? AND id = ? AND revision = ?
                        """.formatted(column(kind)), order.revision(), payload, binary.bytes(), owner, order.id(), expected);
            }
            if (changed == 1 && order.review() == Review.SUBMITTED) {
                jdbc.update("""
                        INSERT INTO distribution_submission (order_id, revision, payload, cover_data, evidence_data)
                        SELECT id, revision, payload, cover_data, evidence_data FROM distribution_order
                        WHERE id = ? AND creator_id = ?
                        """, order.id(), owner);
            }
            return changed == 1;
        }));
    }

    @Override
    public Optional<Binary> file(String owner, String id, FileKind kind) {
        return jdbc.query("""
                SELECT %s, payload, audio_type FROM distribution_order WHERE creator_id = ? AND id = ?
                """.formatted(column(kind)), (org.springframework.jdbc.core.ResultSetExtractor<Optional<Binary>>)
                row -> readBinary(row, kind), owner, id);
    }

    private Optional<Binary> readBinary(java.sql.ResultSet row, FileKind kind) throws java.sql.SQLException {
        if (!row.next()) return Optional.empty();
        byte[] bytes = row.getBytes(1);
        if (bytes == null) return Optional.empty();
        var order = json.readValue(row.getString(2), DistributionOrder.class);
        var metadata = switch (kind) {
            case AUDIO -> new Attachment("recording", row.getString(3));
            case COVER -> order.cover();
            case EVIDENCE -> order.evidence();
        };
        return Optional.of(new Binary(metadata, bytes));
    }

    private static String column(FileKind kind) {
        return switch (kind) {
            case AUDIO -> "audio_data";
            case COVER -> "cover_data";
            case EVIDENCE -> "evidence_data";
        };
    }
}
