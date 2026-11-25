package com.qingfeng.music.operations;

import com.qingfeng.music.operations.EditorialCatalog.TrackRef;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

public final class EditorialService {
    public record Layout(boolean enabled, List<TrackRef> items) {}
    public record Placement(String key, long revision, long publishedVersion, Layout draft) {}
    public record Release(String key, long version, String actor, Instant publishedAt, Layout layout,
                          Long restoredFrom, UUID requestId, long expectedRevision, long expectedVersion) {}
    public record Slot(boolean enabled, long version, List<EditorialCatalog.Track> tracks) {}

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

    public Slot preview(Placement placement) { return resolve(placement.draft(), placement.publishedVersion()); }

    public Map<String, Slot> published(String surface) {
        if (!List.of("home", "discover").contains(surface)) throw invalid("展示页面无效");
        return store.list().stream()
                .filter(row -> row.key().startsWith(surface + ".") && row.publishedVersion() > 0)
                .map(row -> store.release(row.key(), row.publishedVersion()).orElseThrow())
                .collect(Collectors.toMap(Release::key, release -> resolve(release.layout(), release.version())));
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
            var updated = new Placement(key, revision + 1, published, validate(key, draft));
            store.save(updated);
            return updated;
        });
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
            if (published == 0 && store.release(key, 0).isEmpty()) throw invalid("请先导入前台现有内容，保存接管前快照");
            var layout = restoreVersion == null ? current.draft() : store.release(key, restoreVersion)
                    .orElseThrow(() -> invalid("历史版本不存在")).layout();
            var checked = validate(key, layout);
            if ((!checked.enabled() || checked.items().isEmpty()) && !confirmEmpty)
                throw invalid("发布后该栏目将停止展示内容，请确认后再发布");
            var release = new Release(key, published + 1, actor, clock.instant(), checked, restoreVersion,
                    requestId, revision, published);
            store.insert(release);
            store.save(new Placement(key, revision + 1, release.version(), current.draft()));
            return release;
        });
    }

    private Slot resolve(Layout layout, long version) {
        var tracks = layout.enabled() ? layout.items().stream().flatMap(ref -> catalog.find(ref).stream()
                .map(track -> new EditorialCatalog.Track(ref, track.title(), track.artist(), track.audio(), track.cover(),
                        track.artistId(), track.coverVersion(), track.genre()))).toList() : List.<EditorialCatalog.Track>of();
        return new Slot(layout.enabled(), version, tracks);
    }

    private Layout validate(String key, Layout layout) {
        if (layout == null || layout.items() == null) throw invalid("请提供栏目配置");
        int limit = key.equals("discover.featured") ? 7 : key.equals("discover.carousel") ? 10 : 64;
        if (layout.items().size() > limit) throw invalid("曲目超过栏目容量");
        var ids = new HashSet<String>();
        for (var ref : layout.items()) {
            if (ref == null || ref.source() == null || ref.id() == null
                    || !ref.id().matches("[a-zA-Z0-9-]{1,64}") || ref.version() < 0
                    || (ref.source() == EditorialCatalog.Source.SAMPLE && ref.version() != 0)
                    || (ref.source() == EditorialCatalog.Source.PUBLIC_RELEASE && ref.version() == 0))
                throw invalid("歌曲引用无效");
            if (ref.group() != null && (!key.startsWith("discover.genre.") || !List.of("square", "wide").contains(ref.group())))
                throw invalid("歌曲展示分组无效");
            if (ref.artwork() != null && (!"discover.carousel".equals(key)
                    || !ref.artwork().matches("walked-far|mascot|prayer|christmas|slot-[0-4]")))
                throw invalid("轮播横幅引用无效");
            String group = "wide".equals(ref.group()) ? "wide" : "default";
            if (!ids.add(ref.source() + ":" + ref.id() + ":" + group)) throw invalid("同一展示分组不能重复添加歌曲");
            if (catalog.find(ref).isEmpty()) throw invalid("有歌曲已不可推荐，请移出后重试");
        }
        return new Layout(layout.enabled(), List.copyOf(layout.items()));
    }

    private static void checkVersion(Placement current, long revision, long published) {
        if (current.revision() != revision || current.publishedVersion() != published)
            throw conflict("栏目版本已变化，请重新加载后再操作");
    }

    public static Rejected invalid(String message) { return new Rejected(false, message); }
    private static Rejected conflict(String message) { return new Rejected(true, message); }
}
