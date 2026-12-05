package com.qingfeng.music.server.summit;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.work.api.WorkApi;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile({"mysql", "test"})
public class SummitParticipation {
    public static final Duration LOGIN_WINDOW = Duration.ofMinutes(15);
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final SecureRandom RANDOM = new SecureRandom();
    // Scan tickets store their expiry, exactly LOGIN_WINDOW after issuance.
    private static final String EVENT_TICKET = " WHERE token_hash=? AND expires_at>? AND expires_at>=? AND expires_at<?";
    private final JdbcTemplate db;
    private final ArtistProfileService profiles;
    private final WorkApi works;
    private final SummitStorage storage;
    private final byte[] qrDigest;
    private final Instant opensAt;
    private final Instant closesAt;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public SummitParticipation(JdbcTemplate db, ArtistProfileService profiles, WorkApi works,
            @Value("${qingfeng.summit.new-york.qr-key:}") String qrKey,
            @Value("${qingfeng.summit.new-york.opens-at:}") String opens,
            @Value("${qingfeng.summit.new-york.closes-at:}") String closes) {
        this(db, profiles, works, qrKey, localTime(opens), localTime(closes), Clock.systemUTC());
    }

    SummitParticipation(JdbcTemplate db, ArtistProfileService profiles, WorkApi works,
                        String qrKey, Instant opensAt, Instant closesAt, Clock clock) {
        this.db = db;
        this.profiles = profiles;
        this.works = works;
        this.storage = new SummitStorage(db);
        this.clock = clock;
        this.opensAt = opensAt;
        this.closesAt = closesAt;
        this.qrDigest = validToken(qrKey) ? digest(qrKey) : null;
        if (!qrKey.isBlank() && (qrDigest == null || opensAt == null || closesAt == null || !opensAt.isBefore(closesAt))) {
            throw new IllegalArgumentException("Configure a URL-safe New York summit QR key and an ordered event window");
        }
    }

    public record Status(boolean open, boolean qualified, boolean awaitingLogin, boolean signedIn) {}

    public Status status(String creator, String ticket) {
        if (!storage.ready()) return new Status(false, false, false, false);
        boolean awaitingLogin = pending(ticket);
        return new Status(isOpen(clock.instant()), qualified(creator), awaitingLogin,
                awaitingLogin && creator != null && profiles.hasAccount(creator));
    }

    public String scan(String qrKey) {
        Instant now = clock.instant();
        if (!isOpen(now) || !storage.ready()) throw closed();
        if (!validToken(qrKey) || !MessageDigest.isEqual(qrDigest, digest(qrKey))) {
            throw new DomainException("SUMMIT_INVALID_QR", "二维码无效，请重新扫描现场二维码。");
        }
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        db.update("DELETE FROM summit_pending_check_in WHERE expires_at<=?", Timestamp.from(now));
        db.update("INSERT INTO summit_pending_check_in(token_hash,expires_at) VALUES (?,?)",
                ticketHash(ticket), Timestamp.from(now.plus(LOGIN_WINDOW)));
        return ticket;
    }

    @Transactional
    public Status checkIn(String creator, String ticket) {
        if (creator == null || !profiles.hasAccount(creator)) {
            throw new DomainException("SUMMIT_LOGIN_REQUIRED", "请先登录，再完成峰会签到。");
        }
        if (qrDigest == null || !storage.ready()) throw closed();
        db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE", String.class, creator);
        if (qualified(creator)) {
            if (validToken(ticket)) db.update("DELETE FROM summit_pending_check_in WHERE token_hash=?", ticketHash(ticket));
            return new Status(isOpen(clock.instant()), true, false, true);
        }
        Instant now = clock.instant();
        if (!validToken(ticket) || db.update("DELETE FROM summit_pending_check_in" + EVENT_TICKET,
                ticketHash(ticket), Timestamp.from(now), Timestamp.from(opensAt.plus(LOGIN_WINDOW)),
                Timestamp.from(closesAt.plus(LOGIN_WINDOW))) != 1) {
            throw new DomainException("SUMMIT_SCAN_EXPIRED", "签到链接已过期，请重新扫描现场二维码。");
        }
        db.update("""
                INSERT INTO summit_participant(creator_id,checked_in_at) VALUES (?,?)
                ON DUPLICATE KEY UPDATE checked_in_at=?
                """, creator, Timestamp.from(now), Timestamp.from(now));
        return new Status(isOpen(now), true, false, true);
    }

    @Transactional
    public WorkApi.Work startWork(String creator, String requestId, boolean chinese) {
        if (!storage.ready()) throw closed();
        db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE", String.class, creator);
        if (creator == null || !profiles.hasAccount(creator)) {
            throw new DomainException("SUMMIT_CHECK_IN_REQUIRED", "请先扫码登录，完成峰会签到。");
        }
        var previous = db.query("""
                SELECT s.work_id FROM summit_work s JOIN music_work w ON w.id=s.work_id
                WHERE w.id=? AND w.owner_id=?
                """, (rs, index) -> rs.getString(1), requestId, creator);
        if (!previous.isEmpty()) return works.get(creator, requestId);
        if (!qualified(creator)) throw new DomainException("SUMMIT_CHECK_IN_REQUIRED", "请先扫码登录，完成峰会签到。");
        if (!isOpen(clock.instant())) throw closed();
        if (!db.queryForList("SELECT id FROM music_work WHERE id=?", String.class, requestId).isEmpty()) {
            throw new DomainException("SUMMIT_WORK_ALREADY_EXISTS", "作品已存在，请返回峰会页重新开始创作。");
        }
        String occasion = chinese ? "纽约 AI 峰会" : "New York AI Summit";
        var work = works.create(creator, new WorkApi.Draft("", occasion, "", "", "", "", "AUTO"), requestId);
        db.update("INSERT INTO summit_work(work_id) VALUES (?)", work.id());
        return work;
    }

    boolean hasParticipant(String creator) {
        return storage.ready() && qualified(creator);
    }

    boolean hasPendingScan(String ticket) {
        return validToken(ticket) && storage.ready() && pending(ticket);
    }

    private boolean qualified(String creator) {
        return creator != null && opensAt != null && !db.queryForList(
                "SELECT creator_id FROM summit_participant WHERE creator_id=? AND checked_in_at>=?",
                String.class, creator, Timestamp.from(opensAt)).isEmpty();
    }

    private boolean pending(String ticket) {
        return qrDigest != null && validToken(ticket) && !db.queryForList(
                "SELECT token_hash FROM summit_pending_check_in" + EVENT_TICKET, String.class,
                ticketHash(ticket), Timestamp.from(clock.instant()), Timestamp.from(opensAt.plus(LOGIN_WINDOW)),
                Timestamp.from(closesAt.plus(LOGIN_WINDOW))).isEmpty();
    }

    private boolean isOpen(Instant now) {
        return qrDigest != null && !now.isBefore(opensAt) && now.isBefore(closesAt);
    }

    private static Instant localTime(String time) {
        return time.isBlank() ? null : LocalDateTime.parse(time).atZone(NEW_YORK).toInstant();
    }

    private static boolean validToken(String token) {
        return token != null && token.length() >= 32 && token.length() <= 96 && token.matches("[A-Za-z0-9_-]+");
    }

    private static String ticketHash(String ticket) {
        return HexFormat.of().formatHex(digest(ticket));
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(Objects.requireNonNull(token).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static DomainException closed() {
        return new DomainException("SUMMIT_CLOSED", "峰会签到与新建作品已关闭。");
    }
}
