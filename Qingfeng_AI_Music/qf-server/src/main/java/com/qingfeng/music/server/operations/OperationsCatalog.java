package com.qingfeng.music.server.operations;

import com.qingfeng.music.operations.EditorialCatalog;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.hotsong.RecommendationSamples;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

final class OperationsCatalog implements EditorialCatalog {
    private static final String DEFAULT_COVER = "/media/brand-cover-light.svg";
    private static final List<RecommendationSamples.Song> ORIGINAL_SAMPLES = List.of(
            new RecommendationSamples.Song("love", "把平凡唱给你", "流行", "/media/sample-love-v2-preview-128.mp3"),
            new RecommendationSamples.Song("family", "走了那么远", "流行", "/media/sample-family-v2-preview-128.mp3"),
            new RecommendationSamples.Song("travel", "去有海风的地方", "流行", "/media/sample-ocean-travel-v2-preview-128.mp3"),
            new RecommendationSamples.Song("red-guofeng", "红", "古风", "/media/sample-red-guofeng-v1-preview-128.mp3"),
            new RecommendationSamples.Song("rain-disco", "忽然下起雨", "电子", "/media/sample-rain-disco-v1-preview-128.mp3"),
            new RecommendationSamples.Song("tomorrow-rock", "明天再说", "摇滚", "/media/sample-tomorrow-rock-v1-preview-128.mp3"),
            new RecommendationSamples.Song("scenery-folk", "最美的风景", "民谣", "/media/sample-scenery-folk-v1-preview-128.mp3"),
            new RecommendationSamples.Song("hometown-electronic", "hometown lover", "电子", "/media/sample-hometown-electronic-v1-preview-128.mp3"),
            new RecommendationSamples.Song("river-instrumental", "When the River Breathes", "轻音乐", "/media/sample-river-instrumental-v1-preview-128.mp3"),
            new RecommendationSamples.Song("vocal-zou-le-na-me-yuan", "走了那么远", "华语流行", "/media/recommendations/vocal-zou-le-na-me-yuan-5ecdb2d00d7a-preview-128.mp3"),
            new RecommendationSamples.Song("prayer-beneath-the-stars", "Prayer Beneath the Stars", "爵士", "/media/recommendations/prayer-beneath-the-stars-419248e9a652-preview-128.mp3"),
            new RecommendationSamples.Song("christmas-feels-like-home", "CHRISTMAS FEELS LIKE HOME", "爵士", "/media/recommendations/christmas-feels-like-home-757a61943433-preview-128.mp3"),
            new RecommendationSamples.Song("zui-hua-jazz", "醉花 Jazz", "爵士", "/media/recommendations/zui-hua-jazz-40bfdd86480a-preview-128.mp3"));
    private final ArtistProfileService artists;
    private final Optional<EditorialUploads> uploads;

    OperationsCatalog(ArtistProfileService artists, Optional<EditorialUploads> uploads) {
        this.artists = artists;
        this.uploads = uploads;
    }

    @Override public List<Track> search(String query) {
        var keyword = query.strip().toLowerCase(Locale.ROOT);
        var releases = artists.discover(false, false, "", query.strip(), 0).songs().stream().map(OperationsCatalog::release);
        var samples = samples().filter(song -> song.title().toLowerCase(Locale.ROOT).contains(keyword)
                || song.id().contains(keyword)).map(OperationsCatalog::sample);
        var uploaded = uploads.stream().flatMap(store -> store.search(keyword).stream());
        return Stream.concat(uploaded, Stream.concat(releases, samples)).limit(60).toList();
    }

    @Override public Optional<Track> find(TrackRef ref) {
        if (ref.source() == Source.UPLOADED)
            return ref.version() == 0 ? uploads.flatMap(store -> store.find(ref.id())).map(EditorialUploads.Song::track) : Optional.empty();
        if (ref.source() == Source.SAMPLE) return samples()
                .filter(song -> song.id().equals(ref.id())).findFirst().or(() -> RecommendationSamples.playbackSong(ref.id()))
                .map(OperationsCatalog::sample);
        return artists.findEditorialRelease(ref.id(), ref.version()).map(OperationsCatalog::release);
    }

    private static Track release(ArtistProfileService.DiscoverSong entry) {
        var song = entry.song();
        var path = "/api/public/artists/" + entry.artistId() + "/songs/" + song.id() + "/" + song.version();
        return new Track(new TrackRef(Source.PUBLIC_RELEASE, song.id(), song.version()), song.title(), entry.stageName(),
                path + "/audio", song.hasCover() ? path + "/cover" : DEFAULT_COVER,
                entry.artistId(), song.coverVersion(), entry.genre());
    }

    private static Stream<RecommendationSamples.Song> samples() {
        return Stream.concat(RecommendationSamples.SONGS.stream(), ORIGINAL_SAMPLES.stream());
    }

    private static Track sample(RecommendationSamples.Song song) {
        var cover = RecommendationSamples.coverPath(song.id()).orElse(DEFAULT_COVER);
        return new Track(new TrackRef(Source.SAMPLE, song.id(), 0), song.title(), "Cheerful Music",
                song.audio(), cover, null, null, song.genre());
    }
}
