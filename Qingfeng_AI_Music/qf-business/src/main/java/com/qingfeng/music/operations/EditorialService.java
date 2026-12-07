package com.qingfeng.music.operations;

import com.qingfeng.music.operations.EditorialCatalog.Banner;
import com.qingfeng.music.operations.EditorialCatalog.TrackRef;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class EditorialService {
    private static final String CAROUSEL = "discover.carousel";
    public static final String SUMMIT_PLAYLIST = "summit.new-york";
    private static final Set<String> SHARED_PUBLIC_PLACEMENTS = Set.of(
            SUMMIT_PLAYLIST, "discover.featured", "discover.vocal", "discover.genre.jazz-soul",
            "discover.genre.electronic", "discover.genre.global-pop", "discover.genre.folk", "discover.genre.rock",
            "discover.playlist.mandopop", "discover.playlist.electronic", "discover.playlist.global-pop",
            "discover.playlist.hip-hop-rnb", "discover.playlist.christmas",
            "home.trending.mandopop", "home.trending.electronic",
            "home.trending.global-pop", "home.trending.hip-hop-rnb");
    public record Layout(boolean enabled, List<TrackRef> items, List<TrackRef> publicItems) {
        public Layout(boolean enabled, List<TrackRef> items) { this(enabled, items, null); }
    }
    public record Placement(String key, long revision, long publishedVersion, Layout draft) {}
    public record Release(String key, long version, String actor, Instant publishedAt, Layout layout,
                          Long restoredFrom, UUID requestId, long expectedRevision, long expectedVersion) {}
    public record Slot(boolean enabled, long version, List<EditorialCatalog.Track> tracks, Instant evaluatedAt, Instant nextChangeAt) {}

    public record ReviewEntry(TrackRef ref, String title, String audio, String cover, String jump, boolean visible) {}
    public record AudienceReview(List<ReviewEntry> entries, boolean fallback, boolean empty) {}
    public record PublicationReview(long publishedVersion, Long targetVersion, boolean enabled, Instant checkedAt,
                                    AudienceReview invited, AudienceReview guest, String error) {
        public boolean requiresEmptyConfirmation() {
            return (invited != null && invited.empty()) || (guest != null && guest.empty());
        }
    }

    public static final class Rejected extends RuntimeException {
        private final boolean conflict;
        public Rejected(boolean conflict, String message) {
            super(message);
            this.conflict = conflict;
        }
        public boolean conflict() { return conflict; }
    }

    private final EditorialRepository store;
    private final EditorialCatalog catalog;
    private final Clock clock;

    public EditorialService(EditorialRepository store, EditorialCatalog catalog, Clock clock) {
        this.store = store;
        this.catalog = catalog;
        this.clock = clock;
    }

    public List<Placement> placements() { return store.list(); }

    public Slot preview(Placement placement) { return resolve(placement.draft(), placement.publishedVersion(), null); }

    public Map<String, Slot> published(String surface) { return published(surface, false); }

    public Map<String, Slot> published(String surface, boolean publicAudience) {
        if (!supportsSurface(surface)) throw invalid("展示页面无效");
        var now = clock.instant();
        return store.list().stream()
                .filter(row -> row.key().startsWith(surface + ".") && row.publishedVersion() > 0)
                .filter(row -> !publicAudience || isPublicPlacement(row.key()))
                .map(row -> store.release(row.key(), row.publishedVersion()).orElseThrow())
                .flatMap(release -> Stream.ofNullable(visibleLayout(release, publicAudience))
                        .map(layout -> Map.entry(release.key(), resolve(layout, release.version(),
                                CAROUSEL.equals(release.key()) ? now : null))))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public static boolean supportsSurface(String surface) {
        return "home".equals(surface) || "discover".equals(surface) || "summit".equals(surface);
    }

    private static Layout visibleLayout(Release release, boolean publicAudience) {
        if (!publicAudience || SHARED_PUBLIC_PLACEMENTS.contains(release.key())) return release.layout();
        return CAROUSEL.equals(release.key()) ? publicLayout(release.layout()) : null;
    }

    private static boolean isPublicPlacement(String key) {
        return CAROUSEL.equals(key) || SHARED_PUBLIC_PLACEMENTS.contains(key);
    }

    private static boolean isPublicRelease(TrackRef ref) {
        return ref.source() == EditorialCatalog.Source.PUBLIC_RELEASE;
    }

    private static Layout publicLayout(Layout layout) {
        if (layout.publicItems() != null) return new Layout(layout.enabled(), layout.publicItems());
        // Older releases can still use the original public ranking until a public snapshot is available.
        return !layout.enabled() || layout.items().isEmpty() ? new Layout(layout.enabled(), List.of()) : null;
    }

    public UUID uploadBanner(String actor, byte[] image) {
        UUID id = UUID.randomUUID();
        store.insertBanner(id, actor, clock.instant(), image);
        return id;
    }

    public Optional<byte[]> banner(UUID id, boolean publishedOnly) {
        return banner(id, publishedOnly, false);
    }

    public Optional<byte[]> banner(UUID id, boolean publishedOnly, boolean publicAudience) {
        if (publishedOnly) {
            var now = clock.instant();
            boolean visible = store.list().stream().filter(row -> row.publishedVersion() > 0)
                    .filter(row -> !publicAudience || isPublicPlacement(row.key()))
                    .flatMap(row -> store.release(row.key(), row.publishedVersion()).stream())
                    .filter(release -> release.layout().enabled())
                    .flatMap(release -> CAROUSEL.equals(release.key())
                            ? bannerItems(release.layout(), publicAudience) : release.layout().items().stream())
                    .anyMatch(ref -> (id.equals(ref.coverImage()) || (ref.banner() != null && ref.banner().uses(id)))
                            && visibleAt(ref, now) && catalog.find(ref).isPresent());
            if (!visible) return Optional.empty();
        }
        return store.banner(id);
    }

    private static Stream<TrackRef> bannerItems(Layout layout, boolean publicAudience) {
        var publicItems = layout.publicItems() == null ? Stream.<TrackRef>empty() : layout.publicItems().stream();
        return publicAudience ? publicItems : Stream.concat(layout.items().stream(), publicItems);
    }

    public record UploadUsage(String key, boolean draft, boolean published, long publishedVersion) {}

    public List<UploadUsage> uploadedTrackUsage(UUID id) {
        return store.list().stream().flatMap(row -> {
            boolean draft = referencesUpload(row.draft(), id);
            boolean published = row.publishedVersion() > 0 && store.release(row.key(), row.publishedVersion())
                    .map(release -> referencesUpload(release.layout(), id)).orElse(false);
            return draft || published ? Stream.of(new UploadUsage(row.key(), draft, published, row.publishedVersion()))
                    : Stream.<UploadUsage>empty();
        }).toList();
    }

    private static boolean referencesUpload(Layout layout, UUID id) {
        return bannerItems(layout, false).anyMatch(ref -> isUpload(ref, id));
    }

    private static boolean isUpload(TrackRef ref, UUID id) {
        return ref.source() == EditorialCatalog.Source.UPLOADED && ref.id().equals(id.toString());
    }

    public boolean uploadedTrackVisible(UUID id, boolean publicAudience) {
        var now = clock.instant();
        return store.list().stream().filter(row -> row.publishedVersion() > 0)
                .filter(row -> !publicAudience || isPublicPlacement(row.key()))
                .flatMap(row -> store.release(row.key(), row.publishedVersion()).stream())
                .map(release -> visibleLayout(release, publicAudience))
                .filter(layout -> layout != null && layout.enabled())
                .flatMap(layout -> layout.items().stream())
                .anyMatch(ref -> isUpload(ref, id) && visibleAt(ref, now));
    }

    public List<Release> history(String key, int page) {
        var releases = store.history(key, page);
        if (page != 0) return releases;
        return store.release(key, 0).map(base -> java.util.stream.Stream.concat(releases.stream(),
                java.util.stream.Stream.of(base)).toList()).orElse(releases);
    }

    public Placement importBaseline(String key, long revision, Layout original, String actor) {
        return store.edit(key, current -> {
            checkVersion(current, revision, 0L);
            if (store.release(key, 0).isPresent()) throw conflict("接管前快照已保存，请重新加载");
            var layout = validate(key, original);
            store.insert(new Release(key, 0, actor, clock.instant(), layout, null, UUID.randomUUID(), revision, 0));
            var updated = new Placement(key, revision + 1, 0, layout);
            store.save(updated);
            return updated;
        });
    }

    public Placement save(String key, long revision, long published, Layout draft) {
        return store.edit(key, current -> {
            checkVersion(current, revision, published);
            var next = draft != null && draft.publicItems() == null && current.draft().publicItems() != null
                    ? new Layout(draft.enabled(), draft.items(), current.draft().publicItems()) : draft;
            var updated = new Placement(key, revision + 1, published, validate(key, next));
            store.save(updated);
            return updated;
        });
    }

    public PublicationReview checkPublication(String key, long revision, long published, Long restoreVersion) {
        if (!checksPublication(key)) throw invalid("此栏目暂未启用发布检查");
        var current = store.list().stream().filter(row -> row.key().equals(key)).findFirst()
                .orElseThrow(() -> invalid("栏目不存在"));
        checkVersion(current, revision, published);
        var now = clock.instant();
        try {
            return reviewPublication(key, current, restoreVersion, now);
        } catch (Rejected error) {
            if (error.conflict()) throw error;
            return new PublicationReview(published, restoreVersion, false, now, null, null, error.getMessage());
        }
    }

    private PublicationReview reviewPublication(String key, Placement current, Long restoreVersion, Instant now) {
        var layout = validate(key, publicationLayout(key, current, restoreVersion));
        return reviewLayout(key, current.publishedVersion(), restoreVersion, layout, now);
    }

    private PublicationReview reviewLayout(String key, long published, Long target, Layout layout, Instant now) {
        var invited = audienceReview(layout, now);
        var guest = CAROUSEL.equals(key) ? audienceReview(publicLayout(layout), now)
                : SHARED_PUBLIC_PLACEMENTS.contains(key) ? audienceReview(layout, now) : null;
        return new PublicationReview(published, target, layout.enabled(), now, invited, guest, null);
    }

    private AudienceReview audienceReview(Layout layout, Instant now) {
        if (layout == null) return new AudienceReview(List.of(), true, false);
        var entries = layout.items().stream().map(ref -> {
            var track = catalog.find(ref).map(item -> displayTrack(ref, item))
                    .orElseThrow(() -> invalid("曲目 " + ref.id() + " 已不可用"));
            if (layout.enabled() && (track.audio() == null || track.audio().isBlank()))
                throw invalid("《" + track.title() + "》缺少音频地址");
            if (layout.enabled() && (track.cover() == null || track.cover().isBlank()) && ref.artwork() == null
                    && (ref.banner() == null || ref.banner().desktopImage() == null))
                throw invalid("《" + track.title() + "》缺少封面或桌面轮播图");
            var jump = ref.source() == EditorialCatalog.Source.PUBLIC_RELEASE
                    ? "/discover/songs/" + ref.id() + "/" + ref.version() : null;
            if (ref.banner() != null && ref.banner().jump() == EditorialCatalog.Jump.URL) jump = ref.banner().url();
            return new ReviewEntry(ref, track.title(), track.audio(), track.cover(), jump, layout.enabled() && visibleAt(ref, now));
        }).toList();
        return new AudienceReview(entries, false, entries.stream().noneMatch(ReviewEntry::visible));
    }

    private static boolean checksPublication(String key) {
        return isPublicPlacement(key);
    }

    private Layout publicationLayout(String key, Placement current, Long restoreVersion) {
        if (current.publishedVersion() == 0 && store.release(key, 0).isEmpty())
            throw invalid("请先导入前台现有内容，保存接管前快照");
        if (restoreVersion == null) return current.draft();
        return store.release(key, restoreVersion).orElseThrow(() -> invalid("历史版本不存在")).layout();
    }

    public Release publish(String key, long revision, long published, UUID requestId, String actor, Long restoreVersion,
                           boolean confirmEmpty) {
        return store.edit(key, current -> {
            var previous = store.request(key, requestId);
            if (previous.isPresent()) {
                var saved = previous.get();
                if (!saved.actor().equals(actor) || !java.util.Objects.equals(saved.restoredFrom(), restoreVersion)
                        || saved.expectedRevision() != revision || saved.expectedVersion() != published)
                    throw conflict("发布请求已被使用");
                return saved;
            }
            checkVersion(current, revision, published);
            var checked = validate(key, publicationLayout(key, current, restoreVersion));
            var now = clock.instant();
            boolean empty = checksPublication(key)
                    ? reviewLayout(key, published, restoreVersion, checked, now).requiresEmptyConfirmation()
                    : !checked.enabled() || checked.items().stream().noneMatch(ref -> visibleAt(ref, now));
            if (empty && !confirmEmpty)
                throw invalid("发布后至少一种访问方式当前时段无展示内容，请检查后确认");
            var release = new Release(key, published + 1, actor, now, checked, restoreVersion,
                    requestId, revision, published);
            store.insert(release);
            store.save(new Placement(key, revision + 1, release.version(), current.draft()));
            return release;
        });
    }

    /** Explicitly repair one unavailable recording reference; never follow later versions during public reads. */
    public Release repairReference(String key, long revision, long published, UUID requestId, String actor,
                                   String songId, long fromVersion, long toVersion) {
        if (!isPublicPlacement(key) || published < 1 || requestId == null || songId == null
                || fromVersion < 1 || toVersion <= fromVersion)
            throw invalid("请指定已发布栏目及同一歌曲的旧版和有效新版");
        return store.edit(key, current -> {
            var original = store.release(key, published).orElseThrow(() -> invalid("原发布版本不存在"));
            boolean matches = bannerItems(original.layout(), false).anyMatch(ref -> matchesReference(ref, songId, fromVersion));
            if (!matches) throw invalid("原发布版本未引用指定歌曲旧版");
            var repaired = replaceReference(original.layout(), songId, fromVersion, toVersion);
            var previous = store.request(key, requestId);
            if (previous.isPresent()) {
                var saved = previous.get();
                if (!saved.actor().equals(actor) || saved.restoredFrom() != null || saved.expectedRevision() != revision
                        || saved.expectedVersion() != published || !saved.layout().equals(repaired))
                    throw conflict("修复请求已被使用");
                return saved;
            }
            checkVersion(current, revision, published);
            if (bannerItems(original.layout(), false).filter(ref -> matchesReference(ref, songId, fromVersion))
                    .anyMatch(ref -> catalog.find(ref).isPresent()))
                throw invalid("原歌曲版本仍可推荐，请通过普通发布流程更换录音");
            var checked = validate(key, repaired);
            var now = clock.instant();
            if (reviewLayout(key, published, null, checked, now).requiresEmptyConfirmation())
                throw invalid("修复后栏目无展示内容，请通过普通发布流程确认");
            var release = new Release(key, published + 1, actor, now, checked, null, requestId, revision, published);
            store.insert(release);
            // Keep all unrelated, unpublished edits while replacing this exact stale reference, if present.
            var draft = replaceReference(current.draft(), songId, fromVersion, toVersion);
            store.save(new Placement(key, revision + 1, release.version(), draft));
            return release;
        });
    }

    private static boolean matchesReference(TrackRef ref, String songId, long version) {
        return isPublicRelease(ref) && ref.id().equals(songId) && ref.version() == version;
    }

    private static Layout replaceReference(Layout layout, String songId, long fromVersion, long toVersion) {
        return new Layout(layout.enabled(), replaceReference(layout.items(), songId, fromVersion, toVersion),
                layout.publicItems() == null ? null : replaceReference(layout.publicItems(), songId, fromVersion, toVersion));
    }

    private static List<TrackRef> replaceReference(List<TrackRef> refs, String songId, long fromVersion, long toVersion) {
        return refs.stream().map(ref -> matchesReference(ref, songId, fromVersion)
                ? new TrackRef(ref.source(), ref.id(), toVersion, ref.group(), ref.artwork(), ref.banner(),
                        ref.displayTitle(), ref.coverImage()) : ref).toList();
    }

    private Slot resolve(Layout layout, long version, Instant now) {
        var tracks = layout.enabled() ? layout.items().stream().flatMap(ref -> catalog.find(ref).stream()
                .map(track -> displayTrack(ref, track))).toList() : List.<EditorialCatalog.Track>of();
        if (now == null) return new Slot(layout.enabled(), version, tracks, null, null);
        var next = tracks.stream().map(track -> track.ref().banner()).filter(Objects::nonNull)
                .flatMap(banner -> Stream.of(banner.startsAt(), banner.endsAt()))
                .filter(at -> at != null && at.isAfter(now)).min(Comparator.naturalOrder()).orElse(null);
        return new Slot(layout.enabled(), version, tracks.stream().filter(track -> visibleAt(track.ref(), now)).toList(), now, next);
    }

    private static EditorialCatalog.Track displayTrack(TrackRef ref, EditorialCatalog.Track track) {
        String title = ref.displayTitle() == null ? track.title() : ref.displayTitle();
        String cover = ref.coverImage() == null ? track.cover() : "/api/public/editorial/banner-images/" + ref.coverImage();
        return new EditorialCatalog.Track(ref, title, track.artist(), track.audio(), cover,
                track.artistId(), track.coverVersion(), track.genre(), track.lyrics(), track.counts());
    }

    private static boolean visibleAt(TrackRef ref, Instant now) {
        return ref.banner() == null || ref.banner().visibleAt(now);
    }

    private Layout validate(String key, Layout layout) {
        if (layout == null || layout.items() == null) throw invalid("请提供栏目配置");
        validateItems(key, layout.items());
        if (layout.publicItems() != null) {
            if (!CAROUSEL.equals(key)) throw invalid("公开轮播配置只适用于广场轮播");
            validateItems(key, layout.publicItems());
            if (!layout.publicItems().stream().allMatch(EditorialService::isPublicRelease))
                throw invalid("公开轮播只支持已公开发布的歌曲");
        }
        return new Layout(layout.enabled(), List.copyOf(layout.items()),
                layout.publicItems() == null ? null : List.copyOf(layout.publicItems()));
    }

    private void validateItems(String key, List<TrackRef> items) {
        int limit = key.equals("discover.featured") ? 7 : key.equals("discover.carousel") ? 10 : 64;
        if (items.size() > limit) throw invalid("曲目超过栏目容量");
        var ids = new HashSet<String>();
        for (var ref : items) {
            if (ref == null || ref.source() == null || ref.id() == null
                    || !ref.id().matches("[a-zA-Z0-9-]{1,64}") || ref.version() < 0
                    || (ref.source() != EditorialCatalog.Source.PUBLIC_RELEASE && ref.version() != 0)
                    || (ref.source() == EditorialCatalog.Source.PUBLIC_RELEASE && ref.version() == 0))
                throw invalid("歌曲引用无效");
            if (ref.group() != null && (!key.startsWith("discover.genre.") || !List.of("square", "wide").contains(ref.group())))
                throw invalid("歌曲展示分组无效");
            if (ref.artwork() != null && (!"discover.carousel".equals(key)
                    || !ref.artwork().matches("walked-far|mascot|prayer|christmas|slot-[0-4]")))
                throw invalid("轮播横幅引用无效");
            if (ref.banner() != null) validateBanner(key, ref);
            String title = ref.displayTitle();
            if (title != null && (title.isBlank() || title.length() > 200 || title.chars().anyMatch(Character::isISOControl)))
                throw invalid("展示名称须为 1 至 200 个字符");
            if (ref.coverImage() != null && !store.hasBanner(ref.coverImage()))
                throw invalid("封面图片不存在，请重新上传");
            String group = "wide".equals(ref.group()) ? "wide" : "default";
            if (!ids.add(ref.source() + ":" + ref.id() + ":" + group)) throw invalid("同一展示分组不能重复添加歌曲");
            var track = catalog.find(ref).orElseThrow(() -> invalid("曲目 " + ref.id() + " 已不可推荐，请移出后重试"));
            if (SUMMIT_PLAYLIST.equals(key) && ref.source() == EditorialCatalog.Source.SAMPLE
                    && (track.audio() == null || !track.audio().startsWith("/media/recommendations/nyc-summit-")))
                throw invalid("峰会歌单只支持公开作品、峰会曲目和运营上传");
        }
    }

    private void validateBanner(String key, TrackRef ref) {
        if (!CAROUSEL.equals(key)) throw invalid("横幅设置只适用于广场轮播");
        Banner banner = ref.banner();
        if (banner.startsAt() != null && banner.endsAt() != null && !banner.startsAt().isBefore(banner.endsAt()))
            throw invalid("结束时间须晚于开始时间");
        if (banner.jump() == EditorialCatalog.Jump.SONG && ref.source() != EditorialCatalog.Source.PUBLIC_RELEASE)
            throw invalid("请选择已公开发布的歌曲，才能跳转到歌曲详情");
        if (banner.jump() == EditorialCatalog.Jump.URL ? !safeUrl(banner.url()) : banner.url() != null)
            throw invalid("请输入站内路径或可访问的 HTTPS 链接");
        if (Stream.of(banner.desktopImage(), banner.mobileImage()).filter(Objects::nonNull).distinct()
                .anyMatch(id -> !store.hasBanner(id))) throw invalid("横幅图片不存在，请重新上传");
    }

    private static boolean safeUrl(String value) {
        if (value == null || value.length() > 500 || value.indexOf('\\') >= 0) return false;
        try {
            URI uri = URI.create(value);
            if (uri.getScheme() != null)
                return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
            String path = uri.getPath();
            return uri.getRawAuthority() == null && value.startsWith("/") && path != null
                    && !path.startsWith("//") && path.indexOf('\\') < 0 && path.chars().noneMatch(Character::isISOControl);
        } catch (IllegalArgumentException error) { return false; }
    }

    private static void checkVersion(Placement current, long revision, long published) {
        if (current.revision() != revision || current.publishedVersion() != published)
            throw conflict("栏目版本已变化，请重新加载后再操作");
    }

    public static Rejected invalid(String message) { return new Rejected(false, message); }
    private static Rejected conflict(String message) { return new Rejected(true, message); }
}
