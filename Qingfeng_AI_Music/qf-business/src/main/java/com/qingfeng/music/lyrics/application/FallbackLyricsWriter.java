package com.qingfeng.music.lyrics.application;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.common.concurrent.LyricsRequestBudget;
import com.qingfeng.music.common.concurrent.AgentRequestScope;
import com.qingfeng.music.work.api.WorkApi;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

public final class FallbackLyricsWriter implements LyricsWriter {
    private static final System.Logger LOG = System.getLogger(FallbackLyricsWriter.class.getName());
    private static final Set<String> SAFE_FAILURES = Set.of("LYRICS_PROVIDER_CONNECT_FAILED", "LYRICS_PROVIDER_REJECTED",
        "LYRICS_RESPONSE_INVALID", "LYRICS_RESPONSE_FORMAT", "LYRICS_RESPONSE_TRUNCATED", "LYRICS_STRUCTURE_MISMATCH");
    private static final Set<String> BEFORE_ACCEPTANCE_FAILURES = Set.of(
        "AI_PROVIDER_RATE_LIMITED", "LYRICS_PROVIDER_REJECTED", "LYRICS_PROVIDER_CONNECT_FAILED");
    public static final Duration MINIMUM_BACKUP_TIME = Duration.ofSeconds(30);
    public static final Duration TOTAL_TIME = Duration.ofSeconds(110);
    private final LyricsWriter primary;
    private final LyricsWriter backup;
    private final boolean boundResponseBody;
    private final boolean beforeAcceptanceOnly;
    private final Duration primaryTimeout;

    public FallbackLyricsWriter(LyricsWriter primary, LyricsWriter backup) {
        this(primary, backup, false);
    }

    public FallbackLyricsWriter(LyricsWriter primary, LyricsWriter backup, boolean boundResponseBody) {
        this(primary,backup,boundResponseBody,false,null);
    }

    public static FallbackLyricsWriter beforeAcceptance(LyricsWriter primary,LyricsWriter backup) {
        return new FallbackLyricsWriter(primary,backup,true,true,null);
    }

    public static FallbackLyricsWriter onProviderCapacity(LyricsWriter primary, LyricsWriter backup, Duration primaryTimeout) {
        if (primaryTimeout.isZero() || primaryTimeout.isNegative()
                || primaryTimeout.compareTo(TOTAL_TIME.minus(MINIMUM_BACKUP_TIME)) > 0)
            throw new IllegalArgumentException("Invalid primary lyric attempt budget");
        return new FallbackLyricsWriter(primary,backup,true,false,primaryTimeout);
    }

    private FallbackLyricsWriter(LyricsWriter primary,LyricsWriter backup,boolean boundResponseBody,boolean beforeAcceptanceOnly,
                                 Duration primaryTimeout) {
        this.beforeAcceptanceOnly = beforeAcceptanceOnly;
        this.primary = primary;
        this.backup = backup;
        this.boundResponseBody = boundResponseBody;
        this.primaryTimeout = primaryTimeout;
    }

    @Override public boolean isConfigured() { return primary.isConfigured() || backup.isConfigured(); }
    @Override public String source() { return primary.source(); }

    @Override public Draft write(WorkApi.Work work, String language) {
        return attempt(writer -> writer.write(work, language));
    }

    @Override public Draft write(WorkApi.Work work, String language, String instructions, String previousLyrics) {
        return attempt(writer -> writer.write(work, language, instructions, previousLyrics));
    }

    @Override public Draft write(WorkApi.Work work, String language, String instructions, String previousLyrics, String direction) {
        return attempt(writer -> writer.write(work, language, instructions, previousLyrics, direction));
    }

    @Override public Draft write(WorkApi.Work work, String language, String instructions, String previousLyrics, Direction direction) {
        return attempt(writer -> writer.write(work, language, instructions, previousLyrics, direction));
    }

    @Override public Draft writeValidated(WorkApi.Work work, String language, String instructions, String previousLyrics,
                                          Direction direction, BiFunction<LyricsWriter, Draft, Draft> validate) {
        boolean[] receivedDraft = {false};
        return attempt(writer -> writer.writeValidated(work, language, instructions, previousLyrics, direction, (source,draft)->{
            receivedDraft[0]=true;
            return validate.apply(source,draft);
        }), () -> !beforeAcceptanceOnly || !receivedDraft[0]);
    }

    @Override public Map<Integer, String> repairSections(SectionRepair request) {
        if (java.util.Objects.equals(backup.source(), request.draft().source())
                || backup instanceof FallbackLyricsWriter && !java.util.Objects.equals(primary.source(), request.draft().source()))
            return backup.repairSections(request);
        return primary.repairSections(request);
    }

    private Draft attempt(Function<LyricsWriter, Draft> write) {
        return attempt(write,()->true);
    }

    private Draft attempt(Function<LyricsWriter,Draft> write,java.util.function.BooleanSupplier canSwitch) {
        try (var ignored = LyricsRequestBudget.enter(TOTAL_TIME, boundResponseBody)) {
            if (primaryTimeout != null) return attemptWithProviderBudget(write);
            if (backup.isConfigured() && !primary.isConfigured()) return writeWithSource(backup, write);
            try {
                return writeWithSource(primary, write);
            } catch (DomainException error) {
                boolean eligible = beforeAcceptanceOnly
                    ? beforeAcceptanceFailure(error)
                    : SAFE_FAILURES.contains(error.code());
                if (!eligible || !canSwitch.getAsBoolean() || !backup.isConfigured()
                        || !LyricsRequestBudget.hasRemaining(MINIMUM_BACKUP_TIME)) throw error;
                LOG.log(System.Logger.Level.WARNING, "Switching lyric provider from {0} to {1}: {2}",
                    primary.source(), backup.source(), error.code());
                return writeWithSource(backup, write);
            }
        }
    }

    private Draft attemptWithProviderBudget(Function<LyricsWriter,Draft> write) {
        AgentRequestScope.check();
        try (var ignored = LyricsRequestBudget.enter(primaryTimeout, true)) {
            return writeWithSource(primary, write);
        } catch (DomainException primaryFailure) {
            boolean timeout = "LYRICS_PROVIDER_TIMEOUT".equals(primaryFailure.code());
            if (!(timeout || "LYRICS_PROVIDER_CONNECT_TIMEOUT".equals(primaryFailure.code())
                    || "AI_PROVIDER_RATE_LIMITED".equals(primaryFailure.code()))
                    || !backup.isConfigured() || !hasTimeForBackup()
                    || !LyricsRequestBudget.claimTimeoutFallback()) throw primaryFailure;
            LOG.log(System.Logger.Level.WARNING, "Switching lyric provider from {0} to {1}: {2}",
                primary.source(), backup.source(), primaryFailure.code());
            try {
                return writeWithSource(backup, write);
            } catch (DomainException backupFailure) {
                if (timeout && "AI_PROVIDER_RATE_LIMITED".equals(backupFailure.code())) throw primaryFailure;
                throw backupFailure;
            }
        }
    }

    public static boolean hasTimeForBackup() {
        if (Thread.currentThread().isInterrupted() || !LyricsRequestBudget.hasRemaining(MINIMUM_BACKUP_TIME)) return false;
        try {
            return AgentRequestScope.timeout(MINIMUM_BACKUP_TIME).equals(MINIMUM_BACKUP_TIME);
        } catch (DomainException expired) {
            // Retain the primary failure's unknown-outcome classification after a dispatched timeout.
            return false;
        }
    }

    static boolean beforeAcceptanceFailure(DomainException error) {
        return BEFORE_ACCEPTANCE_FAILURES.contains(error.code());
    }

    private Draft writeWithSource(LyricsWriter writer, Function<LyricsWriter, Draft> write) {
        var draft = write.apply(writer);
        if (primaryTimeout != null) AgentRequestScope.check();
        if (boundResponseBody && !LyricsRequestBudget.hasRemaining(Duration.ZERO))
            throw new DomainException("LYRICS_PROVIDER_TIMEOUT", "等待歌词结果超时，请先查看原请求进度。");
        return draft.source() == null ? new Draft(draft.title(), draft.lyrics(), draft.plan(), writer.source()) : draft;
    }
}
