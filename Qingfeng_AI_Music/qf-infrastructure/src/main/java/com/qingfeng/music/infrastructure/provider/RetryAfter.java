package com.qingfeng.music.infrastructure.provider;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.format.TextStyle;
import java.time.temporal.ChronoField;
import java.util.Locale;

public final class RetryAfter {
    private static final DateTimeFormatter ASCTIME =
            DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss uuuu", Locale.US).withResolverStyle(ResolverStyle.STRICT);

    private RetryAfter() {}

    public static Duration parse(String value, Instant now) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.trim();
        if (trimmed.matches("[0-9]+")) {
            try {return Duration.ofSeconds(Long.parseLong(trimmed));}
            catch (NumberFormatException overflow) {return Duration.ofSeconds(Long.MAX_VALUE);}
        }
        try {
            int comma = trimmed.indexOf(',');
            Instant date;
            if (comma == 3) date = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            else if (comma > 3) date = rfc850(trimmed, comma, now);
            else date = LocalDateTime.parse(trimmed.replaceAll(" +", " "), ASCTIME).toInstant(ZoneOffset.UTC);
            return date.isAfter(now) ? Duration.between(now, date) : Duration.ZERO;
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private static Instant rfc850(String value, int comma, Instant now) {
        LocalDateTime utc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        var format = new DateTimeFormatterBuilder().appendPattern(" dd-MMM-")
                .appendValueReduced(ChronoField.YEAR, 2, 2, utc.getYear() - 49)
                .appendPattern(" HH:mm:ss 'GMT'").toFormatter(Locale.US).withResolverStyle(ResolverStyle.STRICT);
        LocalDateTime date = LocalDateTime.parse(value.substring(comma + 1), format);
        // RFC 9110 section 5.6.7 resolves a date more than 50 years ahead to the previous century.
        if (date.isAfter(utc.plusYears(50))) date = date.minusYears(100);
        if (!date.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.US).equals(value.substring(0, comma)))
            throw new DateTimeException("Invalid HTTP weekday");
        return date.toInstant(ZoneOffset.UTC);
    }
}
