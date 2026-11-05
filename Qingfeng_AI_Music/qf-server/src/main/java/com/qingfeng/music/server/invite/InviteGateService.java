package com.qingfeng.music.server.invite;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Signed admission cookies are separate from creator identity and Google login. */
public final class InviteGateService {
    public static final String COOKIE = "QF_BETA_ACCESS";
    private final InviteGateSettings settings;
    private final Clock clock;
    private final List<String> tags;
    private final SecureRandom random = new SecureRandom();
    private final com.qingfeng.music.server.security.ApiRateLimitFilter attempts;

    public InviteGateService(InviteGateSettings settings) { this(settings, Clock.systemUTC()); }
    InviteGateService(InviteGateSettings settings, Clock clock) {
        this.settings = settings; this.clock = clock;
        tags = settings.enabled() ? settings.codes().stream().map(this::tag).toList() : List.of();
        attempts = new com.qingfeng.music.server.security.ApiRateLimitFilter(clock);
    }
    public InviteGateSettings settings() { return settings; }
    public boolean allowAttempt(String address) { return attempts.allow("invite:" + address, settings.attemptsPerMinute()); }
    public long expiresAt(HttpServletRequest request) {
        if (request.getCookies() == null) return 0;
        return Arrays.stream(request.getCookies()).filter(cookie -> COOKIE.equals(cookie.getName())).mapToLong(cookie -> expiresAt(cookie.getValue())).filter(time -> time > 0).findFirst().orElse(0);
    }
    long expiresAt(String token) {
        if (!settings.enabled() || token == null || token.length() > 512) return 0;
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 5 || !parts[0].equals("v1") || parts[3].length() != 22) return 0;
            String content = String.join(".", Arrays.copyOf(parts, 4));
            if (!MessageDigest.isEqual(mac(content), Base64.getUrlDecoder().decode(parts[4]))) return 0;
            long expires = Long.parseLong(parts[2]), now = clock.instant().getEpochSecond();
            if (expires <= now || expires > now + settings.sessionTtl().getSeconds() || !matchesTag(parts[1])) return 0;
            return expires;
        } catch (IllegalArgumentException error) { return 0; }
    }
    public String admit(String code) {
        if (!settings.enabled() || code == null || code.length() > 128) return null;
        String tag = tag(code.trim().toUpperCase(Locale.ROOT));
        if (!matchesTag(tag)) return null;
        byte[] nonce = new byte[16]; random.nextBytes(nonce);
        String content = "v1." + tag + "." + (clock.instant().getEpochSecond() + settings.sessionTtl().getSeconds()) + "." + encode(nonce);
        return content + "." + encode(mac(content));
    }
    private boolean matchesTag(String actual) {
        boolean matched = false;
        for (String expected : tags) matched |= MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
        return matched;
    }
    private String tag(String code) { return encode(mac("invitation:" + code)); }
    private byte[] mac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(settings.signingKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException error) { throw new IllegalStateException("Beta access signing is unavailable", error); }
    }
    private static String encode(byte[] value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }
}
