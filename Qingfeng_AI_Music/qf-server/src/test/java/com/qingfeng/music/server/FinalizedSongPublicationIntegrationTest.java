package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.application.MediaService;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.artist.FinalizedSongPublication;
import com.qingfeng.music.server.moderation.ImageModerationGateway;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Kind;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Result;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Status;
import com.qingfeng.music.server.moderation.ImageModerationWorkflow;
import com.qingfeng.music.work.api.WorkApi;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.jdbc.Sql;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ActiveProfiles("test")
@Import(GenerationSubmissionIntegrationTest.Providers.class)
@Sql(scripts = {"/db/migration/V60__song_finalization.sql", "/db/migration/V61__image_moderation.sql"},
        statements = "CREATE TABLE membership_period(owner_id VARCHAR(36),starts_at TIMESTAMP(6),ends_at TIMESTAMP(6))",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:finalized_publication;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.generation.enabled=true", "qingfeng.image-review.enabled=true", "qingfeng.membership.access-enabled=true"
})
class FinalizedSongPublicationIntegrationTest {
    @MockitoBean ImageModerationGateway gateway;
    @Autowired IdentityApi identity;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired GenerationApi generation;
    @Autowired MediaService media;
    @Autowired ArtistProfileService artists;
    @Autowired ImageModerationWorkflow images;
    @Autowired FinalizedSongPublication publications;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean CoverApi covers;
    @Autowired JdbcTemplate db;

    @Test void publishesOnceAndRequiresTheExactPreviousReleaseWhenReplacing() throws Exception {
        var song = song();
        var v1 = recording(song);
        var firstConfirmation = confirmation(null);
        var first = publish(song, v1, firstConfirmation);
        assertEquals("Test title", first.asset().finalizedTitle());
        assertTrue(first.publication().song().onDiscover());
        assertEquals(v1.id(), first.publication().song().assetId());
        assertNull(first.intent());
        assertEquals(first.publication().song(), publish(song, v1, firstConfirmation).publication().song());
        assertEquals("SENT", db.queryForObject("SELECT state FROM task_event_outbox WHERE id=?", String.class, firstConfirmation.requestId()));

        var v2 = recording(song);
        assertEquals("ARTIST_RELEASE_CHANGED", assertThrows(DomainException.class,
                () -> publish(song, v2, confirmation(null))).code());
        assertTrue(media.get(song.owner(), song.work().id(), v2.id()).awaitingFinalization());
        var replacement = publish(song, v2, confirmation(first.publication().song()));
        assertTrue(replacement.publication().song().onDiscover());
        assertEquals(v2.id(), replacement.publication().song().assetId());
        assertTrue(replacement.publication().song().version() > first.publication().song().version());
        assertEquals("Test title", media.get(song.owner(), song.work().id(), v1.id()).finalizedTitle());
    }

    @Test void approvalPublishesOnlyTheConfirmedVersionAndApprovedCover() throws Exception {
        var song = song();
        var v1 = recording(song);
        var first = publish(song, v1, confirmation(null)).publication().song();
        var v2 = recording(song);
        String review = pendingCover(song);
        var result = publish(song, v2, confirmation(first));
        assertEquals("WAITING_COVER", result.intent().state());
        assertEquals("Test title", result.asset().finalizedTitle());
        assertEquals(first, result.publication().song());
        assertEquals("IMAGE_REVIEW_PENDING", assertThrows(DomainException.class, () ->
                artists.publishEverywhere(song.owner(), song.work().id(), v2.id(), null, "Test title", null)).code());

        images.decide(review, true, "operator", "");
        var published = artists.selection(song.owner(), song.work().id()).song();
        assertTrue(published.onDiscover());
        assertEquals(v2.id(), published.assetId());
        assertNotNull(published.coverId());
        assertEquals(covers.state(song.owner(), song.work().id()).currentCoverId(), published.coverId());
        assertNull(publications.status(song.owner(), song.work().id()));
    }

    @Test void retriesPublicationAfterTheApprovedCoverCouldNotBeSelected() throws Exception {
        var song = song();
        var v1 = recording(song);
        String review = pendingCover(song);
        var confirmation = confirmation(null);
        assertEquals("WAITING_COVER", publish(song, v1, confirmation).intent().state());
        org.mockito.Mockito.doThrow(new org.springframework.dao.TransientDataAccessResourceException("offline retry"))
                .doCallRealMethod().when(covers).select(eq(song.owner()), eq(song.work().id()), anyString(), anyLong());

        images.decide(review, true, "operator", "");
        assertEquals("PUBLISH_QUEUED", publications.status(song.owner(), song.work().id()).state());
        assertNull(artists.selection(song.owner(), song.work().id()).song());
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(publications, "processReady");
        assertNull(artists.selection(song.owner(), song.work().id()).song());

        db.update("UPDATE task_event_outbox SET next_attempt_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",
                confirmation.requestId());
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(publications, "processReady");
        var publication = artists.selection(song.owner(), song.work().id()).song();
        assertEquals(v1.id(), publication.assetId());
        assertTrue(publication.onDiscover());
        assertEquals(covers.state(song.owner(), song.work().id()).currentCoverId(), publication.coverId());
        assertNull(publications.status(song.owner(), song.work().id()));
        assertEquals(1, db.queryForObject("SELECT attempts FROM task_event_outbox WHERE id=?", Integer.class,
                confirmation.requestId()));
    }

    @Test void rejectionAndCancellationKeepTheRecordingPrivate() throws Exception {
        var song = song();
        var v1 = recording(song);
        String review = pendingCover(song);
        assertEquals("WAITING_COVER", publish(song, v1, confirmation(null)).intent().state());
        images.decide(review, false, "operator", "");
        assertEquals("COVER_REJECTED", publications.status(song.owner(), song.work().id()).state());
        assertNull(artists.selection(song.owner(), song.work().id()).song());
        assertTrue(covers.state(song.owner(), song.work().id()).assets().isEmpty());
        assertFalse(media.get(song.owner(), song.work().id(), v1.id()).awaitingFinalization());

        String next = pendingCover(song);
        var waiting = publish(song, v1, confirmation(null)).intent();
        assertEquals("WAITING_COVER", waiting.state());
        publications.cancel(identity.create().creatorId(), song.work().id(), waiting.requestId());
        assertEquals(waiting, publications.status(song.owner(), song.work().id()));
        publications.finalizePrivately(song.owner(), song.work().id(), v1.id(), v1.versionNumber(), song.work().version(), "Test title");
        images.decide(next, true, "operator", "");
        assertNull(artists.selection(song.owner(), song.work().id()).song());
        assertNull(publications.status(song.owner(), song.work().id()));
    }

    @Test void switchingAnUploadDoesNotTransferConsentToTheNewCover() throws Exception {
        var song = song();
        var v1 = recording(song);
        String oldReview = pendingCover(song);
        assertEquals("WAITING_COVER", publish(song, v1, confirmation(null)).intent().state());
        String newReview = pendingCover(song);
        assertNotEquals(oldReview, newReview);
        assertEquals("COVER_CHANGED", publications.status(song.owner(), song.work().id()).state());
        images.decide(newReview, true, "operator", "");
        assertNull(artists.selection(song.owner(), song.work().id()).song());
        assertEquals(v1.id(), publish(song, v1, confirmation(null)).publication().song().assetId());
    }

    private record Song(String owner, WorkApi.Work work, String revision) {}

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nonmemberCanPublishDirectlyOrAfterFinalizingPrivately(boolean finalizePrivatelyFirst) throws Exception {
        var song = song();
        db.update("DELETE FROM membership_period WHERE owner_id=?", song.owner());
        var asset = recording(song);
        assertEquals("MEMBERSHIP_REQUIRED", assertThrows(DomainException.class, () ->
                lyrics.save(song.owner(), song.work().id(), song.work().version(), "Test title", "Edited lyrics")).code());
        assertThrows(DomainException.class, () -> publications.finalizePrivately(identity.create().creatorId(),
                song.work().id(), asset.id(), asset.versionNumber(), song.work().version(), "Test title"));
        if (finalizePrivatelyFirst) {
            assertEquals("Test title", publications.finalizePrivately(song.owner(), song.work().id(), asset.id(),
                    asset.versionNumber(), song.work().version(), "Test title").finalizedTitle());
            assertNull(artists.selection(song.owner(), song.work().id()).song());
        }
        var release = publish(song, asset, confirmation(null)).publication().song();
        assertTrue(release.onDiscover());
        assertEquals(asset.id(), release.assetId());
    }

    private Song song() {
        String owner = identity.create().creatorId();
        db.update("INSERT INTO membership_period(owner_id,starts_at,ends_at) VALUES(?,CURRENT_TIMESTAMP,DATEADD(DAY,1,CURRENT_TIMESTAMP))", owner);
        db.update("""
                INSERT INTO creator_oidc_identity(subject_hash,creator_id,display_name,created_at,updated_at)
                VALUES(?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, UUID.randomUUID().toString(), owner, "Test artist");
        var work = works.create(owner, new WorkApi.Draft("", "", "Story", "", "民谣", "Test title"));
        var revision = lyrics.save(owner, work.id(), work.version(), "Test title", "[Verse]\nThe first tide");
        lyrics.confirm(owner, work.id(), revision.id());
        return new Song(owner, work, revision.id());
    }

    private com.qingfeng.music.media.api.MediaApi.Asset recording(Song song) throws Exception {
        var task = generation.submit(song.owner(), song.work().id(), song.revision(), UUID.randomUUID().toString());
        var id = media.store(task.id(), task.workId(), new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        db.update("UPDATE generation_task SET status='SUCCEEDED',asset_id=? WHERE id=?", id, task.id());
        return media.get(song.owner(), song.work().id(), id);
    }

    private FinalizedSongPublication.Confirmation confirmation(ArtistProfileService.Release previous) {
        return new FinalizedSongPublication.Confirmation(UUID.randomUUID().toString(),
                previous == null ? null : previous.assetId(), previous == null ? null : previous.version(), "Test artist");
    }

    private FinalizedSongPublication.Result publish(Song song, com.qingfeng.music.media.api.MediaApi.Asset asset,
            FinalizedSongPublication.Confirmation confirmation) {
        return publications.confirm(song.owner(), song.work().id(), asset.id(), asset.versionNumber(),
                song.work().version(), "Test title", confirmation);
    }

    private String pendingCover(Song song) throws Exception {
        when(gateway.check(eq(Kind.SONG_COVER), any(), anyString())).thenReturn(new Result(Status.PENDING, "fixture", ""));
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB), "png", bytes);
        var file = new MockMultipartFile("file", "cover.png", "image/png", bytes.toByteArray());
        assertEquals("IMAGE_REVIEW_PENDING", assertThrows(DomainException.class,
                () -> images.uploadSongCover(song.owner(), song.work().id(), file)).code());
        return images.pending(100).stream().filter(review -> review.target().equals(song.work().id()))
                .findFirst().orElseThrow().id();
    }
}
