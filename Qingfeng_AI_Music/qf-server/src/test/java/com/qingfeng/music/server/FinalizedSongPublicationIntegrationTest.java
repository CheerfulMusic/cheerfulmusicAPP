package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.application.MediaService;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.artist.FinalizedSongPublication;
import com.qingfeng.music.server.download.MusicMembershipAccess;
import com.qingfeng.music.server.moderation.ImageModerationGateway;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Kind;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Result;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Status;
import com.qingfeng.music.server.moderation.ImageModerationWorkflow;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.app.ShareController;
import com.qingfeng.music.work.api.WorkApi;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ActiveProfiles("test")
@Import(GenerationSubmissionIntegrationTest.Providers.class)
@Sql(scripts = {"/db/migration/V60__song_finalization.sql", "/db/migration/V61__image_moderation.sql", "/db/migration/V90__image_review_recovery.sql"},
        statements = "CREATE TABLE membership_period(owner_id VARCHAR(36),starts_at TIMESTAMP(6),ends_at TIMESTAMP(6))",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:finalized_publication;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.generation.enabled=true", "qingfeng.image-review.enabled=true", "qingfeng.membership.access-enabled=true"
})
class FinalizedSongPublicationIntegrationTest {
    @org.springframework.test.context.DynamicPropertySource
    static void shareEncoder(org.springframework.test.context.DynamicPropertyRegistry properties) {
        String executable = System.getenv("QF_TEST_SHARE_FFMPEG");
        if (executable != null && !executable.isBlank())
            properties.add("qingfeng.video.ffmpeg", () -> executable);
    }
    @MockitoBean ImageModerationGateway gateway;
    @Autowired IdentityApi identity;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired GenerationApi generation;
    @Autowired MediaService media;
    @Autowired ArtistProfileService artists;
    @Autowired ImageModerationWorkflow images;
    @Autowired FinalizedSongPublication publications;
    @Autowired MusicMembershipAccess membership;
    @Autowired ShareController shares;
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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void bothRenameRoutesAllowFreePublishedAndWithdrawnTitlesWithoutChangingThePublicVersion(boolean legacyRoute) throws Exception {
        var song = song();
        var recording = recording(song);
        var work = song.work().id();
        var original = publications.finalizePrivately(song.owner(), work, recording.id(),
                recording.versionNumber(), song.work().version(), "Original title");
        assertFalse(original.discoverTitleLocked());
        var renamed = legacyRoute ? publications.renameTitle(song.owner(), work, recording.id(), song.work().version(), "Original title", " New title ").asset()
                : publications.rename(song.owner(), work, recording.id(), "Original title", " New title ");
        assertEquals("New title", renamed.finalizedTitle());
        assertEquals("SONG_FINALIZATION_CONFLICT", assertThrows(DomainException.class, () ->
                publications.rename(song.owner(), work, recording.id(), "Original title", "Stale title")).code());
        publications.confirm(song.owner(), work, recording.id(), recording.versionNumber(),
                song.work().version(), "New title", confirmation(null));
        assertEquals("New title", artists.selection(song.owner(), work).song().title());
        var release = artists.selection(song.owner(), work).song();
        db.update("DELETE FROM membership_period WHERE owner_id=?", song.owner());
        assertFalse(membership.allowsMemberActions(song.owner()));
        var publicRename = legacyRoute ? publications.renameTitle(song.owner(), work, recording.id(), song.work().version(), "New title", "Public title").asset()
                : publications.rename(song.owner(), work, recording.id(), "New title", "Public title");
        assertEquals("Public title", publicRename.finalizedTitle());
        assertEquals(release.version(), artists.selection(song.owner(), work).song().version());
        artists.makePrivate(song.owner(), work);
        assertTrue(media.get(song.owner(), work, recording.id()).discoverTitleLocked());
        var withdrawnRename = legacyRoute ? publications.renameTitle(song.owner(), work, recording.id(), song.work().version(), "Public title", "Changed title").asset()
                : publications.rename(song.owner(), work, recording.id(), "Public title", "Changed title");
        assertEquals("Changed title", withdrawnRename.finalizedTitle());
        assertEquals(recording.sha256(), withdrawnRename.sha256());
        assertEquals("MEMBERSHIP_REQUIRED", assertThrows(DomainException.class, () -> works.update(song.owner(), work,
                song.work().version(), new WorkApi.Draft("", "", "Changed story", "", "", "Changed title"))).code());
    }

    @Test void legacyRenameAlsoUpdatesAProfileOnlyReleaseBeforeFirstDiscoverPublication() throws Exception {
        var song = song(); var recording = recording(song); String work = song.work().id();
        artists.save(song.owner(), "Test artist", "", null, false, null, false, null);
        publications.finalizePrivately(song.owner(), work, recording.id(), recording.versionNumber(), song.work().version(), "Original title");
        var previous = artists.publishSong(song.owner(), work, recording.id(), null, "Original title");
        var renamed = publications.renameTitle(song.owner(), work, recording.id(), song.work().version(), "Original title", "New title");
        assertEquals("New title", renamed.asset().finalizedTitle());
        var release = artists.selection(song.owner(), work).song();
        assertEquals("New title", release.title()); assertEquals(previous.version(), release.version());
        assertFalse(renamed.asset().discoverTitleLocked());
    }

    @Test void anUnfinalizedRecordingCanBeRenamedWithoutMembershipOrChangingItsMusicSettings() throws Exception {
        var song=song(); var recording=recording(song);
        db.update("DELETE FROM membership_period WHERE owner_id=?",song.owner());
        assertFalse(membership.allowsMemberActions(song.owner()));
        var renamed=publications.renameTitle(song.owner(),song.work().id(),recording.id(),song.work().version(),null,"新的歌名");
        assertEquals("新的歌名",renamed.work().title());
        assertEquals(song.work().story(),renamed.work().story());
        assertEquals(song.work().style(),renamed.work().style());
        assertEquals(song.work().version()+1,renamed.work().version());
        assertTrue(renamed.asset().awaitingFinalization());
        assertEquals(recording.sha256(),renamed.asset().sha256());
        assertEquals("WORK_VERSION_CONFLICT",assertThrows(DomainException.class,()->publications.renameTitle(
                song.owner(),song.work().id(),recording.id(),song.work().version(),null,"旧页面的歌名")).code());
        assertEquals("WORK_NOT_FOUND",assertThrows(DomainException.class,()->publications.renameTitle(
                identity.create().creatorId(),song.work().id(),recording.id(),renamed.work().version(),null,"别人的歌名")).code());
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

    @Test
    @EnabledIfEnvironmentVariable(named = "QF_TEST_SHARE_FFMPEG", matches = ".+")
    @Sql(scripts = {"/db/migration/V54__song_share_statistics.sql", "/db/optional/public_song_listening.sql"})
    void nonmemberCanGeneratePreviewAndDownloadSoundCover() throws Exception {
        var song = song();
        db.update("DELETE FROM membership_period WHERE owner_id=?", song.owner());
        assertTrue(membership.enabled());
        assertFalse(membership.allowsMemberActions(song.owner()));
        byte[] samples = new byte[16_000];
        var wave = new ByteArrayOutputStream();
        try (var audio = new AudioInputStream(new ByteArrayInputStream(samples), new AudioFormat(8000, 16, 1, true, false),
                samples.length / 2)) {
            AudioSystem.write(audio, AudioFileFormat.Type.WAVE, wave);
        }
        var asset = recording(song, wave.toByteArray());
        var owner = new CreatorPrincipal(song.owner());
        String work = song.work().id();
        publications.finalizePrivately(song.owner(), work, asset.id(), asset.versionNumber(), song.work().version(), "Test title");
        assertNotNull(shares.create(owner, work, new ShareController.Request(song.revision(), asset.id(), null, true)).songId());

        var source = shares.videoSource(owner,work,asset.id());
        assertEquals(HttpStatus.OK,source.getStatusCode());
        assertNull(source.getHeaders().getLocation());
        try(var input=source.getBody().getInputStream()) { assertArrayEquals(wave.toByteArray(),input.readAllBytes()); }
        assertThrows(DomainException.class,()->shares.videoSource(
                new CreatorPrincipal(identity.create().creatorId()),work,asset.id()));

        var cardImage = new BufferedImage(1080, 1920, BufferedImage.TYPE_INT_RGB);
        var png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(cardImage, "png", png));
        var badCard = new MockMultipartFile("card", "card.png", "image/png", new byte[]{1, 2, 3});
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> shares.createCardVideo(owner, work, asset.id(), 0, badCard)).getStatusCode());
        var card = new MockMultipartFile("card", "card.png", "image/png", png.toByteArray());
        var video = shares.createCardVideo(owner, work, asset.id(), 0, card);
        assertEquals(video.id(), shares.createCardVideo(owner, work, asset.id(), 0, card).id());
        assertTimeoutPreemptively(Duration.ofSeconds(25), () -> {
            while (true) {
                var status = shares.videoStatus(owner, work, asset.id(), video.id()).getBody();
                assertNotNull(status);
                if ("READY".equals(status.state())) return;
                assertEquals("PENDING", status.state());
                Thread.sleep(100);
            }
        });
        var preview = shares.videoFile(owner, work, asset.id(), video.id(), false, false, "bytes=0-15");
        assertEquals(HttpStatus.PARTIAL_CONTENT, preview.getStatusCode());
        assertEquals("video/mp4", preview.getHeaders().getContentType().toString());
        var download = shares.videoFile(owner, work, asset.id(), video.id(), false, true, null);
        assertEquals(HttpStatus.OK, download.getStatusCode());
        assertEquals("attachment", download.getHeaders().getContentDisposition().getType());
        assertTrue(download.getHeaders().getContentLength() > 0);
        assertNotNull(download.getBody());
        try (var data = download.getBody().getInputStream()) {
            var header = data.readNBytes(8);
            assertEquals(8, header.length);
            assertEquals("ftyp", new String(header, 4, 4, java.nio.charset.StandardCharsets.US_ASCII));
        }
        var audioDownload = shares.videoFile(owner, work, asset.id(), video.id(), true, true, null);
        assertEquals("audio/mp4", audioDownload.getHeaders().getContentType().toString());
        shares.revokeVersion(owner, work, asset.id());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> shares.videoFile(owner, work, asset.id(), video.id(), false, false, null)).getStatusCode());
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
        return recording(song, new GiftWorkflowIntegrationTest().wav());
    }

    private com.qingfeng.music.media.api.MediaApi.Asset recording(Song song, byte[] audio) throws Exception {
        var task = generation.submit(song.owner(), song.work().id(), song.revision(), UUID.randomUUID().toString());
        var id = media.store(task.id(), task.workId(), new ByteArrayInputStream(audio));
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
