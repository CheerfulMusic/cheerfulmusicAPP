package com.qingfeng.music.server.summit;

import com.qingfeng.music.common.exception.DomainException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile({"mysql", "test"})
@DependsOnDatabaseInitialization
public class SummitRewards {
    public static final Duration CODE_LIFETIME = Duration.ofMinutes(2);
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final Instant opensAt;
    private final Instant closesAt;
    private final Instant claimClosesAt;
    private final String rewardReadLock;

    @Autowired
    public SummitRewards(JdbcTemplate db, PlatformTransactionManager manager, Environment env) {
        this(db, new TransactionTemplate(manager), Clock.systemUTC(),
                env.getProperty("qingfeng.summit.new-york.rewards.enabled", Boolean.class, false),
                env.getProperty("qingfeng.summit.new-york.rewards.opens-at",
                        env.getProperty("qingfeng.summit.new-york.opens-at", "")),
                env.getProperty("qingfeng.summit.new-york.rewards.closes-at",
                        env.getProperty("qingfeng.summit.new-york.closes-at", "")),
                env.getProperty("qingfeng.summit.new-york.rewards.claim-closes-at",
                        env.getProperty("qingfeng.summit.new-york.closes-at", "")));
    }

    SummitRewards(JdbcTemplate db, TransactionTemplate transactions, Clock clock, boolean enabled,
                  String opens, String closes, String claimCloses) {
        this.db = db;
        this.transactions = transactions;
        this.clock = clock;
        this.enabled = enabled;
        this.opensAt = localTime(opens);
        this.closesAt = localTime(closes);
        this.claimClosesAt = localTime(claimCloses);
        boolean mysql = enabled && "MySQL".equals(db.execute(
                (ConnectionCallback<String>) connection -> connection.getMetaData().getDatabaseProductName()));
        this.rewardReadLock = mysql ? " FOR SHARE" : " FOR UPDATE";
        if (enabled) {
            if (opensAt == null || closesAt == null || claimClosesAt == null
                    || !opensAt.isBefore(closesAt) || claimClosesAt.isBefore(closesAt)) {
                throw new IllegalArgumentException("Configure ordered New York reward and pickup windows");
            }
            if (db.queryForObject("SELECT COUNT(voucher_capacity) FROM summit_reward_campaign WHERE id='new-york-2026'",
                    Integer.class) != 1) throw new IllegalStateException("Summit reward migration is required");
        }
    }

    public record Reward(String state, String id, String badgeNumber, String workId, String songTitle,
                         Instant awardedAt, Instant claimedAt, String claimedBy, boolean acknowledged, boolean claimOpen) {}
    public record PickupCode(String code, Instant expiresAt, String badgeNumber) {}
    public record Overview(int capacity, int issued, int pending, int claimed, int remaining, List<Reward> rewards) {}
    private record Inventory(int capacity, int issued) {}
    private record Row(String id, String creator, String work, String task, String title, Integer serial,
                       Instant awarded, Instant seen, Instant claimed, String staff, String request,
                       String codeHash, Instant codeExpires) {}

    /** Runs inside the audio-completion transaction, so allocation follows durable completion order. */
    public void musicCompleted(String taskId) {
        if (!enabled) return;
        Instant now = clock.instant();
        if (now.isBefore(opensAt) || !now.isBefore(closesAt)) return;
        transactions.executeWithoutResult(tx -> {
            var eligible = db.query("""
                    SELECT w.owner_id,w.id,w.title FROM generation_task t
                    JOIN music_work w ON w.id=t.work_id
                    JOIN summit_work s ON s.work_id=w.id
                    JOIN summit_participant p ON p.creator_id=w.owner_id
                    JOIN media_asset a ON a.id=t.asset_id AND a.work_id=w.id
                    WHERE t.id=? AND t.status='SUCCEEDED' AND a.origin='GENERATED'
                    """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, taskId);
            if (eligible.size() != 1) return;
            var song = eligible.get(0);
            Inventory stock = lockCampaign();
            // The campaign row serializes allocations. A shared current read sees awards committed after our snapshot.
            if (!db.query("SELECT id FROM summit_reward WHERE creator_id=?" + rewardReadLock,
                    (rs, n) -> rs.getString(1), song[0]).isEmpty()) return;
            Integer serial = stock.issued() < stock.capacity() ? stock.issued() + 1 : null;
            if (serial != null) db.update("UPDATE summit_reward_campaign SET issued=issued+1 WHERE id='new-york-2026'");
            db.update("""
                    INSERT INTO summit_reward(id,creator_id,work_id,task_id,song_title,serial_no,awarded_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, UUID.randomUUID().toString(), song[0], song[1], taskId,
                    song[2] == null ? "" : song[2], serial, Timestamp.from(now));
        });
    }

    public Reward status(String creator, String work) {
        if (!enabled) return empty("HIDDEN");
        if (work != null && db.queryForObject("""
                SELECT COUNT(*) FROM summit_work s JOIN music_work w ON w.id=s.work_id WHERE w.id=? AND w.owner_id=?
                """, Integer.class, work, creator) != 1) return empty("HIDDEN");
        Row row = byCreator(creator);
        if (row != null) return view(row);
        if (work == null) return empty("HIDDEN");
        return empty(clock.instant().isBefore(closesAt) ? "PENDING" : "CLOSED");
    }

    public boolean acknowledge(String creator) {
        if (!enabled) return false;
        return db.update("""
                UPDATE summit_reward SET seen_at=? WHERE creator_id=? AND serial_no IS NOT NULL AND seen_at IS NULL
                """, Timestamp.from(clock.instant()), creator) == 1;
    }

    public PickupCode issueCode(String creator) {
        requireEnabled();
        return transactions.execute(tx -> {
            Row row = byCreator(creator, true);
            if (row == null || row.serial() == null) throw failure("SUMMIT_REWARD_MISSING", "当前账号没有挂件领取资格");
            if (row.claimed() != null) throw failure("SUMMIT_REWARD_CLAIMED", "挂件已领取");
            requirePickupOpen();
            for (int attempt = 0; attempt < 64; attempt++) {
                String code = String.format(java.util.Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
                String hash = hash(code);
                if (db.queryForObject("SELECT COUNT(*) FROM summit_reward_code WHERE token_hash=?", Integer.class, hash) != 0)
                    continue;
                Instant expires = clock.instant().plus(CODE_LIFETIME);
                if (expires.isAfter(claimClosesAt)) expires = claimClosesAt;
                try {
                    db.update("INSERT INTO summit_reward_code(token_hash,reward_id,expires_at) VALUES (?,?,?)",
                            hash, row.id(), Timestamp.from(expires));
                } catch (DuplicateKeyException collision) {
                    continue;
                }
                db.update("UPDATE summit_reward SET code_hash=?,code_expires_at=? WHERE id=?",
                        hash, Timestamp.from(expires), row.id());
                return new PickupCode(code, expires, badgeNumber(row));
            }
            throw failure("SUMMIT_CODE_UNAVAILABLE", "领取码暂不可用，请稍后重试");
        });
    }

    public Overview overview() {
        requireEnabled();
        return transactions.execute(tx -> {
            // One committed snapshot supplies the rows and every total below.
            // Allocation locks the campaign; pickup mutations lock their own reward or staff budget.
            int capacity = db.queryForObject("SELECT voucher_capacity FROM summit_reward_campaign WHERE id='new-york-2026'", Integer.class);
            var rewards = db.query("SELECT * FROM summit_reward WHERE serial_no IS NOT NULL ORDER BY serial_no",
                    this::row).stream().map(this::view).toList();
            int issued = rewards.size();
            int claimed = (int) rewards.stream().filter(r -> r.claimedAt() != null).count();
            return new Overview(capacity, issued, issued - claimed, claimed, capacity - issued, rewards);
        });
    }

    public Reward inspect(String staff, String code) {
        requireEnabled();
        limit(staff);
        return view(validCode(code));
    }

    public Reward redeem(String staff, String rewardId, String code, String requestId) {
        requireEnabled();
        limit(staff);
        return transactions.execute(tx -> {
            Row row = byId(rewardId, true);
            if (row == null) throw failure("SUMMIT_CODE_INVALID", "领取码无效或已过期，请让用户重新出示");
            if (row.claimed() != null) {
                if (requestId.equals(row.request()) && staff.equals(row.staff())) return view(row);
                throw failure("SUMMIT_REWARD_CLAIMED", "挂件已领取，请查看上次核销记录");
            }
            Row verified = validCode(code);
            if (!verified.id().equals(rewardId)) throw failure("SUMMIT_CODE_INVALID", "领取码与勋章不一致");
            requirePickupOpen();
            if (db.queryForObject("SELECT COUNT(*) FROM summit_reward WHERE claim_request=?", Integer.class, requestId) != 0)
                throw failure("SUMMIT_REQUEST_CONFLICT", "本次操作标识已使用，请重新查询");
            try {
                db.update("""
                        UPDATE summit_reward SET claimed_at=?,claimed_by=?,claim_request=? WHERE id=? AND claimed_at IS NULL
                        """, Timestamp.from(clock.instant()), staff, requestId, rewardId);
            } catch (DuplicateKeyException reusedRequest) {
                throw failure("SUMMIT_REQUEST_CONFLICT", "本次操作标识已使用，请重新查询");
            }
            return view(byId(rewardId));
        });
    }

    /** A separate short transaction persists the shared per-employee attempt budget on invalid codes too. */
    private void limit(String staff) {
        var budget = new TransactionTemplate(transactions.getTransactionManager());
        budget.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        boolean allowed = Boolean.TRUE.equals(budget.execute(tx -> {
            db.update("""
                    INSERT INTO summit_reward_staff_limit(staff_id,window_start,attempts) VALUES (?,0,0)
                    ON DUPLICATE KEY UPDATE attempts=attempts
                    """, staff);
            var previous = db.queryForMap("SELECT window_start,attempts FROM summit_reward_staff_limit WHERE staff_id=? FOR UPDATE", staff);
            long window = ((Number) previous.get("window_start")).longValue();
            long minute = Math.max(window, clock.instant().getEpochSecond() / 60);
            int attempts = window == minute
                    ? ((Number) previous.get("attempts")).intValue() : 0;
            if (attempts >= 60) return false;
            db.update("UPDATE summit_reward_staff_limit SET window_start=?,attempts=? WHERE staff_id=?", minute, attempts + 1, staff);
            return true;
        }));
        if (!allowed) throw failure("SUMMIT_REWARD_RATE_LIMITED", "查询较频繁，请一分钟后再试");
    }

    private Row validCode(String code) {
        if (code == null || !code.matches("[0-9]{6}")) throw failure("SUMMIT_CODE_INVALID", "请输入6位领取码");
        var rows = db.query("SELECT * FROM summit_reward WHERE code_hash=?", this::row, hash(code));
        if (rows.size() != 1) throw failure("SUMMIT_CODE_INVALID", "领取码无效或已过期，请让用户重新出示");
        Row row = rows.get(0);
        if (row.claimed() == null && (row.codeExpires() == null || !clock.instant().isBefore(row.codeExpires())))
            throw failure("SUMMIT_CODE_INVALID", "领取码无效或已过期，请让用户重新出示");
        return row;
    }

    private void requireEnabled() {
        if (!enabled) throw failure("SUMMIT_REWARD_DISABLED", "当前环境尚未开启峰会礼品活动");
    }

    private void requirePickupOpen() {
        if (clock.instant().isBefore(opensAt) || !clock.instant().isBefore(claimClosesAt))
            throw failure("SUMMIT_PICKUP_CLOSED", "挂件领取已关闭");
    }

    private Inventory lockCampaign() {
        return db.queryForObject("SELECT voucher_capacity,issued FROM summit_reward_campaign WHERE id='new-york-2026' FOR UPDATE",
                (rs, n) -> new Inventory(rs.getInt("voucher_capacity"), rs.getInt("issued")));
    }

    private Row byCreator(String creator) { return byCreator(creator, false); }

    private Row byCreator(String creator, boolean lock) {
        return db.query("SELECT * FROM summit_reward WHERE creator_id=?" + (lock ? " FOR UPDATE" : ""),
                this::row, creator).stream().findFirst().orElse(null);
    }

    private Row byId(String id) { return byId(id, false); }

    private Row byId(String id, boolean lock) {
        return db.query("SELECT * FROM summit_reward WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                this::row, id).stream().findFirst().orElse(null);
    }

    private Row row(ResultSet rs, int index) throws SQLException {
        return new Row(rs.getString("id"), rs.getString("creator_id"), rs.getString("work_id"),
                rs.getString("task_id"), rs.getString("song_title"), rs.getObject("serial_no", Integer.class),
                instant(rs, "awarded_at"), instant(rs, "seen_at"), instant(rs, "claimed_at"),
                rs.getString("claimed_by"), rs.getString("claim_request"), rs.getString("code_hash"), instant(rs, "code_expires_at"));
    }

    private Reward view(Row row) {
        return new Reward(row.serial() == null ? "SOLD_OUT" : row.claimed() == null ? "AWARDED" : "CLAIMED",
                row.id(), badgeNumber(row), row.work(), row.title(), row.awarded(), row.claimed(), row.staff(),
                row.seen() != null, row.serial() != null && row.claimed() == null
                        && !clock.instant().isBefore(opensAt) && clock.instant().isBefore(claimClosesAt));
    }

    private static Reward empty(String state) {
        return new Reward(state, null, null, null, null, null, null, null, false, false);
    }

    private static String badgeNumber(Row row) {
        return row.serial() == null ? null : String.format(java.util.Locale.ROOT, "NYC-%03d", row.serial());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Instant localTime(String value) {
        return value == null || value.isBlank() ? null : LocalDateTime.parse(value).atZone(ZoneId.of("America/New_York")).toInstant();
    }

    private static String hash(String code) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private static DomainException failure(String code, String message) { return new DomainException(code, message); }
}
