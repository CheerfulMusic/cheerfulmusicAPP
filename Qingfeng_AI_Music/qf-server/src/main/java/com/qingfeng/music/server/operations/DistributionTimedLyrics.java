package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.lyrics.playback.PlaybackLyrics;
import com.qingfeng.music.lyrics.playback.PlaybackLyricsRepository;
import com.qingfeng.music.server.lyrics.LyricsPreparation;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Reads archived timing only. Download and status requests never fetch a provider or enqueue work. */
final class DistributionTimedLyrics {
    record Snapshot(String status, List<PlaybackLyrics.Line> lines, boolean canPrepare) {}
    private final PlaybackLyricsRepository timelines;
    private final LyricsPreparation preparation;
    private final boolean preparationEnabled;

    DistributionTimedLyrics(PlaybackLyricsRepository timelines, LyricsPreparation preparation, boolean preparationEnabled) {
        this.timelines = timelines;
        this.preparation = preparation;
        this.preparationEnabled = preparationEnabled;
    }

    Snapshot get(DistributionOrder.Recording recording) {
        var stored = timelines.find(recording.assetId());
        String status = stored.map(PlaybackLyricsRepository.Stored::status).orElse("NOT_REQUESTED");
        var lines = stored.filter(value -> value.status().equals("READY"))
                .map(value -> PlaybackLyrics.lines(value.words())).orElse(List.of());
        if (status.equals("READY") && lines.isEmpty()) status = "EMPTY";
        boolean canPrepare = status.equals("NOT_REQUESTED") && preparationEnabled
                && preparation.canEnqueueRecording(recording.workId(), recording.assetId());
        return new Snapshot(status, lines, canPrepare);
    }

    Snapshot prepare(DistributionOrder.Recording recording) {
        var current = get(recording);
        if (current.status().equals("READY") || List.of("PREPARING", "FETCHING").contains(current.status())) return current;
        if (!current.canPrepare()) throw new ResponseStatusException(HttpStatus.CONFLICT, "当前录音暂不能准备时间轴歌词");
        preparation.enqueueRecording(recording.workId(), recording.assetId());
        return get(recording);
    }

    byte[] text(DistributionOrder.Recording recording) {
        var snapshot = get(recording);
        if (!snapshot.status().equals("READY"))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前录音暂无可下载的时间轴歌词");
        var text = new StringBuilder();
        for (var line : snapshot.lines()) {
            long millis = Math.round(line.start() * 1000);
            text.append(String.format(Locale.ROOT, "[%02d:%02d.%03d] %s\r\n",
                    millis / 60000, millis / 1000 % 60, millis % 1000, line.text()));
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String filename(DistributionOrder submission) {
        String title = submission.draft() == null ? submission.recording().title() : submission.draft().title();
        title = title == null ? "" : title.replaceAll("[\\p{Cntrl}<>:\"/\\\\|?*]", "_").strip();
        title = title.codePoints().limit(100).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString()
                .replaceAll("[. ]+$", "");
        if (title.isBlank()) title = "录音";
        Integer version = submission.recording().version();
        return title + (version == null ? "" : "-v" + version) + "-时间轴歌词.txt";
    }
}
