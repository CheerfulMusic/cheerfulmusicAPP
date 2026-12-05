package com.qingfeng.music.server.security;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Private deployment policy. An email selects the route, while the provider still verifies ownership. */
public final class LogtoCanary implements AutoCloseable {
    private final Set<String> emails;
    private final SharedLoginState state;
    private final LogtoCanaryLease lease;

    public LogtoCanary(String allowedEmails, SharedLoginState state, LogtoCanaryLease lease) {
        emails = Arrays.stream(allowedEmails.split(","))
            .map(LogtoCanary::normalize).filter(email -> !email.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (emails.isEmpty() || emails.stream().anyMatch(email -> !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")))
            throw new IllegalStateException("Logto canary requires an explicit email allowlist");
        this.state = state;
        this.lease = lease;
    }

    public boolean includes(String email) {
        return email != null && emails.contains(normalize(email));
    }

    public boolean active() { return state != null && lease != null && lease.active(); }

    public SharedLoginState state() { return state; }

    @Override public void close() {
        if (lease != null) lease.close();
    }

    private static String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
