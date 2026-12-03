package com.qingfeng.music.media.application;

import java.util.regex.Pattern;

/** Relative to the configured audio root. Existing flat audio keys keep their original meaning. */
public final class ImportedAudioKey {
    public static final String PREFIX = "imports/v1/";
    private static final Pattern KEY = Pattern.compile(Pattern.quote(PREFIX)
            + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(?:mp3|wav)");

    private ImportedAudioKey() {}

    public static boolean matches(String key) {
        return key != null && KEY.matcher(key).matches();
    }
}
