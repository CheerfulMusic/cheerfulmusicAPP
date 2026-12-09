package com.qingfeng.music.server.operations;

import com.qingfeng.music.operations.EditorialCatalog;
import com.qingfeng.music.operations.EditorialService;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.hotsong.RecommendationSamples;
import com.qingfeng.music.server.web.RecommendationOssRedirect;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

final class OperationsCatalog implements EditorialCatalog {
    private static final Track NEW_YORK_EVENT = new Track(
            new TrackRef(Source.EVENT, "new-york-summit", 0, null, null,
                    new Banner(null, null, Jump.URL, "/newyork", null, null)),
            "Sounds of New York", "纽约 AI 峰会", "", "/brand/events/new-york-2026/skyline.webp", null, null, null);
    private static final String DEFAULT_COVER = "/media/brand-cover-light.svg";
    private static final Map<String, String> ORIGINAL_SAMPLE_COVERS = Map.of(
            "love", "/media/explore-love-v1.webp",
            "family", "/media/explore-family-v1.webp",
            "travel", "/media/explore-travel-v1.webp",
            "red-guofeng", "/media/explore-guofeng-v1.svg",
            "rain-disco", "/media/explore-disco-v1.jpg",
            "tomorrow-rock", "/media/explore-rock-v1.jpg",
            "scenery-folk", "/media/explore-family-v1.webp",
            "hometown-electronic", "/media/explore-electronic-v1.jpg",
            "river-instrumental", "/media/explore-instrumental-v1.jpg");
    private static final List<Track> VOCAL_TRACKS = List.of(
            new Track(new TrackRef(Source.SAMPLE, "vocal-hu-ran-xia-qi-yu", 0), "忽然下起雨", "是二哈ya", "/media/recommendations/vocal-hu-ran-xia-qi-yu-b6f3f97e3182-preview-128.mp3", "/media/recommendations/vocal-hu-ran-xia-qi-yu-cover.webp", null, null, "华语流行"),
            new Track(new TrackRef(Source.SAMPLE, "vocal-liu-lang-shi-ren", 0), "流浪诗人", "吴大文Daven Wu", "/media/recommendations/vocal-liu-lang-shi-ren-58376af9823c-preview-128.mp3", "/media/recommendations/vocal-liu-lang-shi-ren-cover.webp", null, null, "华语流行"),
            new Track(new TrackRef(Source.SAMPLE, "vocal-ming-tian-zai-shuo", 0), "明天再说", "马超", "/media/recommendations/vocal-ming-tian-zai-shuo-5fb7dd7a316d-preview-128.mp3", "/media/recommendations/vocal-ming-tian-zai-shuo-cover.webp", null, null, "华语流行"),
            new Track(new TrackRef(Source.SAMPLE, "vocal-zou-le-na-me-yuan", 0), "走了那么远", "茹蔚", "/media/recommendations/vocal-zou-le-na-me-yuan-5ecdb2d00d7a-preview-128.mp3", "/media/recommendations/vocal-zou-le-na-me-yuan-cover.webp", null, null, "华语流行"));
    private static final List<Track> SUMMIT_TRACKS = List.of(
            summit("avenue-at-4-am", "Avenue at 4 AM", "Ace007"),
            summit("crosstown-at-three", "Crosstown at Three", "Ace007"),
            summit("iron-and-steam", "Iron and Steam", "Ace007"),
            summit("you-and-me", "You and Me", "aug1566"),
            summit("new-york-feel-right", "New York feel right", "aug1566"),
            summit("welcome-to-new-york", "Welcome to New York", "aug1566"),
            summit("i-crossed-new-york", "I Crossed New York", "aug1566"),
            summit("i-come-to-new-york", "I Come to New York", "aug1566"),
            summit("calling-my-name", "Calling My Name", "aug1566"),
            summit("corner-of-new-york", "Corner of New York", "aug1566"),
            summit("new-york-slow-tide", "New York, Slow Tide", "aug1566"));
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
        return search(query, "");
    }

    List<Track> search(String query, String placement) {
        var keyword = query.strip().toLowerCase(Locale.ROOT);
        var releases = artists.discover(false, false, "", query.strip(), 0).songs().stream().map(OperationsCatalog::release);
        var uploaded = uploads.stream().flatMap(store -> store.search(keyword).stream());
        if (EditorialService.SUMMIT_PLAYLIST.equals(placement)) {
            var originals = SUMMIT_TRACKS.stream().filter(track -> track.title().toLowerCase(Locale.ROOT).contains(keyword)
                    || track.ref().id().contains(keyword) || track.artist().contains(keyword));
            return Stream.concat(originals, Stream.concat(uploaded, releases)).limit(60).toList();
        }
        var vocals = VOCAL_TRACKS.stream().filter(track -> track.title().contains(keyword) || track.ref().id().contains(keyword));
        if ("discover.vocal".equals(placement))
            return Stream.concat(vocals, Stream.concat(uploaded, releases)).limit(60).toList();
        var samples = samples().filter(song -> song.title().toLowerCase(Locale.ROOT).contains(keyword)
                || song.id().contains(keyword)).map(OperationsCatalog::sample);
        var events = "discover.carousel".equals(placement) && (keyword.isEmpty()
                || NEW_YORK_EVENT.title().toLowerCase(Locale.ROOT).contains(keyword)
                || NEW_YORK_EVENT.artist().contains(keyword) || NEW_YORK_EVENT.ref().id().contains(keyword))
                ? Stream.of(NEW_YORK_EVENT) : Stream.<Track>empty();
        return Stream.concat(events, Stream.concat(uploaded, Stream.concat(releases, samples))).limit(60).toList();
    }

    @Override public Optional<Track> find(TrackRef ref) {
        if (ref.source() == Source.EVENT)
            return ref.version() == 0 && NEW_YORK_EVENT.ref().id().equals(ref.id()) ? Optional.of(NEW_YORK_EVENT) : Optional.empty();
        if (ref.source() == Source.UPLOADED)
            return ref.version() == 0 ? uploads.flatMap(store -> store.find(ref.id())).map(EditorialUploads.Song::track) : Optional.empty();
        if (ref.source() == Source.SAMPLE) return VOCAL_TRACKS.stream().filter(track -> track.ref().id().equals(ref.id())).findFirst().or(() -> samples()
                .filter(song -> song.id().equals(ref.id())).findFirst().or(() -> RecommendationSamples.playbackSong(ref.id()))
                .map(OperationsCatalog::sample))
                .or(() -> SUMMIT_TRACKS.stream().filter(track -> track.ref().id().equals(ref.id())).findFirst());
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

    static List<Track> metricSamples() {
        return Stream.concat(Stream.concat(RecommendationSamples.playbackSongs(), ORIGINAL_SAMPLES.stream())
                        .map(OperationsCatalog::sample), Stream.concat(SUMMIT_TRACKS.stream(), VOCAL_TRACKS.stream()))
                .collect(java.util.stream.Collectors.toMap(track -> track.ref().id(), track -> track,
                        (first, duplicate) -> first, java.util.LinkedHashMap::new))
                .values().stream().toList();
    }

    private static Track sample(RecommendationSamples.Song song) {
        var cover = RecommendationSamples.coverPath(song.id()).orElse(ORIGINAL_SAMPLE_COVERS.getOrDefault(song.id(), DEFAULT_COVER));
        return new Track(new TrackRef(Source.SAMPLE, song.id(), 0), song.title(), "Cheerful Music",
                song.audio(), cover, null, null, song.genre());
    }

    static Track forAdmin(Track track) {
        if (track.ref().source() != Source.SAMPLE) return EditorialUploads.forAdmin(track);
        String cover = adminCover(track.ref(), track.cover());
        String audio = adminAudio(track.ref(), track.audio());
        return new Track(track.ref(), track.title(), track.artist(), audio, cover,
                track.artistId(), track.coverVersion(), track.genre(), track.lyrics());
    }

    static String adminAudio(TrackRef ref, String audio) {
        return ref.source() == Source.SAMPLE && RecommendationOssRedirect.isSamplePath(audio)
                ? "/api/admin/catalog/samples/" + ref.id() + "/audio" : audio;
    }

    Optional<String> sampleAudioPath(String id) {
        return find(new TrackRef(Source.SAMPLE, id, 0))
                .map(Track::audio).filter(RecommendationOssRedirect::isSamplePath);
    }

    static String adminCover(TrackRef ref, String cover) {
        if (ref.coverImage() != null) return "/api/admin/carousel/banner-images/" + ref.coverImage();
        if (ref.source() != Source.SAMPLE || RecommendationOssRedirect.isSummitMediaPath(cover)) return cover;
        if (!ref.id().startsWith("vocal-") && !RecommendationOssRedirect.isSamplePath(sampleArtwork(ref.id(), cover))) return cover;
        return "/api/admin/catalog/samples/" + ref.id() + "/cover";
    }

    Optional<String> sampleCoverPath(String id) {
        return find(new TrackRef(Source.SAMPLE, id, 0))
                .map(track -> sampleArtwork(id, track.cover()))
                .filter(path -> RecommendationOssRedirect.isSamplePath(path) || VOCAL_TRACKS.stream().anyMatch(track -> track.cover().equals(path)));
    }

    private static String sampleArtwork(String id, String cover) {
        return DEFAULT_COVER.equals(cover) ? ORIGINAL_SAMPLE_COVERS.getOrDefault(id, cover) : cover;
    }

    private static Track summit(String slug, String title, String artist) {
        String id = "nyc-summit-" + slug;
        return new Track(new TrackRef(Source.SAMPLE, id, 0), title, artist,
                RecommendationSamples.originalAudioPath(id).orElseThrow(),
                RecommendationSamples.coverPath(id).orElse(DEFAULT_COVER), null, null, null);
    }
}
