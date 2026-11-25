package com.qingfeng.music.server.operations;

import com.qingfeng.music.infrastructure.persistence.operations.JdbcEditorialRepository;
import com.qingfeng.music.operations.EditorialCatalog;
import com.qingfeng.music.operations.EditorialService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
    private EditorialService service;
    private boolean available;

    @BeforeEach void database() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:ops_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("db/operations/V1__editorial.sql")).execute(source);
        var repository = new JdbcEditorialRepository(new JdbcTemplate(source),
                new TransactionTemplate(new DataSourceTransactionManager(source)));
        available = true;
        var catalog = new EditorialCatalog() {
            @Override public List<Track> search(String query) { return find(SONG).stream().toList(); }
            @Override public Optional<Track> find(TrackRef ref) {
                return available && ref.equals(SONG)
                        ? Optional.of(new Track(SONG, "song", "artist", "/media/test.mp3", "/media/test.jpg", null, null, "pop"))
                        : Optional.empty();
            }
        };
        service = new EditorialService(repository, catalog, Clock.fixed(Instant.parse("2026-11-25T08:00:00Z"), ZoneOffset.UTC));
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
