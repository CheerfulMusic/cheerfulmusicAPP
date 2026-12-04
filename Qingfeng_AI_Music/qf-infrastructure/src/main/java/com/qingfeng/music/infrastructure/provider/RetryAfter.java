package com.qingfeng.music.infrastructure.provider;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

public final class RetryAfter {
    private RetryAfter() {}

    public static Duration parse(String value, Instant now) {
        if (value == null || value.isBlank()) return null;
        try {
            String trimmed = value.trim();
            if (trimmed.matches("[0-9]+")) {
                try {return Duration.ofSeconds(Long.parseLong(trimmed));}
                catch (NumberFormatException overflow) {return Duration.ofSeconds(Long.MAX_VALUE);}
            }
            Instant date = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return date.isAfter(now) ? Duration.between(now, date) : Duration.ZERO;
        } catch (java.time.DateTimeException invalid) {
            return null;
        }
    }
}
