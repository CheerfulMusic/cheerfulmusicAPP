package com.qingfeng.music.server.invite;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Temporary beta access configuration. No invitation secret belongs in the web bundle. */
@ConfigurationProperties("qingfeng.invite-gate")
public record InviteGateSettings(
    @DefaultValue("false") boolean enabled,
    List<String> codes,
    @DefaultValue("") String signingKey,
    @DefaultValue("7d") Duration sessionTtl,
    @DefaultValue("10") int attemptsPerMinute,
    @DefaultValue("false") boolean secureCookie
) {
    public InviteGateSettings {
        codes = codes == null ? List.of() : codes.stream().map(code -> code.trim().toUpperCase(Locale.ROOT)).filter(code -> !code.isEmpty()).distinct().toList();
        if (sessionTtl == null || sessionTtl.compareTo(Duration.ofMinutes(1)) < 0 || sessionTtl.compareTo(Duration.ofDays(30)) > 0 || attemptsPerMinute < 1 || attemptsPerMinute > 100)
            throw new IllegalArgumentException("Invalid beta access lifetime or attempt limit");
        if (enabled && (codes.isEmpty() || codes.stream().anyMatch(code -> code.length() < 12 || code.length() > 128) || signingKey == null || signingKey.length() < 32))
            throw new IllegalArgumentException("Enabled beta access requires private invitation codes and a signing key of at least 32 characters");
    }
}
