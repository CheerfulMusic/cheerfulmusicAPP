package com.qingfeng.music.server.operations;

import com.qingfeng.music.infrastructure.persistence.operations.JdbcEditorialRepository;
import com.qingfeng.music.operations.EditorialCatalog;
import com.qingfeng.music.operations.EditorialService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class EditorialPersistenceTest {
    private static final String SLOT = "discover.featured";
    private static final EditorialCatalog.TrackRef SONG = new EditorialCatalog.TrackRef(EditorialCatalog.Source.SAMPLE, "song", 0);
    private static final EditorialCatalog.TrackRef PUBLIC = new EditorialCatalog.TrackRef(EditorialCatalog.Source.PUBLIC_RELEASE, "public-song", 1);
    private static final EditorialCatalog.TrackRef PUBLIC_EXTRA =
            new EditorialCatalog.TrackRef(EditorialCatalog.Source.PUBLIC_RELEASE, "old-lane-lamp", 2, null, "slot-4", null);
    private static final EditorialCatalog.TrackRef UPLOAD = new EditorialCatalog.TrackRef(
            EditorialCatalog.Source.UPLOADED, "11111111-1111-4111-8111-111111111111", 0);
    private static final Instant NOW = Instant.parse("2026-11-25T08:00:00Z");
    private EditorialService service;
    private JdbcEditorialRepository repository;
    private JdbcTemplate db;
    private EditorialCatalog catalog;
    private boolean available;
    private final java.util.Set<String> hiddenVersions = new java.util.HashSet<>();

    @BeforeEach void database() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:ops_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("db/operations/V1__editorial.sql"),
                new ClassPathResource("db/operations/V2__carousel_banner_images.sql"),
                new ClassPathResource("db/operations/V11__vocal_placement.sql")).execute(source);
        db = new JdbcTemplate(source);
        repository = new JdbcEditorialRepository(db,
                new TransactionTemplate(new DataSourceTransactionManager(source)));
        available = true;
        catalog = new EditorialCatalog() {
            @Override public List<Track> search(String query) { return find(SONG).stream().toList(); }
            @Override public Optional<Track> find(TrackRef ref) {
                return available && !hiddenVersions.contains(ref.id() + ":" + ref.version())
                        && (ref.id().equals(SONG.id()) || ref.id().equals(PUBLIC.id()) || ref.id().equals(PUBLIC_EXTRA.id()) || ref.id().equals(UPLOAD.id()))
                        ? Optional.of(new Track(ref, "song", "artist", "/media/test.mp3", "/media/test.jpg", null, null, "pop"))
                        : Optional.empty();
            }
        };
        service = at(NOW);
    }

    private EditorialService at(Instant now) {
        return new EditorialService(repository, catalog, Clock.fixed(now, ZoneOffset.UTC));
    }

    private EditorialService.Placement publishedReference() {
        var base = service.importBaseline(SLOT, 0, new EditorialService.Layout(true, List.of(PUBLIC, SONG)), "employee");
        service.publish(SLOT, base.revision(), 0, UUID.randomUUID(), "employee", null, false);
        return service.placements().stream().filter(row -> row.key().equals(SLOT)).findFirst().orElseThrow();
    }

    @Test void explicitlyRepairsOnlyTheStaleReferenceAndPreservesHistoryAndUnpublishedDraft() {
        var current = publishedReference();
        var draftOnly = new EditorialCatalog.TrackRef(SONG.source(), SONG.id(), 0, null, null, null, "未发布的改动", null);
        var draft = service.save(SLOT, current.revision(), 1, new EditorialService.Layout(true, List.of(draftOnly, PUBLIC)));
        var original = repository.release(SLOT, 1).orElseThrow();
        hiddenVersions.add(PUBLIC.id() + ":1");
        assertEquals(List.of(SONG), service.published("discover", true).get(SLOT).tracks().stream().map(EditorialCatalog.Track::ref).toList());
        var request = UUID.randomUUID();
        var repaired = service.repairReference(SLOT, draft.revision(), 1, request, "employee", PUBLIC.id(), 1, 2);
        var replacement = new EditorialCatalog.TrackRef(PUBLIC.source(), PUBLIC.id(), 2);
        assertEquals(List.of(replacement, SONG), repaired.layout().items());
        assertEquals(2, repaired.version());
        assertEquals(original, repository.release(SLOT, 1).orElseThrow());
        var after = service.placements().stream().filter(row -> row.key().equals(SLOT)).findFirst().orElseThrow();
        assertEquals(List.of(draftOnly, replacement), after.draft().items());
        assertEquals(List.of(replacement, SONG), service.published("discover", true).get(SLOT).tracks().stream().map(EditorialCatalog.Track::ref).toList());
        assertEquals(repaired, service.repairReference(SLOT, draft.revision(), 1, request, "employee", PUBLIC.id(), 1, 2));
        assertThrows(EditorialService.Rejected.class,
                () -> service.repairReference(SLOT, draft.revision(), 1, request, "employee", PUBLIC.id(), 1, 3));
        assertEquals(3, service.history(SLOT, 0).size()); // baseline plus two immutable publications
    }

    @Test void repairRejectsAnAvailableOldVersionAndAnUnavailableOrPrivateNewVersionWithoutWrites() {
        var current = publishedReference();
        assertThrows(EditorialService.Rejected.class,
                () -> service.repairReference(SLOT, current.revision(), 1, UUID.randomUUID(), "employee", PUBLIC.id(), 1, 2));
        hiddenVersions.add(PUBLIC.id() + ":1");
        hiddenVersions.add(PUBLIC.id() + ":2");
        assertThrows(EditorialService.Rejected.class,
                () -> service.repairReference(SLOT, current.revision(), 1, UUID.randomUUID(), "employee", PUBLIC.id(), 1, 2));
        assertThrows(EditorialService.Rejected.class,
                () -> service.repairReference(SLOT, current.revision(), 1, UUID.randomUUID(), "employee", "different-song", 1, 2));
        assertEquals(current, service.placements().stream().filter(row -> row.key().equals(SLOT)).findFirst().orElseThrow());
        assertEquals(2, service.history(SLOT, 0).size());
    }

    @Test void repairRejectsConcurrentEditorialChangesAndNeverAutomaticallyAdvancesOtherVersions() {
        var current = publishedReference();
        hiddenVersions.add(PUBLIC.id() + ":1");
        var next = service.save(SLOT, current.revision(), 1, new EditorialService.Layout(true, List.of(SONG)));
        var error = assertThrows(EditorialService.Rejected.class,
                () -> service.repairReference(SLOT, current.revision(), 1, UUID.randomUUID(), "employee", PUBLIC.id(), 1, 2));
        assertTrue(error.conflict());
        assertEquals(next, service.placements().stream().filter(row -> row.key().equals(SLOT)).findFirst().orElseThrow());
        var repaired = service.repairReference(SLOT, next.revision(), 1, UUID.randomUUID(), "employee", PUBLIC.id(), 1, 2);
        assertEquals(List.of(SONG), service.placements().stream().filter(row -> row.key().equals(SLOT)).findFirst().orElseThrow().draft().items());
        hiddenVersions.add(PUBLIC.id() + ":2");
        assertEquals(List.of(SONG), service.published("discover", true).get(SLOT).tracks().stream().map(EditorialCatalog.Track::ref).toList());
        assertEquals(2, repaired.layout().items().get(0).version());
    }

    @Test void newlyPublicColumnsExposeOnlyTheirExplicitlyPublishedVersionIncludingItsCoverAndAudio() {
        for (String key : List.of("discover.vocal", "discover.featured", "discover.genre.jazz-soul", "home.trending.mandopop",
                "discover.genre.electronic", "discover.genre.global-pop", "discover.genre.folk", "discover.genre.rock",
                "discover.playlist.mandopop", "discover.playlist.electronic", "discover.playlist.global-pop",
                "discover.playlist.hip-hop-rnb", "discover.playlist.christmas",
                "home.trending.electronic", "home.trending.global-pop", "home.trending.hip-hop-rnb")) {
            String surface=key.startsWith("home.")?"home":"discover";
            UUID cover=service.uploadBanner("employee",new byte[]{1,2,3});
            var song=new EditorialCatalog.TrackRef(SONG.source(),SONG.id(),SONG.version(),null,null,null,"公开歌名",cover);
            service.importBaseline(key,0,new EditorialService.Layout(true,List.of(SONG)),"employee");
            var draft=service.save(key,1,0,new EditorialService.Layout(true,List.of(song,UPLOAD)));
            assertFalse(service.published(surface,true).containsKey(key));
            assertTrue(service.banner(cover,true,true).isEmpty());
            var review=service.checkPublication(key,draft.revision(),0,null);
            assertNotNull(review.guest());assertFalse(review.guest().fallback());
            assertEquals(review.invited(),review.guest());
            service.publish(key,draft.revision(),0,UUID.randomUUID(),"employee",null,false);
            var published=service.published(surface,true).get(key);
            assertEquals(1,published.version());assertEquals(2,published.tracks().size());
            assertEquals("公开歌名",published.tracks().get(0).title());
            assertTrue(published.tracks().get(0).cover().contains(cover.toString()));
            assertFalse(published.tracks().get(1).audio().isBlank());
            assertArrayEquals(new byte[]{1,2,3},service.banner(cover,true,true).orElseThrow());
            assertTrue(service.uploadedTrackVisible(UUID.fromString(UPLOAD.id()),true));
            UUID privateCover=service.uploadBanner("employee",new byte[]{4,5});
            var nextSong=new EditorialCatalog.TrackRef(SONG.source(),SONG.id(),SONG.version(),null,null,null,"仅草稿歌名",privateCover);
            var next=service.save(key,draft.revision()+1,1,new EditorialService.Layout(true,List.of(nextSong)));
            assertEquals(published,service.published(surface,true).get(key));
            assertTrue(service.banner(privateCover,true,true).isEmpty());
            service.publish(key,next.revision(),1,UUID.randomUUID(),"employee",null,false);
            assertEquals("仅草稿歌名",service.published(surface,true).get(key).tracks().get(0).title());
            assertTrue(service.banner(cover,true,true).isEmpty());
            assertArrayEquals(new byte[]{4,5},service.banner(privateCover,true,true).orElseThrow());
        }
    }

    @Test void publicUploadsRequirePublicationAndDisappearOnDisableWhileOtherPrivateColumnsStayPrivate() {
        String key="discover.genre.jazz-soul";
        service.importBaseline(key,0,new EditorialService.Layout(true,List.of(SONG)),"employee");
        var saved=service.save(key,1,0,new EditorialService.Layout(true,List.of(UPLOAD)));
        assertFalse(service.uploadedTrackVisible(UUID.fromString(UPLOAD.id()),true));
        service.publish(key,saved.revision(),0,UUID.randomUUID(),"employee",null,false);
        assertTrue(service.uploadedTrackVisible(UUID.fromString(UPLOAD.id()),true));
        var disabled=service.save(key,saved.revision()+1,1,new EditorialService.Layout(false,List.of(UPLOAD)));
        assertTrue(service.uploadedTrackVisible(UUID.fromString(UPLOAD.id()),true));
        service.publish(key,disabled.revision(),1,UUID.randomUUID(),"employee",null,true);
        assertFalse(service.uploadedTrackVisible(UUID.fromString(UPLOAD.id()),true));
        assertTrue(service.published("discover",true).get(key).tracks().isEmpty());
        service.publish(key,disabled.revision()+1,2,UUID.randomUUID(),"employee",1L,false);
        assertTrue(service.uploadedTrackVisible(UUID.fromString(UPLOAD.id()),true));
        // A future/private placement must not become public merely by sharing a prefix.
        String privateKey="discover.private-preview";
        db.update("INSERT INTO ops_placement(placement_key,draft_payload) VALUES (?,?)",privateKey,"{\"enabled\":true,\"items\":[]}");
        service.importBaseline(privateKey,0,new EditorialService.Layout(true,List.of(SONG)),"employee");
        var privateDraft=service.save(privateKey,1,0,new EditorialService.Layout(true,List.of(SONG)));
        service.publish(privateKey,privateDraft.revision(),0,UUID.randomUUID(),"employee",null,false);
        assertFalse(service.published("discover",true).containsKey(privateKey));
        assertTrue(service.published("discover",false).containsKey(privateKey));
    }

    @Test void bannerAvailabilityIsBoundToThePublishedVersionAndItsTimeWindow() {
        String slot = "discover.carousel";
        var start = NOW.plus(Duration.ofMinutes(15));
        var end = start.plus(Duration.ofMinutes(30));
        UUID desktop = service.uploadBanner("employee", new byte[]{1, 2, 3});
        UUID mobile = service.uploadBanner("employee", new byte[]{4, 5});
        var banner = new EditorialCatalog.Banner(desktop, mobile, EditorialCatalog.Jump.SONG, null, start, end);
        var track = new EditorialCatalog.TrackRef(PUBLIC.source(), PUBLIC.id(), PUBLIC.version(), null, null, banner);
        var layout = new EditorialService.Layout(true, List.of(track), List.of(track));
        assertArrayEquals(new byte[]{1, 2, 3}, service.banner(desktop, false).orElseThrow());
        assertTrue(service.banner(desktop, true).isEmpty());

        service.importBaseline(slot, 0, new EditorialService.Layout(true, List.of(SONG)), "employee");
        var malicious = new EditorialCatalog.Banner(desktop, null, EditorialCatalog.Jump.URL, "//external.test", start, end);
        var foreign = new EditorialCatalog.TrackRef(PUBLIC.source(), PUBLIC.id(), PUBLIC.version(), null, null, malicious);
        assertThrows(EditorialService.Rejected.class, () -> service.save(slot, 1, 0, new EditorialService.Layout(true, List.of(foreign))));
        assertThrows(EditorialService.Rejected.class, () -> service.save(SLOT, 0, 0, layout));
        var saved = service.save(slot, 1, 0, layout);
        assertThrows(EditorialService.Rejected.class, () -> service.publish(slot, saved.revision(), 0,
                UUID.randomUUID(), "employee", null, false));
        service.publish(slot, saved.revision(), 0, UUID.randomUUID(), "employee", null, true);

        var pending = service.published("discover", true).get(slot);
        assertTrue(pending.tracks().isEmpty());
        assertEquals(start, pending.nextChangeAt());
        assertTrue(service.banner(mobile, true).isEmpty());
        var active = at(start).published("discover", true).get(slot);
        assertEquals(banner, active.tracks().get(0).ref().banner());
        assertEquals(end, active.nextChangeAt());
        assertArrayEquals(new byte[]{4, 5}, at(start).banner(mobile, true).orElseThrow());
        assertTrue(at(end).published("discover", true).get(slot).tracks().isEmpty());
        assertTrue(at(end).banner(desktop, true).isEmpty());

        var review = at(start).checkPublication(slot, 3, 1, 0L);
        assertNull(review.error());
        assertTrue(review.guest().fallback());
        assertFalse(review.requiresEmptyConfirmation());
        var restored = at(start).publish(slot, 3, 1, UUID.randomUUID(), "employee", 0L, false);
        assertNull(restored.layout().items().get(0).banner());
        assertTrue(at(start).published("discover", true).isEmpty());
        assertTrue(at(start).banner(desktop, true).isEmpty());
        assertArrayEquals(new byte[]{1, 2, 3}, at(start).banner(desktop, false).orElseThrow());
    }

    @Test void publishesThePublicCarouselInItsOwnOrderAndKeepsItThroughOlderDraftEditsAndRestore() {
        String slot = "discover.carousel";
        var invited = List.of(SONG, PUBLIC);
        var publicItems = List.of(PUBLIC_EXTRA, PUBLIC);
        assertThrows(EditorialService.Rejected.class, () -> service.importBaseline(slot, 0,
                new EditorialService.Layout(true, invited, List.of(SONG)), "employee"));
        var imported = service.importBaseline(slot, 0, new EditorialService.Layout(true, invited, publicItems), "employee");
        var edited = service.save(slot, imported.revision(), 0, new EditorialService.Layout(true, List.of(PUBLIC, SONG)));
        assertEquals(publicItems, edited.draft().publicItems());
        assertFalse(service.published("discover", true).containsKey(slot));
        service.publish(slot, edited.revision(), 0, UUID.randomUUID(), "employee", null, false);
        assertEquals(List.of(PUBLIC, SONG), service.published("discover").get(slot).tracks().stream().map(EditorialCatalog.Track::ref).toList());
        assertEquals(publicItems, service.published("discover", true).get(slot).tracks().stream().map(EditorialCatalog.Track::ref).toList());
        service.publish(slot, edited.revision() + 1, 1, UUID.randomUUID(), "employee", 0L, false);
        assertEquals(invited, service.published("discover").get(slot).tracks().stream().map(EditorialCatalog.Track::ref).toList());
        assertEquals(publicItems, service.published("discover", true).get(slot).tracks().stream().map(EditorialCatalog.Track::ref).toList());
    }

    @Test void publishesIdempotentlyAndRestoresAnOlderReleaseWithoutOverwritingDraft() {
        assertTrue(service.published("discover").isEmpty());
        var populated = new EditorialService.Layout(true, List.of(SONG));
        assertThrows(EditorialService.Rejected.class, () -> service.publish(SLOT, 0, 0, UUID.randomUUID(), "employee", null, true));
        var first = service.importBaseline(SLOT, 0, populated, "employee");
        assertTrue(service.published("discover").isEmpty());
        assertEquals(0L, service.history(SLOT, 0).get(0).version());
        assertThrows(EditorialService.Rejected.class, () -> service.importBaseline(SLOT, first.revision(), populated, "employee"));
        var key = UUID.randomUUID();
        var published = service.publish(SLOT, first.revision(), 0, key, "employee", null, false);
        assertEquals(published, service.publish(SLOT, first.revision(), 0, key, "employee", null, false));
        assertThrows(EditorialService.Rejected.class, () -> service.publish(SLOT, first.revision(), 0, key, "other", null, false));
        assertEquals(1L, service.published("discover").get(SLOT).version());
        assertEquals(1, service.published("discover").get(SLOT).tracks().size());

        var empty = new EditorialService.Layout(true, List.of());
        var draft = service.save(SLOT, 2, 1, empty);
        assertThrows(EditorialService.Rejected.class,
                () -> service.publish(SLOT, draft.revision(), 1, UUID.randomUUID(), "employee", null, false));
        service.publish(SLOT, draft.revision(), 1, UUID.randomUUID(), "employee", null, true);
        assertTrue(service.published("discover").get(SLOT).tracks().isEmpty());
        assertThrows(EditorialService.Rejected.class, () -> service.save(SLOT, draft.revision(), 1, populated));

        var restored = service.publish(SLOT, 4, 2, UUID.randomUUID(), "employee", 0L, false);
        assertEquals(3, restored.version());
        assertEquals(0L, restored.restoredFrom());
        assertEquals(empty, service.placements().stream().filter(item -> item.key().equals(SLOT)).findFirst().orElseThrow().draft());
        assertEquals(4, service.history(SLOT, 0).size());
        available = false;
        assertTrue(service.published("discover").get(SLOT).tracks().isEmpty());
        assertTrue(service.published("home").isEmpty());
    }
}
