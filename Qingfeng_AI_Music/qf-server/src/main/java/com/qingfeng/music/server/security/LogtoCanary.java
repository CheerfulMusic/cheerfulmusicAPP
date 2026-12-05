package com.qingfeng.music.server.security;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Private deployment policy. An email selects the route, while the provider still verifies ownership. */
public final class LogtoCanary {
    private final Set<String> emails;
    private final SharedLoginState state;

    public LogtoCanary(String allowedEmails, SharedLoginState state) {
        emails = Arrays.stream(allowedEmails.split(","))
            .map(LogtoCanary::normalize).filter(email -> !email.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (emails.isEmpty() || emails.stream().anyMatch(email -> !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")))
            throw new IllegalStateException("Logto canary requires an explicit email allowlist");
        this.state = state;
    }

    public boolean includes(String email) {
        return email != null && emails.contains(normalize(email));
    }

    public boolean active() { return state != null; }

    public SharedLoginState state() { return state; }

    private static String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
