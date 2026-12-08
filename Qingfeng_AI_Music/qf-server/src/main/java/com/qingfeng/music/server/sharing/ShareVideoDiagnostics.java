package com.qingfeng.music.server.sharing;

import java.util.Collections;
import java.util.IdentityHashMap;

/** Keeps stack locations and causes while stripping credentials and URL query strings. */
final class ShareVideoDiagnostics {
    private ShareVideoDiagnostics() {}
    static String safe(String value) {
        if (value == null) return "";
        return value.replaceAll("(https?://[^\\s?]+)\\?[^\\s]*", "$1?[redacted]")
                .replaceAll("(?i)(authorization|accesskeyid|accesskeysecret|securitytoken|signature|auth_key|token)[=:\\s\\x22]+[^\\s,;\\x22]+", "$1=[redacted]")
                .replaceAll("LTAI[A-Za-z0-9]+", "[redacted]");
    }
    static Throwable safe(Throwable failure) {
        return copy(failure, Collections.newSetFromMap(new IdentityHashMap<>()));
    }
    private static Throwable copy(Throwable failure, java.util.Set<Throwable> seen) {
        if (failure == null || !seen.add(failure)) return null;
        var result = new java.io.IOException(failure.getClass().getSimpleName() + ": " + safe(failure.getMessage()));
        result.setStackTrace(failure.getStackTrace());
        if (failure.getCause() != null) result.initCause(copy(failure.getCause(), seen));
        return result;
    }
}
