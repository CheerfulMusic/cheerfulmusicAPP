package com.qingfeng.music.infrastructure.persistence.distribution;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Optional;

import static com.qingfeng.music.distribution.DistributionOrder.*;

public final class JdbcDistributionRepository implements DistributionRepository {
    private static final String FAILED_DELIVERIES = """
            FROM distribution_order_channel ch
            JOIN distribution_order o ON o.id=ch.order_id
            """;
    private static final String ACTIONABLE_FAILURE = """
            WHERE ch.progress='FAILED' AND ch.refunded=FALSE AND o.workbench_stage IN ('APPROVED','TO_DELIVER')
            """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json = new ObjectMapper();

    public JdbcDistributionRepository(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    @Override
    public QueuePage reviewQueue(QueueFilter filter, int page) {
        String q = filter.query().strip();
        String match = "%" + q.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        var rows = jdbc.query("""
                SELECT o.creator_id, o.payload, o.submitted_title, o.workbench_stage FROM distribution_order o
                WHERE o.workbench_stage IS NOT NULL
                  AND (?='' OR o.id=? OR o.creator_id=?
                    OR LOWER(o.recording_title) LIKE ? ESCAPE '!' OR LOWER(o.submitted_title) LIKE ? ESCAPE '!')
                  AND (?='' OR o.workbench_stage=? OR (?='APPROVED' AND o.workbench_stage='TO_DELIVER'))
                  AND (?='' OR EXISTS (SELECT 1 FROM distribution_order_channel ch
                    WHERE ch.order_id=o.id AND ch.platform_id=? AND (?<>'TO_DELIVER' OR (ch.progress='CHECKING' AND ch.refunded=FALSE))))
                ORDER BY CASE o.workbench_stage WHEN 'SUBMITTED' THEN 0 WHEN 'TO_DELIVER' THEN 1
                    WHEN 'NEEDS_CHANGES' THEN 2 WHEN 'PAID_DRAFT' THEN 3 ELSE 4 END,
                    o.created_at DESC, o.id DESC LIMIT 21 OFFSET ?
                """, (row, n) -> new QueueItem(row.getString(1), json.readValue(row.getString(2), DistributionOrder.class),
                row.getString(3), row.getString(4)), q, q, q, match, match, filter.stage(), filter.stage(), filter.stage(),
                filter.platform(), filter.platform(), filter.stage(), Math.multiplyExact(page, 20));
        return new QueuePage(rows.size() > 20 ? List.copyOf(rows.subList(0, 20)) : rows, rows.size() > 20);
    }

    @Override
    public TodoCounts todoCounts() {
        var counts = new java.util.HashMap<String, Long>();
        jdbc.query("""
                SELECT workbench_stage, COUNT(*) AS total FROM distribution_order
                WHERE workbench_stage IN ('SUBMITTED','TO_DELIVER','PAID_DRAFT','NEEDS_CHANGES')
                GROUP BY workbench_stage
                """, row -> { counts.put(row.getString(1), row.getLong(2)); });
        long failures = jdbc.queryForObject("SELECT COUNT(*) " + FAILED_DELIVERIES + ACTIONABLE_FAILURE, Long.class);
        return new TodoCounts(Map.copyOf(counts), failures);
    }

    @Override
    public FailedDeliveryPage failedDeliveries(int page) {
        var rows = jdbc.query("""
                SELECT o.id, COALESCE(o.submitted_title,o.recording_title), ch.platform_id, a.note, a.created_at
                """ + FAILED_DELIVERIES + """
                LEFT JOIN distribution_review_audit a ON a.order_id=o.id AND a.revision=(
                    SELECT MAX(f.revision) FROM distribution_review_audit f
                    WHERE f.order_id=o.id AND f.platform_id=ch.platform_id AND f.action='FAILED')
                """ + ACTIONABLE_FAILURE + """
                ORDER BY CASE WHEN a.created_at IS NULL THEN 1 ELSE 0 END, a.created_at, o.id, ch.platform_id
                LIMIT 21 OFFSET ?
                """, (row, n) -> {
            var failedAt = row.getTimestamp(5);
            return new FailedDelivery(row.getString(1), row.getString(2), row.getString(3),
                    row.getString(4), failedAt == null ? null : failedAt.toInstant());
        }, Math.multiplyExact(page, 20));
        return new FailedDeliveryPage(rows.size() > 20 ? List.copyOf(rows.subList(0, 20)) : rows, rows.size() > 20);
    }

    @Override
    public List<Audit> reviewHistory(String id, long revision) {
        return jdbc.query("""
                SELECT a.revision, a.created_at, a.staff_id, e.display_name, a.action, a.platform_id,
                       a.note, a.release_url, a.recipient, a.receipt, a.sent_at, a.details_json
                FROM distribution_review_audit a LEFT JOIN ops_staff e ON e.id=a.staff_id
                WHERE a.order_id=? AND a.revision<=? ORDER BY a.revision DESC
                """, (row, n) -> new Audit(row.getLong(1), row.getTimestamp(2).toInstant(), row.getString(3),
                row.getString(4), row.getString(5), row.getString(6), row.getString(7), row.getString(8),
                row.getString(9), row.getString(10),
                row.getTimestamp(11) == null ? null : row.getTimestamp(11).toInstant(),
                row.getString(12) == null ? null : json.readValue(row.getString(12),
                        com.qingfeng.music.distribution.DistributionReview.Details.class)), id, revision);
    }

    @Override
    public Optional<ReviewEntry> previewReviewEntry(String id) {
        return jdbc.query("""
                SELECT o.creator_id, o.payload, s.payload FROM distribution_order o
                LEFT JOIN distribution_submission s ON s.order_id=o.id
                WHERE o.id=? ORDER BY s.revision DESC LIMIT 1
                """, (row, n) -> new ReviewEntry(row.getString(1),
                json.readValue(row.getString(2), DistributionOrder.class),
                row.getString(3) == null ? null : json.readValue(row.getString(3), DistributionOrder.class)), id).stream().findFirst();
    }

    @Override
    public Optional<PreviousSubmission> previousSubmission(String id, long currentRevision) {
        return jdbc.query("""
                SELECT earlier.payload,
                    CASE WHEN earlier.cover_data=latest.cover_data OR
                        (earlier.cover_data IS NULL AND latest.cover_data IS NULL) THEN FALSE ELSE TRUE END,
                    CASE WHEN earlier.evidence_data=latest.evidence_data OR
                        (earlier.evidence_data IS NULL AND latest.evidence_data IS NULL) THEN FALSE ELSE TRUE END
                FROM distribution_submission earlier
                JOIN distribution_submission latest ON latest.order_id=earlier.order_id AND latest.revision=?
                WHERE earlier.order_id=? AND earlier.revision < latest.revision
                ORDER BY earlier.revision DESC LIMIT 1
                """, (row, n) -> new PreviousSubmission(json.readValue(row.getString(1), DistributionOrder.class),
                row.getBoolean(2), row.getBoolean(3)), currentRevision, id).stream().findFirst();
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
    public boolean updateReview(String owner, DistributionOrder order, Action action, Binary cover) {
        return Boolean.TRUE.equals(transactions.execute(transaction -> {
            if (!update(owner, order, cover == null ? null : FileKind.COVER, cover)) return false;
            jdbc.update("""
                    INSERT INTO distribution_review_audit
                      (order_id, revision, staff_id, action, platform_id, created_at, note, release_url, recipient, receipt, sent_at, details_json)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """, order.id(), order.revision(), action.staff(), action.type(), action.platform(),
                    java.sql.Timestamp.from(action.at()),
                    action.note(), action.url(), action.recipient(), action.receipt(),
                    action.sentAt() == null ? null : java.sql.Timestamp.from(action.sentAt()),
                    action.details() == null ? null : json.writeValueAsString(action.details()));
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
            return transactions.execute(transaction -> {
                jdbc.update("""
                        INSERT INTO distribution_order
                          (id, creator_id, request_key, created_at, revision, payload, audio_type, audio_data, cover_data, recording_title)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, order.id(), owner, requestKey, java.sql.Timestamp.from(order.createdAt()), order.revision(),
                        json.writeValueAsString(order), audio.attachment().contentType(), audio.bytes(),
                        cover == null ? null : cover.bytes(), order.recording().title());
                jdbc.batchUpdate("INSERT INTO distribution_order_channel (order_id, platform_id, progress) VALUES (?, ?, ?)",
                        order.platforms().stream().map(channel -> new Object[]{order.id(), channel.id(), channel.progress().name()}).toList());
                if (cover != null && cover.original() != null) rememberCoverSource(owner, order.id(), cover);
                return order;
            });
        } catch (DuplicateKeyException error) {
            return findRequest(owner, requestKey).orElseThrow(() -> error);
        }
    }

    @Override
    public boolean update(String owner, DistributionOrder order, FileKind kind, Binary binary) {
        return Boolean.TRUE.equals(transactions.execute(transaction -> {
            String payload = json.writeValueAsString(order);
            long expected = order.revision() - 1;
            boolean submitted = order.review() == Review.SUBMITTED && !order.events().isEmpty()
                    && "SUBMITTED".equals(order.events().get(order.events().size() - 1).type());
            var stage = order.workbenchStage();
            String workbenchStage = stage == null ? null : stage.name();
            int changed;
            if (kind == null) {
                changed = jdbc.update("""
                        UPDATE distribution_order SET revision = ?, payload = ?, workbench_stage = ?,
                          submitted_title = COALESCE(?, submitted_title)
                        WHERE creator_id = ? AND id = ? AND revision = ?
                        """, order.revision(), payload, workbenchStage, submitted ? order.draft().title() : null,
                        owner, order.id(), expected);
            } else {
                changed = jdbc.update("""
                        UPDATE distribution_order SET revision = ?, payload = ?, %s = ?
                        WHERE creator_id = ? AND id = ? AND revision = ?
                        """.formatted(column(kind)), order.revision(), payload, binary.bytes(), owner, order.id(), expected);
            }
            if (changed == 1 && kind == FileKind.COVER && binary.original() != null) rememberCoverSource(owner, order.id(), binary);
            if (changed == 1 && kind == null) {
                jdbc.batchUpdate("UPDATE distribution_order_channel SET progress=?, refunded=? WHERE order_id=? AND platform_id=?",
                        order.platforms().stream().map(channel -> new Object[]{channel.progress().name(), channel.refunded(), order.id(), channel.id()}).toList());
            }
            if (changed == 1 && submitted) {
                jdbc.update("""
                        INSERT INTO distribution_submission (order_id, revision, payload, cover_data, evidence_data)
                        SELECT id, revision, payload, CASE WHEN ? THEN cover_data ELSE NULL END, evidence_data FROM distribution_order
                        WHERE id = ? AND creator_id = ?
                        """, order.cover() != null, order.id(), owner);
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

    @Override
    public void rememberCoverSource(String owner, String id, Binary cover) {
        if (cover.original() == null) return;
        var info = com.qingfeng.music.distribution.DistributionArtwork.inspect(cover.original());
        jdbc.update("""
                INSERT INTO distribution_cover_source(order_id,delivery_digest,original_digest,original_type,original_data)
                SELECT id,?,?,?,? FROM distribution_order WHERE id=? AND creator_id=?
                ON DUPLICATE KEY UPDATE delivery_digest=delivery_digest
                """, com.qingfeng.music.distribution.DistributionArtwork.digest(cover.bytes()),
                com.qingfeng.music.distribution.DistributionArtwork.digest(cover.original()), info.type(), cover.original(), id, owner);
    }

    @Override
    public Optional<Binary> coverSource(String id, byte[] cover) {
        return jdbc.query("""
                SELECT original_type,original_data FROM distribution_cover_source
                WHERE order_id=? AND delivery_digest=?
                """, (row, n) -> new Binary(new Attachment("original", row.getString(1)), row.getBytes(2)),
                id, com.qingfeng.music.distribution.DistributionArtwork.digest(cover)).stream().findFirst();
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
        return metadata == null ? Optional.empty() : Optional.of(new Binary(metadata, bytes));
    }

    private static String column(FileKind kind) {
        return switch (kind) {
            case AUDIO -> "audio_data";
            case COVER -> "cover_data";
            case EVIDENCE -> "evidence_data";
        };
    }
}
