package com.qingfeng.music.server.operations;

import com.qingfeng.music.cover.application.CoverFileStore;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.server.web.MediaCdnSigner;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EditorialImportRegistrationTest {
    private static final String IMPORT = "oss:imports/v1/11111111-1111-4111-8111-111111111111.mp3";
    private static final String WINNER = "oss:imports/v1/22222222-2222-4222-8222-222222222222.mp3";
    private static final String ACTOR = "uploader";
    private final UUID request = UUID.randomUUID();
    private final MediaFileStore files = mock(MediaFileStore.class);
    private final Set<String> objects = new HashSet<>();
    private final DataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:editorial_import_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate verifier = new JdbcTemplate(source);
    @TempDir Path temporary;

    @BeforeEach
    void setUp() throws IOException {
        new ResourceDatabasePopulator(new ClassPathResource("db/operations/V3__uploaded_tracks.sql"),
                new ClassPathResource("db/operations/V6__uploaded_track_library.sql")).execute(source);
        when(files.ossAvailable()).thenReturn(true);
        when(files.saveImportedToOss(any(InputStream.class), anyLong())).thenAnswer(call -> {
            objects.add(IMPORT);
            return new MediaFileStore.Saved(IMPORT, 3, "audio/mpeg", "fixture-sha");
        });
        doAnswer(call -> {
            objects.remove(call.getArgument(0, String.class));
            return null;
        }).when(files).discard(anyString());
    }

    private EditorialUploads uploads(JdbcTemplate db) {
        var cdn = new MediaCdnSigner(true, "https://media.example.test", "test-only-key", "",
                600, "0", "qingfeng/audio/", "qingfeng/covers/");
        return new EditorialUploads(db, files, mock(CoverFileStore.class), cdn, temporary, "unused");
    }

    private EditorialUploads.Song upload(EditorialUploads service) throws IOException {
        var file = new MockMultipartFile("file", "track.mp3", "audio/mpeg", new byte[]{1, 2, 3});
        return service.upload(request, ACTOR, "Song", "Artist", "", file);
    }

    private static final class FailingInsert extends JdbcTemplate {
        private final BiConsumer<String, Object[]> insert;
        private boolean attempted;
        private boolean failReadback;
        private int readbacks;

        FailingInsert(DataSource source, BiConsumer<String, Object[]> insert) {
            super(source);
            this.insert = insert;
        }

        @Override public int update(String sql, Object... args) {
            assertTrue(sql.contains("INSERT INTO ops_uploaded_track"));
            attempted = true;
            insert.accept(sql, args);
            throw new AssertionError("The simulated write must report a database error");
        }

        @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (attempted) {
                readbacks++;
                if (failReadback) throw new DataAccessResourceFailureException("Readback unavailable");
            }
            return super.query(sql, mapper, args);
        }
    }

    @Test
    void emptyReadbackDoesNotDeleteTheObjectWhileAnotherConnectionFinishesItsCommit() throws Exception {
        try (var writer = source.getConnection()) {
            writer.setAutoCommit(false);
            var outstanding = new JdbcTemplate(new SingleConnectionDataSource(writer, true));
            var db = new FailingInsert(source, (sql, args) -> {
                assertEquals(1, outstanding.update(sql, args));
                throw new DataAccessResourceFailureException("Lost acknowledgment");
            });
            assertThrows(DataAccessException.class, () -> upload(uploads(db)));
            assertTrue(db.readbacks > 0);
            assertTrue(uploads(verifier).find(request.toString()).isEmpty());
            assertEquals(Set.of(IMPORT), objects);
            writer.commit();
        }
        var recovered = uploads(verifier);
        assertEquals(IMPORT, recovered.require(request).storageKey());
        assertEquals("/qingfeng/audio/" + IMPORT.substring(4), recovered.playback(request).orElseThrow().getPath());
        assertEquals(IMPORT, upload(recovered).storageKey());
        verify(files, times(1)).saveImportedToOss(any(InputStream.class), anyLong());
        verify(files, never()).discard(anyString());
    }

    @Test
    void unavailableReadbackPreservesAnAlreadyCommittedObject() throws IOException {
        var db = new FailingInsert(source, (sql, args) -> {
            assertEquals(1, verifier.update(sql, args));
            throw new DataAccessResourceFailureException("Write response unavailable");
        });
        db.failReadback = true;
        assertThrows(DataAccessException.class, () -> upload(uploads(db)));
        assertTrue(db.readbacks > 0);
        assertEquals(IMPORT, uploads(verifier).require(request).storageKey());
        assertEquals(Set.of(IMPORT), objects);
        verify(files, never()).discard(anyString());
    }

    @Test
    void confirmedConstraintRejectionRemovesOnlyTheUnregisteredObject() throws IOException {
        var db = new FailingInsert(source, (sql, args) -> {
            Object[] invalid = args.clone();
            invalid[1] = null; // Real NOT NULL constraint on title.
            verifier.update(sql, invalid);
        });
        assertThrows(DataIntegrityViolationException.class, () -> upload(uploads(db)));
        assertTrue(uploads(verifier).find(request.toString()).isEmpty());
        verify(files).discard(IMPORT);
        assertTrue(objects.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aConcurrentWinnerSurvivesAndOnlyItsUploaderMayReuseTheRequest(boolean anotherUploader) throws IOException {
        var db = new FailingInsert(source, (sql, args) -> {
            Object[] winner = args.clone();
            winner[4] = WINNER;
            winner[5] = anotherUploader ? "other-uploader" : ACTOR;
            objects.add(WINNER);
            assertEquals(1, verifier.update(sql, winner));
            verifier.update(sql, args); // Actual duplicate primary key.
        });
        var service = uploads(db);
        if (anotherUploader) {
            assertEquals(422, assertThrows(EditorialUploads.Failure.class, () -> upload(service)).status);
        } else {
            assertEquals(WINNER, upload(service).storageKey());
        }
        assertEquals(WINNER, uploads(verifier).require(request).storageKey());
        verify(files).discard(IMPORT);
        verify(files, never()).discard(WINNER);
        assertEquals(Set.of(WINNER), objects);
    }
}
