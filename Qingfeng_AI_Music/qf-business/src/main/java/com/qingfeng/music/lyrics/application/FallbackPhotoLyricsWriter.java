package com.qingfeng.music.lyrics.application;

import com.qingfeng.music.common.concurrent.LyricsRequestBudget;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.work.api.WorkApi;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;

public final class FallbackPhotoLyricsWriter implements PhotoLyricsWriter {
    private static final System.Logger LOG = System.getLogger(FallbackPhotoLyricsWriter.class.getName());
    private static final Set<String> CONFIRMED_FAILURES = Set.of(
        "LYRICS_PROVIDER_CONNECT_FAILED", "LYRICS_PROVIDER_REJECTED", "LYRICS_RESPONSE_INVALID",
        "LYRICS_RESPONSE_FORMAT", "LYRICS_RESPONSE_TRUNCATED", "LYRICS_STRUCTURE_MISMATCH",
        CantonesePhotoLyrics.LANGUAGE_MISMATCH);
    private static final Duration MINIMUM_BACKUP_TIME = Duration.ofSeconds(20);
    private final PhotoLyricsWriter primary;
    private final PhotoLyricsWriter backup;
    private final boolean beforeAcceptanceOnly;

    public FallbackPhotoLyricsWriter(PhotoLyricsWriter primary, PhotoLyricsWriter backup) {
        this(primary, backup, false);
    }

    private FallbackPhotoLyricsWriter(PhotoLyricsWriter primary, PhotoLyricsWriter backup, boolean beforeAcceptanceOnly) {
        this.primary = primary;
        this.backup = backup;
        this.beforeAcceptanceOnly = beforeAcceptanceOnly;
    }

    public static PhotoLyricsWriter beforeAcceptance(PhotoLyricsWriter primary, PhotoLyricsWriter backup) {
        return new FallbackPhotoLyricsWriter(primary, backup, true);
    }

    @Override
    public LyricsWriter.Draft write(WorkApi.Work work, String language, List<byte[]> photos, LyricsWriter.Direction direction,
                                    LyricsStructure structure) {
        return writeValidated(work, language, photos, direction, structure, (provider, draft) -> draft);
    }

    @Override
    public LyricsWriter.Draft writeValidated(WorkApi.Work work, String language, List<byte[]> photos,
                                             LyricsWriter.Direction direction, LyricsStructure structure,
                                             BiFunction<PhotoLyricsWriter, LyricsWriter.Draft, LyricsWriter.Draft> validate) {
        boolean[] receivedDraft = {false};
        try (var ignored = LyricsRequestBudget.enter(Duration.ofSeconds(110), beforeAcceptanceOnly)) {
            try {
                return primary.writeValidated(work, language, photos, direction, structure, (source, draft) -> {
                    receivedDraft[0] = true;
                    return validate.apply(source, draft);
                });
            } catch (DomainException failure) {
                boolean eligible = beforeAcceptanceOnly
                    ? !receivedDraft[0] && FallbackLyricsWriter.beforeAcceptanceFailure(failure)
                    : CONFIRMED_FAILURES.contains(failure.code());
                if (!eligible || !LyricsRequestBudget.hasRemaining(MINIMUM_BACKUP_TIME)) throw failure;
                LOG.log(System.Logger.Level.WARNING, "Switching to backup photo lyrics provider: {0}", failure.code());
                return backup.writeValidated(work, language, photos, direction, structure, validate);
            }
        }
    }
}
