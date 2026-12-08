package com.qingfeng.music.server;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionOrder.FileKind;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.moderation.ImageModerationGateway;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Kind;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Result;
import com.qingfeng.music.server.moderation.ImageModerationGateway.Status;
import com.qingfeng.music.server.moderation.ImageModerationWorkflow;
import com.qingfeng.music.sharing.api.SharingApi;
import com.qingfeng.music.work.api.WorkApi;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ActiveProfiles("test")
@Sql(scripts = {"/db/migration/V61__image_moderation.sql", "/db/migration/V90__image_review_recovery.sql"}, executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:image_moderation;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.image-review.enabled=true",
        "qingfeng.distribution.preview-enabled=true"
})
class ImageModerationIntegrationTest {
    @MockitoBean ImageModerationGateway gateway;
    @Autowired ImageModerationWorkflow images;
    @Autowired IdentityApi identity;
    @Autowired ArtistProfileService profiles;
    @Autowired CoverApi covers;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired MediaApi media;
    @Autowired SharingApi sharing;
    @Autowired DistributionService distribution;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach void approveUnlessOverridden() {
        when(gateway.check(any(), any(byte[].class), anyString())).thenReturn(result(Status.APPROVED));
        jdbc.update("UPDATE image_moderation SET next_attempt_at=? WHERE status='PROCESSING' AND kind<>'DISTRIBUTION_COVER'",
                java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(86400)));
    }

    @Test void rejectionExplainsTheCategoryAndOwnerCanAppealTheSavedPrivateCandidateOnlyOnce() throws Exception {
        var track = track();
        String old = images.uploadSongCover(track.owner(), track.work(), picture(Color.BLUE)).id();
        covers.select(track.owner(), track.work(), old, 0);
        when(gateway.check(eq(Kind.SONG_COVER), any(), anyString())).thenReturn(new Result(Status.REJECTED,"request-safe","politics"));
        assertCode("IMAGE_REVIEW_REJECTED", () -> images.uploadSongCover(track.owner(), track.work(), picture(Color.RED)));
        var review = images.status(track.owner(), track.work()).get(0);
        assertEquals("POLITICS", review.reasonCode());
        assertTrue(review.message().contains("政治敏感"));
        assertTrue(review.canAppeal());
        assertEquals(old, covers.state(track.owner(), track.work()).currentCoverId());
        assertCode("IMAGE_REVIEW_NOT_FOUND", () -> images.appeal(identity.create().creatorId(), review.id()));
        assertEquals(Status.PENDING, images.appeal(track.owner(),review.id()).status());
        assertFalse(images.appeal(track.owner(),review.id()).canAppeal());
        assertArrayEquals(images.preview(review.id()).bytes(), images.preview(review.id()).bytes());
        images.decide(review.id(), true, "operator", "已结合歌曲背景复核，可以使用。");
        var approved = images.status(track.owner(), track.work()).get(0);
        assertEquals(Status.APPROVED, approved.status());
        assertEquals("已结合歌曲背景复核，可以使用。", approved.reviewNote());
        assertNotEquals(old, covers.state(track.owner(),track.work()).currentCoverId());
        verify(gateway, times(2)).check(eq(Kind.SONG_COVER), any(), anyString());
    }

    @Test void serviceFailureIsDurableRetryReusesCandidateAndSuccessAppliesItWithoutAnotherUpload() throws Exception {
        var track = track();
        when(gateway.check(eq(Kind.SONG_COVER), any(), anyString())).thenReturn(new Result(Status.PROCESSING,null,"temporary","UPLOAD_TIMEOUT",true));
        assertCode("IMAGE_REVIEW_PROCESSING", () -> images.uploadSongCover(track.owner(),track.work(),picture(Color.RED)));
        var review = images.status(track.owner(),track.work()).get(0);
        assertTrue(review.canRetry());
        assertEquals("SERVICE_UNAVAILABLE",review.reasonCode());
        assertTrue(covers.state(track.owner(),track.work()).assets().isEmpty());
        images.retry(track.owner(),review.id()); images.retry(track.owner(),review.id());
        when(gateway.check(eq(Kind.SONG_COVER), any(), anyString())).thenReturn(result(Status.APPROVED));
        images.processOnce(); images.processOnce();
        assertEquals(Status.APPROVED,images.status(track.owner(),track.work()).get(0).status());
        assertEquals(1,covers.state(track.owner(),track.work()).assets().size());
        assertNotNull(covers.state(track.owner(),track.work()).currentCoverId());
        verify(gateway,times(2)).check(eq(Kind.SONG_COVER),any(),anyString());
    }

    @Test void automaticRetriesAreBoundedAndThenStaffCanTakeOverWithTheOriginalImage() throws Exception {
        var track = track();
        when(gateway.check(eq(Kind.SONG_COVER),any(),anyString())).thenReturn(new Result(Status.PROCESSING,null,"temporary","PROVIDER_500",true));
        assertCode("IMAGE_REVIEW_PROCESSING",()->images.uploadSongCover(track.owner(),track.work(),picture(Color.RED)));
        var review=images.status(track.owner(),track.work()).get(0);
        for(int i=0;i<2;i++) { due(review.id()); images.processOnce(); }
        var pending=images.status(track.owner(),track.work()).get(0);
        assertEquals(Status.PENDING,pending.status());
        assertTrue(pending.message().contains("已转人工复核"));
        assertFalse(pending.canRetry());
        assertNotNull(images.preview(review.id()).bytes());
        images.retry(track.owner(),review.id()); images.processOnce();
        verify(gateway,times(3)).check(eq(Kind.SONG_COVER),any(),anyString());
        images.decide(review.id(),false,"operator","图片内容不适合公开展示，请更换封面。");
        assertTrue(images.status(track.owner(),track.work()).get(0).reviewNote().contains("请更换封面"));
        assertFalse(images.status(track.owner(),track.work()).get(0).canAppeal());
    }

    @Test void permissionsAndConfigurationFailureGoesStraightToHumanReviewInsteadOfRepeatedRequests() throws Exception {
        var track=track();
        when(gateway.check(eq(Kind.SONG_COVER),any(),anyString())).thenReturn(new Result(Status.PROCESSING,null,"temporary","PROVIDER_408",false));
        assertCode("IMAGE_REVIEW_PENDING",()->images.uploadSongCover(track.owner(),track.work(),picture(Color.RED)));
        var pending=images.status(track.owner(),track.work()).get(0);
        assertEquals(Status.PENDING,pending.status());
        assertFalse(pending.canRetry());
        assertTrue(pending.message().contains("已转人工复核"));
        images.processOnce();
        verify(gateway,times(1)).check(eq(Kind.SONG_COVER),any(),anyString());
    }

    @Test void generatedCoverCannotBeSelectedUntilReviewedAndAiOutputNeverAppliesItself() throws Exception {
        var track=track();
        var service=(com.qingfeng.music.cover.application.CoverService)covers;
        var generated=service.saveGenerated(track.owner(),track.work(),UUID.randomUUID().toString(),new ByteArrayInputStream(picture(Color.BLUE).getBytes()));
        jdbc.update("UPDATE cover_asset SET origin='AI' WHERE id=?",generated.id());
        assertNull(covers.state(track.owner(),track.work()).currentCoverId());
        assertCode("IMAGE_REVIEW_PENDING",()->covers.select(track.owner(),track.work(),generated.id(),0));
        assertCode("IMAGE_REVIEW_PENDING",()->((com.qingfeng.music.cover.api.SharedCoverAccess)covers).content(track.work(),generated.id()));
        assertCode("IMAGE_REVIEW_PENDING",()->((com.qingfeng.music.cover.api.SharedCoverAccess)covers).ref(track.work(),generated.id()));
        assertNotNull(covers.open(track.owner(),track.work(),generated.id()).source());
        images.processOnce();
        assertEquals(Status.APPROVED,images.status(track.owner(),track.work()).get(0).status());
        assertNull(covers.state(track.owner(),track.work()).currentCoverId());
        covers.select(track.owner(),track.work(),generated.id(),0);
        assertEquals(generated.id(),covers.state(track.owner(),track.work()).currentCoverId());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM image_moderation WHERE source_cover_id=?",Integer.class,generated.id()));
    }

    @Test void rejectedGeneratedCoverStillCannotBeSelectedAndHumanApprovalKeepsUserChoice() throws Exception {
        var track=track();
        var service=(com.qingfeng.music.cover.application.CoverService)covers;
        var generated=service.saveGenerated(track.owner(),track.work(),UUID.randomUUID().toString(),new ByteArrayInputStream(picture(Color.BLUE).getBytes()));
        when(gateway.check(eq(Kind.SONG_COVER),any(),anyString())).thenReturn(new Result(Status.REJECTED,"request","politics"));
        images.processOnce();
        assertCode("IMAGE_REVIEW_REJECTED",()->covers.select(track.owner(),track.work(),generated.id(),0));
        var review=images.status(track.owner(),track.work()).get(0);
        images.appeal(track.owner(),review.id()); images.decide(review.id(),true,"operator","允许使用。");
        assertNull(covers.state(track.owner(),track.work()).currentCoverId());
        covers.select(track.owner(),track.work(),generated.id(),0);
        assertEquals(1,covers.state(track.owner(),track.work()).assets().size());
    }

    @Test void expiredPrivatePictureDoesNotEraseHistoryOrThePreviouslyApprovedCover() throws Exception {
        var track=track();
        var original=images.uploadSongCover(track.owner(),track.work(),picture(Color.BLUE));
        covers.select(track.owner(),track.work(),original.id(),0);
        when(gateway.check(eq(Kind.SONG_COVER),any(),anyString())).thenReturn(new Result(Status.REJECTED,"request","politics"));
        assertCode("IMAGE_REVIEW_REJECTED",()->images.uploadSongCover(track.owner(),track.work(),picture(Color.RED)));
        var review=images.status(track.owner(),track.work()).get(0);
        jdbc.update("UPDATE image_moderation SET retained_until=? WHERE id=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)),review.id());
        images.expireCandidates();
        assertFalse(images.status(track.owner(),track.work()).get(0).canAppeal());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM image_moderation WHERE id=?",Integer.class,review.id()));
        assertEquals(original.id(),covers.state(track.owner(),track.work()).currentCoverId());
    }

    @Test void legacyGeneratedCoverAlreadySelectedKeepsItsPublicAndSharedMediaWithoutRechecking() throws Exception {
        var track=track();
        var existing=images.uploadSongCover(track.owner(),track.work(),picture(Color.BLUE));
        covers.select(track.owner(),track.work(),existing.id(),0);
        jdbc.update("UPDATE cover_asset SET origin='AUTO' WHERE id=?",existing.id());
        jdbc.update("DELETE FROM image_moderation WHERE target_id=?",track.work());
        assertNotNull(((com.qingfeng.music.cover.api.SharedCoverAccess)covers).content(track.work(),existing.id()));
        assertNotNull(((com.qingfeng.music.cover.api.SharedCoverAccess)covers).ref(track.work(),existing.id()));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM image_moderation WHERE target_id=?",Integer.class,track.work()));
    }

    @Test void manualRetryStaysVisibleAlongsideNewGeneratedCandidatesAndStopsAfterRetentionExpires() throws Exception {
        var track=track();
        when(gateway.check(eq(Kind.SONG_COVER),any(),anyString())).thenReturn(new Result(Status.PROCESSING,null,"temporary","PROVIDER_500",true));
        assertCode("IMAGE_REVIEW_PROCESSING",()->images.uploadSongCover(track.owner(),track.work(),picture(Color.RED)));
        var review=images.status(track.owner(),track.work()).get(0);
        var service=(com.qingfeng.music.cover.application.CoverService)covers;
        service.saveGenerated(track.owner(),track.work(),UUID.randomUUID().toString(),new ByteArrayInputStream(picture(Color.BLUE).getBytes()));
        assertEquals(review.id(),images.status(track.owner(),track.work()).get(0).id());
        jdbc.update("UPDATE image_moderation SET retained_until=? WHERE id=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)),review.id());
        images.expireCandidates();
        var expired=images.status(track.owner(),track.work()).get(0);
        assertFalse(expired.canRetry());
        assertTrue(expired.message().contains("保留期已结束"));
    }

    private void due(String id) { jdbc.update("UPDATE image_moderation SET next_attempt_at=TIMESTAMP '2000-01-01 00:00:00' WHERE id=?",id); }

    @Test void aLostLeaseCannotInstallAnApprovedImageEvenWhenItsProviderReturnsSuccess() throws Exception {
        var track=track();
        when(gateway.check(eq(Kind.SONG_COVER),any(),anyString())).thenReturn(new Result(Status.PROCESSING,null,"temporary","TIMEOUT",true));
        assertCode("IMAGE_REVIEW_PROCESSING",()->images.uploadSongCover(track.owner(),track.work(),picture(Color.RED)));
        var review=images.status(track.owner(),track.work()).get(0); images.retry(track.owner(),review.id());
        when(gateway.check(eq(Kind.SONG_COVER),any(),anyString())).thenAnswer(call->{
            jdbc.update("UPDATE image_moderation SET lease_token='second-node' WHERE id=?",review.id());
            return result(Status.APPROVED);
        });
        images.processOnce();
        assertEquals(Status.PROCESSING,images.status(track.owner(),track.work()).get(0).status());
        assertNull(covers.state(track.owner(),track.work()).currentCoverId());
        assertTrue(covers.state(track.owner(),track.work()).assets().isEmpty());
    }

    @Test void publishedProfileKeepsOldImagesAndAppliesOnlyTheApprovedReplacement() throws Exception {
        String owner = identity.create().creatorId();
        var original = images.saveProfile(owner, "艺人", "", picture(Color.BLUE), false, picture(Color.WHITE), false, null);
        profiles.setPublished(owner, true);
        when(gateway.check(eq(Kind.PROFILE_AVATAR), any(), anyString())).thenReturn(result(Status.PENDING));
        when(gateway.check(eq(Kind.PROFILE_COVER), any(), anyString())).thenReturn(result(Status.REJECTED));
        var state = images.saveProfile(owner, "艺人", "新签名", picture(Color.RED), false, picture(Color.BLACK), false, null);
        var exposed = profiles.publishedProfile(original.publicId());
        assertEquals("新签名", state.tagline());
        assertEquals(original.avatarKey(), exposed.avatarKey());
        assertEquals(original.coverKey(), exposed.coverKey());
        var avatar = pending(owner, Kind.PROFILE_AVATAR);
        assertEquals("image/jpeg", images.preview(avatar.id()).mediaType());
        assertEquals(List.of(), images.status(identity.create().creatorId(), owner));
        assertEquals(Status.REJECTED, status(owner, owner, Kind.PROFILE_COVER));

        images.decide(avatar.id(), true, "operator", "context checked");
        var updated = profiles.publishedProfile(original.publicId());
        assertNotEquals(original.avatarKey(), updated.avatarKey());
        assertEquals(original.coverKey(), updated.coverKey());
        assertEquals(Status.APPROVED, status(owner, owner, Kind.PROFILE_AVATAR));
        assertEquals("operator", jdbc.queryForObject("SELECT reviewed_by FROM image_moderation WHERE id=?", String.class, avatar.id()));
        assertCode("IMAGE_REVIEW_NOT_FOUND", () -> images.preview(avatar.id()));
    }

    @Test void newerProfileChangeSupersedesThePendingImageAndReviewFailureKeepsTheCurrentImage() throws Exception {
        String owner = identity.create().creatorId();
        when(gateway.check(eq(Kind.PROFILE_COVER), any(), anyString())).thenReturn(result(Status.PENDING));
        images.saveProfile(owner, "艺人", "", null, false, picture(Color.BLUE), false, null);
        var pending = pending(owner, Kind.PROFILE_COVER);
        images.saveProfile(owner, "艺人", "", null, false, null, true, null);
        assertCode("IMAGE_REVIEW_NOT_FOUND", () -> images.decide(pending.id(), true, "operator", ""));
        assertNull(profiles.mine(owner).coverKey());

        when(gateway.check(eq(Kind.PROFILE_COVER), any(), anyString())).thenReturn(result(Status.APPROVED));
        var original = images.saveProfile(owner, "艺人", "", null, false, picture(Color.WHITE), false, null);
        when(gateway.check(eq(Kind.PROFILE_COVER), any(), anyString())).thenThrow(
                new DomainException("IMAGE_REVIEW_UNAVAILABLE", "provider unavailable"));
        var replacement = picture(Color.RED);
        images.saveProfile(owner, "艺人", "", null, false, replacement, false, null);
        assertEquals(Status.PROCESSING, status(owner, owner, Kind.PROFILE_COVER));
        assertEquals(original.coverKey(), profiles.mine(owner).coverKey());
    }

    @Test void pendingSongCoverCannotBeSelectedOrReachSharingAndTheSquare() throws Exception {
        var track = track();
        String first = images.uploadSongCover(track.owner(), track.work(), picture(Color.BLUE)).id();
        covers.select(track.owner(), track.work(), first, 0);
        profiles.save(track.owner(), "艺人", "", null, false, null, false, null);
        profiles.setPublished(track.owner(), true);
        var release = profiles.publishSong(track.owner(), track.work(), track.audio(), first, "歌曲");
        profiles.publishToDiscover(track.owner(), track.work(), release.version());

        when(gateway.check(eq(Kind.SONG_COVER), any(), anyString())).thenReturn(result(Status.PENDING));
        var newCover = picture(Color.RED);
        assertCode("IMAGE_REVIEW_PENDING", () -> images.uploadSongCover(track.owner(), track.work(), newCover));
        var pending = pending(track.owner(), Kind.SONG_COVER);
        assertEquals(1, covers.state(track.owner(), track.work()).assets().size());
        assertCode("COVER_NOT_FOUND", () -> covers.select(track.owner(), track.work(), pending.id(), 1));
        assertEquals(first, profiles.selection(track.owner(), track.work()).song().coverId());
        var shared = sharing.create(track.owner(), track.work(), track.lyrics(), track.audio());
        assertEquals(covers.open(track.owner(), track.work(), first).size(), sharing.cover(shared.token()).size());
        byte[] approved = images.preview(pending.id()).bytes();
        images.decide(pending.id(), true, "operator", "");
        var selected = covers.state(track.owner(), track.work()).currentCoverId();
        assertNotEquals(first, selected);
        assertEquals(selected, profiles.selection(track.owner(), track.work()).song().coverId());
        try (var in = covers.open(track.owner(), track.work(), selected).source().open()) {
            assertArrayEquals(approved, in.readAllBytes());
        }
        try (var sharedImage = sharing.cover(shared.token()).source().open();
             var oldImage = covers.open(track.owner(), track.work(), first).source().open()) {
            assertArrayEquals(oldImage.readAllBytes(), sharedImage.readAllBytes());
        }
    }

    @Test void approvingAnOlderSongChoiceDoesNotReplaceTheUsersNewerSelection() throws Exception {
        var track = track();
        String first = images.uploadSongCover(track.owner(), track.work(), picture(Color.BLUE)).id();
        covers.select(track.owner(), track.work(), first, 0);
        when(gateway.check(eq(Kind.SONG_COVER), any(), anyString())).thenReturn(result(Status.PENDING));
        var candidate = picture(Color.RED);
        assertCode("IMAGE_REVIEW_PENDING", () -> images.uploadSongCover(track.owner(), track.work(), candidate));
        var pending = pending(track.owner(), Kind.SONG_COVER);
        covers.select(track.owner(), track.work(), null, 1);
        images.decide(pending.id(), true, "operator", "");
        var selection = covers.state(track.owner(), track.work());
        assertNull(selection.currentCoverId());
        assertEquals(2, selection.assets().size());
    }

    @Test void distributionCoverIsDurableAndDoesNotWaitForCloudReviewOrBlockSubmission() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        when(gateway.check(eq(Kind.DISTRIBUTION_COVER), any(), anyString())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            finished.countDown();
            return result(Status.APPROVED);
        });
        var track = track();
        var paid = paid(track);
        try {
            var uploaded = images.uploadDistributionCover(distribution, track.owner(), paid.id(), paid.revision(), picture(Color.BLUE));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertEquals(Status.PROCESSING, status(track.owner(), paid.id(), Kind.DISTRIBUTION_COVER));
            byte[] stored = distribution.file(track.owner(), paid.id(), FileKind.COVER).bytes();
            assertEquals(3000, ImageIO.read(new ByteArrayInputStream(stored)).getWidth());
            assertArrayEquals(stored, images.preview(pending(track.owner(), Kind.DISTRIBUTION_COVER).id()).bytes());
            var saved = distribution.save(track.owner(), paid.id(), uploaded.revision(), application("owned"));
            var submitted = images.submitDistribution(distribution, track.owner(), paid.id(), saved.revision());
            assertEquals(DistributionOrder.Review.SUBMITTED, submitted.review());
            assertTrue(submitted.events().stream().anyMatch(event -> event.type().equals("COVER_REVIEW_REQUIRED")));
            release.countDown();
            awaitStatus(track.owner(), paid.id(), Status.APPROVED);
            assertEquals(submitted.revision(), distribution.get(track.owner(), paid.id()).revision());
            assertArrayEquals(stored, distribution.file(track.owner(), paid.id(), FileKind.COVER).bytes());
        } finally { release.countDown(); finished.await(3, TimeUnit.SECONDS); }
    }

    @Test void unavailableCloudRetriesOnceAndPreservesTheCoverForManualReviewAfterSubmission() throws Exception {
        when(gateway.check(eq(Kind.DISTRIBUTION_COVER), any(), anyString())).thenThrow(
                new DomainException("IMAGE_REVIEW_UNAVAILABLE", "provider unavailable"));
        var track = track();
        var paid = paid(track);
        var uploaded = images.uploadDistributionCover(distribution, track.owner(), paid.id(), paid.revision(), picture(Color.RED));
        awaitStatus(track.owner(), paid.id(), Status.PENDING);
        verify(gateway, times(2)).check(eq(Kind.DISTRIBUTION_COVER), any(), anyString());
        var pending = pending(track.owner(), Kind.DISTRIBUTION_COVER);
        assertTrue(pending.labels().contains("已转人工复核"));
        byte[] candidate = images.preview(pending.id()).bytes();
        assertArrayEquals(candidate, distribution.file(track.owner(), paid.id(), FileKind.COVER).bytes());
        var saved = distribution.save(track.owner(), paid.id(), uploaded.revision(), application("owned"));
        var submitted = images.submitDistribution(distribution, track.owner(), paid.id(), saved.revision());
        images.decide(pending.id(), true, "operator", "");
        assertEquals(Status.APPROVED, status(track.owner(), paid.id(), Kind.DISTRIBUTION_COVER));
        assertEquals(submitted.revision(), distribution.get(track.owner(), paid.id()).revision());
    }

    @Test void aTransientCloudFailureRecoversWithoutAskingTheUserToUploadAgain() throws Exception {
        when(gateway.check(eq(Kind.DISTRIBUTION_COVER), any(), anyString()))
                .thenThrow(new DomainException("IMAGE_REVIEW_UNAVAILABLE", "temporary outage"))
                .thenReturn(result(Status.APPROVED));
        var track = track();
        var paid = paid(track);
        images.uploadDistributionCover(distribution, track.owner(), paid.id(), paid.revision(), picture(Color.BLUE));
        awaitStatus(track.owner(), paid.id(), Status.APPROVED);
        verify(gateway, times(2)).check(eq(Kind.DISTRIBUTION_COVER), any(), anyString());
    }

    @Test void aLateCloudResultCannotOverrideANewerUploadOrAManualDecision() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        when(gateway.check(eq(Kind.DISTRIBUTION_COVER), any(), anyString())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            finished.countDown();
            return result(Status.APPROVED);
        });
        var track = track();
        var paid = paid(track);
        try {
            var first = images.uploadDistributionCover(distribution, track.owner(), paid.id(), paid.revision(), picture(Color.RED));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var superseded = pending(track.owner(), Kind.DISTRIBUTION_COVER).id();
            when(gateway.check(eq(Kind.DISTRIBUTION_COVER), any(), anyString())).thenReturn(result(Status.PENDING));
            var second = images.uploadDistributionCover(distribution, track.owner(), paid.id(), first.revision(), picture(Color.BLUE));
            awaitStatus(track.owner(), paid.id(), Status.PENDING);
            assertCode("IMAGE_REVIEW_NOT_FOUND", () -> images.preview(superseded));
            byte[] newer = distribution.file(track.owner(), paid.id(), FileKind.COVER).bytes();
            var candidate = pending(track.owner(), Kind.DISTRIBUTION_COVER);
            images.decide(candidate.id(), false, "operator", "reviewed");
            release.countDown();
            assertTrue(finished.await(3, TimeUnit.SECONDS));
            awaitCoverChecks();
            assertEquals("SUPERSEDED", jdbc.queryForObject("SELECT status FROM image_moderation WHERE id=?", String.class, superseded));
            assertEquals(Status.REJECTED, status(track.owner(), paid.id(), Kind.DISTRIBUTION_COVER));
            assertArrayEquals(newer, distribution.file(track.owner(), paid.id(), FileKind.COVER).bytes());
            var saved = distribution.save(track.owner(), paid.id(), second.revision(), application("owned"));
            assertCode("IMAGE_REVIEW_REJECTED", () -> images.submitDistribution(distribution, track.owner(), paid.id(), saved.revision()));
            var skip = distribution.save(track.owner(), paid.id(), saved.revision(), application("operator"));
            assertEquals(DistributionOrder.Review.SUBMITTED,
                    images.submitDistribution(distribution, track.owner(), paid.id(), skip.revision()).review());
        } finally { release.countDown(); finished.await(3, TimeUnit.SECONDS); }
    }

    @Test void interruptedReviewRemainsAvailableToStaffAndRecoversToManualOnTheNextVisit() throws Exception {
        var track = track();
        var paid = paid(track);
        var id = UUID.randomUUID().toString();
        var bytes = picture(Color.RED).getBytes();
        jdbc.update("""
                INSERT INTO image_moderation(id,creator_id,target_id,kind,status,target_version,media_type,image_bytes,created_at)
                VALUES (?,?,?,'DISTRIBUTION_COVER','PROCESSING',1,'image/png',?,?)
                """, id, track.owner(), paid.id(), bytes, java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(180)));
        assertArrayEquals(bytes, images.preview(id).bytes());
        assertTrue(images.pending(100).stream().anyMatch(review -> review.id().equals(id)));
        assertEquals(Status.PENDING, status(track.owner(), paid.id(), Kind.DISTRIBUTION_COVER));
        assertArrayEquals(bytes, images.preview(id).bytes());
        images.decide(id, true, "operator", "restart recovery");
        assertEquals(Status.APPROVED, status(track.owner(), paid.id(), Kind.DISTRIBUTION_COVER));
        verifyNoInteractions(gateway);
    }

    @Test void manualDecisionWinsWhileAutomaticReviewIsStillRunning() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        when(gateway.check(eq(Kind.DISTRIBUTION_COVER), any(), anyString())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            finished.countDown();
            return result(Status.APPROVED);
        });
        var track = track();
        var paid = paid(track);
        try {
            images.uploadDistributionCover(distribution, track.owner(), paid.id(), paid.revision(), picture(Color.RED));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var candidate = pending(track.owner(), Kind.DISTRIBUTION_COVER);
            images.decide(candidate.id(), false, "operator", "human decision");
            release.countDown();
            assertTrue(finished.await(3, TimeUnit.SECONDS));
            awaitCoverChecks();
            assertEquals(Status.REJECTED, status(track.owner(), paid.id(), Kind.DISTRIBUTION_COVER));
            assertEquals("operator", jdbc.queryForObject("SELECT reviewed_by FROM image_moderation WHERE id=?", String.class, candidate.id()));
        } finally { release.countDown(); finished.await(3, TimeUnit.SECONDS); }
    }

    private DistributionOrder paid(Track track) {
        jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", track.audio());
        var order = distribution.create(track.owner(), UUID.randomUUID().toString(), track.work(), track.audio(),
                List.of("spotify"), DistributionService.TERMS, null);
        return distribution.simulatePayment(track.owner(), order.id());
    }

    private static DistributionOrder.Draft application(String coverRights) {
        return new DistributionOrder.Draft("歌曲", "艺人", "zh", "pop", "作词", "作曲", false,
                "", "填写人", "artist@example.com", "CN", "owned", coverRights, "权利人", "权利人",
                List.of("production"), DistributionService.AUTHORIZATION, "female", false, Map.of());
    }

    private void awaitStatus(String owner, String order, Status expected) throws InterruptedException {
        for (int tries = 0; tries < 100; tries++) {
            if (status(owner, order, Kind.DISTRIBUTION_COVER) == expected) return;
            Thread.sleep(25);
        }
        assertEquals(expected, status(owner, order, Kind.DISTRIBUTION_COVER));
    }

    private void awaitCoverChecks() throws InterruptedException {
        var executor = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(images, "coverChecks");
        for (int tries = 0; tries < 120; tries++) {
            if (executor.getActiveCount() == 0 && executor.getQueue().isEmpty()) return;
            Thread.sleep(25);
        }
        fail("Background review did not finish");
    }

    private record Track(String owner, String work, String audio, String lyrics) {}

    private Track track() {
        String owner = identity.create().creatorId();
        var work = works.create(owner, new WorkApi.Draft("", "", "故事", "", "", "歌曲"));
        var revision = lyrics.save(owner, work.id(), 0, "歌曲", "这是一首歌曲");
        lyrics.confirm(owner, work.id(), revision.id());
        var audio = media.importAudio(owner, work.id(), new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        return new Track(owner, work.id(), audio.id(), revision.id());
    }

    private ImageModerationWorkflow.Review pending(String owner, Kind kind) {
        return images.pending(100).stream().filter(review -> review.owner().equals(owner) && review.kind() == kind).findFirst().orElseThrow();
    }

    private Status status(String owner, String target, Kind kind) {
        return images.status(owner, target).stream().filter(review -> review.kind() == kind).findFirst().orElseThrow().status();
    }

    private static Result result(Status status) { return new Result(status, "fixture-cloud-id", "fixture-label"); }

    private static MockMultipartFile picture(Color color) throws IOException {
        var image = new BufferedImage(96, 96, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, 96, 96);
        graphics.dispose();
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return new MockMultipartFile("file", "image.png", "image/png", bytes.toByteArray());
    }

    private static void assertCode(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(DomainException.class, action).code());
    }
}
