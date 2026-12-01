package com.qingfeng.music.server.invite;

import com.qingfeng.music.server.security.RedisLoginAdmission;
import com.qingfeng.music.server.summit.SummitGateAccess;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/** 校验邀请码并签发带 HMAC 签名的临时通行证 Cookie；明文邀请码不写入浏览器。 */
public final class InviteGateService {
    public static final String COOKIE = "QF_BETA_ACCESS";
    static final String BROWSER_COOKIE = "QF_INVITE_BROWSER";
    static final Duration BROWSER_TTL = Duration.ofHours(1);
    private static final long MAX_SIGNER_CLOCK_SKEW_SECONDS = 5;
    private static final String VERSION = "v1";
    private static final String ALGORITHM = "HmacSHA256";

    private final InviteGateSettings settings;
    private final Clock clock;
    private final RedisLoginAdmission shared;
    private final Supplier<SummitGateAccess> summitAccess;
    private final List<String> tags;
    private final SecureRandom random = new SecureRandom();
    private final Map<String,Integer> failedAttempts = new HashMap<>();
    private final Map<String,Integer> failedBrowsers = new HashMap<>();
    private long failedWindow = Long.MIN_VALUE;
    public static final class RateLimited extends RuntimeException {}

    public InviteGateService(InviteGateSettings settings) { this(settings, Clock.systemUTC()); }

    public InviteGateService(InviteGateSettings settings, Clock clock) {
        this(settings, clock, null, () -> null);
    }

    InviteGateService(InviteGateSettings settings, Clock clock, RedisLoginAdmission shared,
            Supplier<SummitGateAccess> summitAccess) {
        this.settings = settings;
        this.clock = clock;
        this.shared = shared;
        this.summitAccess = summitAccess;
        this.tags = settings.enabled() ? settings.codes().stream().map(this::tag).toList() : List.of();
    }

    public InviteGateSettings settings() { return settings; }

    public String admit(String remoteAddress, String code) {
        return admit(remoteAddress, null, code);
    }

    String admit(String remoteAddress, String browser, String code) {
        String bucket = browserBucket(remoteAddress, browser);
        if (!withinBudget(remoteAddress, bucket, false)) throw new RateLimited();
        String cookie = admit(code);
        if (!withinBudget(remoteAddress, bucket, cookie == null)) throw new RateLimited();
        return cookie;
    }

    private String browserBucket(String remoteAddress, String browser) {
        if (!settings.separateBrowserBudget()) return null;
        return browser == null ? "unbound:" + remoteAddress : "browser:" + browser;
    }

    public boolean allowAttempt(String remoteAddress) {
        return withinBudget(remoteAddress, browserBucket(remoteAddress, null), true);
    }

    private boolean withinBudget(String ip, String browser, boolean recordFailure) {
        if (shared != null) {
            return shared.allowInvite(ip, settings.ipAttemptsPerMinute(), browser, settings.attemptsPerMinute(), recordFailure);
        }
        return withinLocalBudget(ip, browser, recordFailure);
    }

    private synchronized boolean withinLocalBudget(String ip, String browser, boolean recordFailure) {
        long window = clock.millis() / 60_000;
        if (window > failedWindow) {
            failedAttempts.clear();
            failedBrowsers.clear();
            failedWindow = window;
        }
        if (exhausted(failedAttempts, ip, settings.ipAttemptsPerMinute())
                || (browser != null && exhausted(failedBrowsers, browser, settings.attemptsPerMinute()))) return false;
        if (recordFailure) {
            failedAttempts.merge(ip, 1, Integer::sum);
            if (browser != null) failedBrowsers.merge(browser, 1, Integer::sum);
        }
        return true;
    }

    private static boolean exhausted(Map<String,Integer> counts, String key, int limit) {
        Integer count = counts.get(key);
        return count == null ? counts.size() >= 32_768 : count >= limit;
    }

    String issueBrowserTicket() {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String payload = "b1." + clock.instant().plus(BROWSER_TTL).getEpochSecond() + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac(payload));
    }

    String browserId(HttpServletRequest request) {
        if (!settings.separateBrowserBudget() || request.getCookies() == null) return null;
        for (Cookie cookie : request.getCookies()) {
            if (BROWSER_COOKIE.equals(cookie.getName())) return browserId(cookie.getValue());
        }
        return null;
    }

    String browserId(String ticket) {
        if (ticket == null || ticket.length() > 120) return null;
        String[] parts = ticket.split("\\.", -1);
        if (parts.length != 4 || !"b1".equals(parts[0]) || parts[2].length() != 22) return null;
        try {
            long now = clock.instant().getEpochSecond();
            long expiry = Long.parseLong(parts[1]);
            if (!validExpiry(expiry, now, BROWSER_TTL)) return null;
            String payload = ticket.substring(0, ticket.lastIndexOf('.'));
            return MessageDigest.isEqual(mac(payload), Base64.getUrlDecoder().decode(parts[3])) ? parts[2] : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** 返回门禁客户端的状态重查时间。峰会账号的登录和签到状态仍在每次请求时验证。 */
    public long expiresAt(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null || !settings.enabled()) return 0;
        var now = clock.instant();
        long invitationExpiry = Arrays.stream(cookies)
                .filter(cookie -> COOKIE.equals(cookie.getName()))
                .mapToLong(cookie -> validUntil(cookie.getValue()))
                .filter(expiry -> expiry > now.getEpochSecond())
                .findFirst()
                .orElse(0L);
        if (invitationExpiry > 0) return invitationExpiry;
        var summit = summitAccess.get();
        return summit != null && summit.hasSignedInParticipant(request)
                ? now.plus(settings.sessionTtl()).getEpochSecond() : 0;
    }

    boolean hasPendingSummitScan(HttpServletRequest request) {
        var summit = summitAccess.get();
        return summit != null && summit.hasPendingScan(request);
    }

    /** 校验成功返回待写入的 Cookie 值，失败返回 null。比较过程不提前退出。 */
    public String admit(String code) {
        if (!settings.enabled() || code == null || code.length() > 128) return null;
        String codeTag = tag(code.trim().toUpperCase(Locale.ROOT));
        byte[] candidate = codeTag.getBytes(StandardCharsets.UTF_8);
        boolean matched = false;
        for (String tag : tags) {
            matched |= MessageDigest.isEqual(tag.getBytes(StandardCharsets.UTF_8), candidate);
        }
        if (!matched) return null;
        long expiry = clock.instant().plus(settings.sessionTtl()).getEpochSecond();
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String payload = VERSION + "." + codeTag + "." + expiry + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac(payload));
    }

    private long validUntil(String value) {
        if (!settings.enabled() || value == null || value.length() > 512) return 0;
        String[] parts = value.split("\\.", -1);
        if (parts.length != 5 || !VERSION.equals(parts[0]) || parts[3].length() != 22) return 0;
        String signature = parts[parts.length - 1];
        String payload = String.join(".", Arrays.copyOf(parts, parts.length - 1));
        byte[] actual;
        try {
            actual = Base64.getUrlDecoder().decode(signature);
        } catch (IllegalArgumentException invalid) {
            return 0;
        }
        if (!MessageDigest.isEqual(mac(payload), actual)) return 0;
        try {
            long expiry = Long.parseLong(parts[2]), now = clock.instant().getEpochSecond();
            boolean configured = false;
            for (String tag : tags) configured |= MessageDigest.isEqual(tag.getBytes(StandardCharsets.UTF_8), parts[1].getBytes(StandardCharsets.UTF_8));
            return configured && validExpiry(expiry, now, settings.sessionTtl()) ? expiry : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    long expiresAt(String token) { return validUntil(token); }

    private static boolean validExpiry(long expiry, long now, Duration lifetime) {
        // Two API clocks may differ at issuance. Expiration itself is always strict.
        return expiry > now && expiry <= now + lifetime.toSeconds() + MAX_SIGNER_CLOCK_SKEW_SECONDS;
    }

    private String tag(String code) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac("code:" + code));
    }

    private byte[] mac(String input) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(settings.signingKey().getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Invite gate signing is unavailable", unavailable);
        }
    }
}
