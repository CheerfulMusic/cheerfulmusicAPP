package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.models.TextModerationResponse;
import com.aliyun.green20220302.models.TextModerationResponseBody;
import com.aliyun.green20220302.models.TextModerationResponseBody.TextModerationResponseBodyData;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.artist.ArtistAlbumService;
import com.qingfeng.music.server.artist.DiscoverSongService;
import com.qingfeng.music.server.moderation.TextReviewWorkflow.Kind;
import com.qingfeng.music.server.moderation.TextReviewWorkflow.Status;
import com.qingfeng.music.work.api.WorkApi;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ActiveProfiles("test")
@Sql(scripts = {"/db/migration/V60__song_finalization.sql", "/db/migration/V54__song_share_statistics.sql", "/db/migration/V56__discover_song_community.sql", "/db/migration/V61__image_moderation.sql", "/db/migration/V90__image_review_recovery.sql",
        "/db/migration/V65__text_moderation.sql", "/db/migration/V91__text_review_recovery.sql", "/db/optional/public_song_listening.sql"},
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:text_moderation;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.text-review.enabled=true", "qingfeng.image-review.enabled=true"
})
class TextReviewIntegrationTest {
    @MockitoBean AliyunTextModeration gateway;
    @MockitoBean ImageModerationGateway imageGateway;
    @Autowired TextReviewWorkflow texts;
    @Autowired ImageModerationWorkflow profileEditors;
    @Autowired ArtistProfileService profiles;
    @Autowired DiscoverSongService songs;
    @Autowired IdentityApi identity;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired MediaApi media;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired ArtistAlbumService albums;
    @Autowired com.qingfeng.music.sharing.api.SharingApi sharing;
    @Autowired com.qingfeng.music.server.web.publicapi.SongCommunityController community;
    @Autowired com.qingfeng.music.server.artist.FinalizedSongPublication publications;

    @BeforeEach void approveByDefault() {
        when(gateway.check(any(), anyString())).thenReturn(decision(Status.APPROVED, "normal"));
        when(imageGateway.check(any(),any(),anyString())).thenReturn(new ImageModerationGateway.Result(ImageModerationGateway.Status.APPROVED,"fixture",""));
        db.update("UPDATE text_moderation SET next_attempt_at=? WHERE status='PROCESSING'",java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(86400)));
        db.update("UPDATE image_moderation SET next_attempt_at=? WHERE status='PROCESSING'",java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(86400)));
    }

    @Test void publicSongRenameKeepsOldTitleUntilApprovalAndPreservesCommunityAndAudioVersions() throws Exception {
        var fixture=publicSong();
        String owner=fixture.owner(),work=fixture.work(),asset=fixture.asset();
        var release=profiles.selection(owner,work).song();
        songs.like(release.id(),release.version(),owner,true);
        when(gateway.check(Kind.SONG_TITLE,"等待复审的歌名")).thenReturn(decision(Status.PENDING,"ad"));
        var result=publications.renameTitle(owner,work,asset,0,"原歌名","等待复审的歌名");
        assertEquals(Status.PENDING,result.titleReview().status());
        assertEquals("原歌名",result.asset().finalizedTitle());
        assertEquals("原歌名",profiles.selection(owner,work).song().title());
        assertEquals("原歌名",songs.detail(release.id(),release.version(),null).release().song().title());
        texts.decide(result.titleReview().id(),true,"operator","");
        var renamed=profiles.selection(owner,work).song();
        assertEquals("等待复审的歌名",renamed.title());
        assertEquals(release.id(),renamed.id());assertEquals(release.version(),renamed.version());
        assertEquals("等待复审的歌名",media.get(owner,work,asset).finalizedTitle());
        assertEquals("等待复审的歌名",songs.detail(release.id(),release.version(),null).release().song().title());
        assertEquals(1,songs.detail(release.id(),release.version(),owner).likes().count());
    }

    @Test void rejectedAndSupersededSongTitlesNeverReplaceTheLatestApprovedName() throws Exception {
        var fixture=publicSong();String owner=fixture.owner(),work=fixture.work(),asset=fixture.asset();
        when(gateway.check(Kind.SONG_TITLE,"拒绝的歌名")).thenReturn(decision(Status.REJECTED,"violence"));
        var rejected=publications.renameTitle(owner,work,asset,0,"原歌名","拒绝的歌名");
        assertEquals(Status.REJECTED,rejected.titleReview().status());
        assertEquals("原歌名",media.get(owner,work,asset).finalizedTitle());
        when(gateway.check(Kind.SONG_TITLE,"旧候选")).thenReturn(decision(Status.PENDING,"ad"));
        var old=publications.renameTitle(owner,work,asset,0,"原歌名","旧候选");
        var latest=publications.renameTitle(owner,work,asset,0,"原歌名","最新歌名");
        assertEquals(Status.APPROVED,latest.titleReview().status());
        assertThrows(DomainException.class,()->texts.decide(old.titleReview().id(),true,"operator",""));
        assertEquals("最新歌名",media.get(owner,work,asset).finalizedTitle());
        assertEquals("最新歌名",profiles.selection(owner,work).song().title());
    }

    @Test void transientTitleReviewFailureCanRecoverWithoutRepeatingTheRenameWrite() throws Exception {
        var fixture=publicSong();String owner=fixture.owner(),work=fixture.work(),asset=fixture.asset();
        when(gateway.check(Kind.SONG_TITLE,"稍后恢复的歌名")).thenReturn(AliyunTextModeration.failed("UNAVAILABLE",true));
        var waiting=publications.renameTitle(owner,work,asset,0,"原歌名","稍后恢复的歌名");
        assertEquals(Status.PROCESSING,waiting.titleReview().status());
        assertEquals("原歌名",media.get(owner,work,asset).finalizedTitle());
        when(gateway.check(Kind.SONG_TITLE,"稍后恢复的歌名")).thenReturn(decision(Status.APPROVED,"normal"));
        db.update("UPDATE text_moderation SET next_attempt_at=CURRENT_TIMESTAMP WHERE id=?",waiting.titleReview().id());
        texts.processOnce();
        assertEquals("稍后恢复的歌名",media.get(owner,work,asset).finalizedTitle());
    }

    private record PublicSong(String owner,String work,String asset) {}
    private PublicSong publicSong() throws Exception {
        String owner=owner();save(owner,"艺人","");profiles.setPublished(owner,true);
        var work=works.create(owner,new WorkApi.Draft("","","故事","","","原歌名"));
        var audio=media.importAudio(owner,work.id(),new ByteArrayInputStream(wav()));
        db.update("UPDATE media_asset SET origin='GENERATED',finalized_title='原歌名' WHERE id=?",audio.id());
        var release=profiles.publishSong(owner,work.id(),audio.id(),null,"原歌名");
        profiles.publishToDiscover(owner,work.id(),release.version());
        return new PublicSong(owner,work.id(),audio.id());
    }

    @Test void transientServiceFailureSavesPrivateTextAndRetryDoesNotSubmitOrChargeTwice() {
        String owner=owner(); save(owner,"艺人","已公开简介");
        when(gateway.check(Kind.ARTIST_BIO,"新简介")).thenReturn(new AliyunTextModeration.Decision(Status.PROCESSING,null,null,"PROVIDER_500",true));
        assertEquals("已公开简介",save(owner,"艺人","新简介").tagline());
        var review=texts.ownerStatus(owner,owner,0,Kind.ARTIST_BIO);
        assertEquals(Status.PROCESSING,review.status()); assertTrue(review.canRetry());
        save(owner,"艺人","新简介");
        texts.retry(owner,review.id()); texts.retry(owner,review.id());
        when(gateway.check(Kind.ARTIST_BIO,"新简介")).thenReturn(decision(Status.APPROVED,"normal"));
        texts.processOnce(); texts.processOnce();
        assertEquals("新简介",profiles.mine(owner).tagline());
        assertEquals(2,db.queryForObject("SELECT attempts FROM text_moderation WHERE id=?",Integer.class,review.id()));
        verify(gateway,times(2)).check(Kind.ARTIST_BIO,"新简介");
    }

    @Test void exhaustedOrUnauthorizedServiceMovesToHumanReviewWithoutPublishingOrResettingAttempts() {
        String owner=owner(); save(owner,"艺人","已公开简介");
        when(gateway.check(Kind.ARTIST_BIO,"新简介")).thenReturn(new AliyunTextModeration.Decision(Status.PROCESSING,null,null,"PROVIDER_500",true));
        save(owner,"艺人","新简介");
        var review=texts.ownerStatus(owner,owner,0,Kind.ARTIST_BIO);
        for(int i=0;i<2;i++){ due(review.id()); texts.processOnce(); }
        var pending=texts.ownerStatus(owner,owner,0,Kind.ARTIST_BIO);
        assertEquals(Status.PENDING,pending.status()); assertFalse(pending.canRetry());
        assertTrue(pending.message().contains("人工复核"));
        save(owner,"艺人","新简介"); texts.retry(owner,review.id()); texts.processOnce();
        verify(gateway,times(3)).check(Kind.ARTIST_BIO,"新简介");
        texts.decide(review.id(),true,"operator","已复核，可以使用。");
        assertEquals("新简介",profiles.mine(owner).tagline());
        when(gateway.check(Kind.ARTIST_BIO,"另一个简介")).thenReturn(new AliyunTextModeration.Decision(Status.PROCESSING,null,null,"PROVIDER_408",false));
        save(owner,"艺人","另一个简介");
        assertEquals(Status.PENDING,texts.ownerStatus(owner,owner,0,Kind.ARTIST_BIO).status());
        assertEquals("新简介",profiles.mine(owner).tagline());
    }

    @Test void automaticRejectionHasCategoryAndOneOwnerOnlyHumanAppeal() {
        String owner=owner(); save(owner,"艺人","原简介");
        when(gateway.check(Kind.ARTIST_BIO,"待复核")).thenReturn(decision(Status.REJECTED,"political_content"));
        save(owner,"艺人","待复核");
        var review=texts.ownerStatus(owner,owner,0,Kind.ARTIST_BIO);
        assertTrue(review.message().contains("政治敏感")); assertTrue(review.canAppeal());
        assertThrows(DomainException.class,()->texts.appeal(owner(),review.id()));
        texts.appeal(owner,review.id()); texts.appeal(owner,review.id());
        texts.decide(review.id(),false,"operator","请移除不适宜的内容。");
        assertEquals("原简介",profiles.mine(owner).tagline());
        assertFalse(texts.ownerStatus(owner,owner,0,Kind.ARTIST_BIO).canAppeal());
        assertThrows(DomainException.class,()->texts.appeal(owner,review.id()));
    }

    @Test void lateCloudResponseCannotOverwriteNewerTextOrLostWorkerLease() {
        String owner=owner(); save(owner,"艺人","原简介");
        when(gateway.check(Kind.ARTIST_BIO,"待处理")).thenReturn(new AliyunTextModeration.Decision(Status.PROCESSING,null,null,"TIMEOUT",true));
        save(owner,"艺人","待处理"); var review=texts.ownerStatus(owner,owner,0,Kind.ARTIST_BIO);
        texts.retry(owner,review.id());
        when(gateway.check(Kind.ARTIST_BIO,"待处理")).thenAnswer(call->{
            db.update("UPDATE text_moderation SET lease_token='new-node' WHERE id=?",review.id());
            return decision(Status.APPROVED,"normal");
        });
        texts.processOnce();
        assertEquals("原简介",profiles.mine(owner).tagline());
        db.update("UPDATE text_moderation SET lease_until=NULL,next_attempt_at=CURRENT_TIMESTAMP WHERE id=?",review.id());
        when(gateway.check(Kind.ARTIST_BIO,"待处理")).thenAnswer(call->{ save(owner,"艺人","最新简介"); return decision(Status.APPROVED,"normal"); });
        texts.processOnce(); assertEquals("最新简介",profiles.mine(owner).tagline());
        assertEquals("SUPERSEDED",db.queryForObject("SELECT status FROM text_moderation WHERE id=?",String.class,review.id()));
    }

    @Test void albumCoverAndDescriptionRetainApprovedValuesWhileTheCandidateIsPrivatelyReviewed() throws Exception {
        String owner=owner(); String id=UUID.randomUUID().toString();
        var old=albums.save(owner,id,new ArtistAlbumService.Edit(0,"旧专辑","旧简介",false,java.util.List.of(),java.util.List.of(),false,picture()));
        when(gateway.check(Kind.ALBUM_DESCRIPTION,"待审简介")).thenReturn(decision(Status.PENDING,"ad"));
        when(imageGateway.check(eq(ImageModerationGateway.Kind.ALBUM_COVER),any(),anyString())).thenReturn(new ImageModerationGateway.Result(ImageModerationGateway.Status.REJECTED,"fixture","politics"));
        var updated=albums.save(owner,id,new ArtistAlbumService.Edit(old.version(),"旧专辑","待审简介",false,java.util.List.of(),java.util.List.of(),false,picture()));
        assertEquals("旧简介",updated.description()); assertEquals(old.coverKey(),updated.coverKey());
        var image=profileEditors.status(owner,id).get(0);
        assertTrue(image.canAppeal()); profileEditors.appeal(owner,image.id());
        texts.decide(pending(owner,Kind.ALBUM_DESCRIPTION).id(),true,"operator","简介已核对。");
        // Approving the description changes album version, but does not replace the user's cover choice.
        profileEditors.decide(image.id(),true,"operator","封面可使用。");
        var approved=albums.mine(owner).get(0);
        assertEquals("待审简介",approved.description()); assertNotEquals(old.coverKey(),approved.coverKey());
    }

    @Test void newAlbumHasNoUnreviewedPublicNameAndDeletionSupersedesAllPendingDecisions() {
        String owner=owner(), id=UUID.randomUUID().toString();
        when(gateway.check(Kind.ALBUM_TITLE,"待审名称")).thenReturn(decision(Status.PENDING,"ad"));
        var album=albums.save(owner,id,new ArtistAlbumService.Edit(0,"待审名称","",false,java.util.List.of(),java.util.List.of(),false,null));
        assertEquals("",album.title()); assertFalse(album.published());
        var pending=pending(owner,Kind.ALBUM_TITLE); albums.delete(owner,id,album.version());
        assertThrows(DomainException.class,()->texts.decide(pending.id(),true,"operator",""));
        assertTrue(albums.mine(owner).isEmpty());
    }

    @Test void choosingTheDefaultAlbumCoverClearsItsOldReceiptAndRejectsALateManualApproval() throws Exception {
        String owner=owner(), id=UUID.randomUUID().toString();
        var original=albums.save(owner,id,new ArtistAlbumService.Edit(0,"专辑","",false,java.util.List.of(),java.util.List.of(),false,picture()));
        when(imageGateway.check(eq(ImageModerationGateway.Kind.ALBUM_COVER),any(),anyString())).thenReturn(new ImageModerationGateway.Result(ImageModerationGateway.Status.PENDING,"fixture","ad"));
        var pending=albums.save(owner,id,new ArtistAlbumService.Edit(original.version(),"专辑","",false,java.util.List.of(),java.util.List.of(),false,picture()));
        var review=profileEditors.status(owner,id).get(0);
        var cleared=albums.save(owner,id,new ArtistAlbumService.Edit(pending.version(),"专辑","",false,java.util.List.of(),java.util.List.of(),true,null));
        assertNull(cleared.coverKey()); assertTrue(profileEditors.status(owner,id).isEmpty());
        assertThrows(DomainException.class,()->profileEditors.decide(review.id(),true,"operator",""));
    }

    private void due(String id) { db.update("UPDATE text_moderation SET next_attempt_at=CURRENT_TIMESTAMP WHERE id=?",id); }

    @Test void longStoriesReturnADurableReceiptWithoutWaitingForAnyProviderRequest() {
        String owner=owner();
        var work=works.create(owner,new WorkApi.Draft("","","故事","","","歌曲"));
        var revision=lyrics.save(owner,work.id(),0,"歌曲","这是一首歌曲"); lyrics.confirm(owner,work.id(),revision.id());
        var audio=media.importAudio(owner,work.id(),new ByteArrayInputStream(wav()));
        var share=sharing.create(owner,work.id(),revision.id(),audio.id()); String publicId=sharing.enablePublicSong(share,audio.id());
        var principal=new com.qingfeng.music.server.security.CreatorPrincipal(owner);
        String body="待审故事".repeat(375);
        var submitted=community.story(publicId,principal,new com.qingfeng.music.server.web.publicapi.SongCommunityController.StoryText(body));
        assertEquals("",submitted.text()); assertEquals(Status.PROCESSING,submitted.review().status());
        assertFalse(submitted.review().message().contains("异常"));
        verify(gateway,never()).check(Kind.SONG_STORY,body);
        var repeated=community.story(publicId,principal,new com.qingfeng.music.server.web.publicapi.SongCommunityController.StoryText(body));
        assertEquals(submitted.review().id(),repeated.review().id());
        assertEquals(0,db.queryForObject("SELECT attempts FROM text_moderation WHERE id=?",Integer.class,submitted.review().id()));
        assertEquals(body,db.queryForObject("SELECT body FROM text_moderation WHERE id=?",String.class,submitted.review().id()));
        due(submitted.review().id()); texts.processOnce();
        verify(gateway,times(1)).check(Kind.SONG_STORY,body);
        assertEquals(body,community.ownerStory(publicId,principal).getBody().text());
    }

    @Test void aQueuedLongDescriptionKeepsAllThreeAttemptsBeforeHumanReview() {
        String owner=owner(), id=UUID.randomUUID().toString(), body="新简介".repeat(400);
        var album=albums.save(owner,id,new ArtistAlbumService.Edit(0,"专辑",body,false,java.util.List.of(),java.util.List.of(),false,null));
        assertEquals("",album.description()); var review=pending(owner,Kind.ALBUM_DESCRIPTION);
        verify(gateway,never()).check(Kind.ALBUM_DESCRIPTION,body);
        when(gateway.check(Kind.ALBUM_DESCRIPTION,body)).thenReturn(new AliyunTextModeration.Decision(Status.PROCESSING,null,null,"TIMEOUT",true));
        for(int i=0;i<3;i++){due(review.id());texts.processOnce();}
        verify(gateway,times(3)).check(Kind.ALBUM_DESCRIPTION,body);
        assertEquals(Status.PENDING,texts.ownerStatus(owner,id,0,Kind.ALBUM_DESCRIPTION).status());
        assertEquals(3,db.queryForObject("SELECT attempts FROM text_moderation WHERE id=?",Integer.class,review.id()));
        texts.decide(review.id(),true,"operator","已复核。");
        assertEquals(body,albums.mine(owner).get(0).description());
    }

    @Test void publicStoryUsesOnlyApprovedTextAndARevokedShareCannotReceiveALateApproval() {
        String owner=owner();
        var work=works.create(owner,new WorkApi.Draft("","","故事","","","歌曲"));
        var revision=lyrics.save(owner,work.id(),0,"歌曲","这是一首歌曲"); lyrics.confirm(owner,work.id(),revision.id());
        var audio=media.importAudio(owner,work.id(),new ByteArrayInputStream(wav()));
        var share=sharing.create(owner,work.id(),revision.id(),audio.id()); String publicId=sharing.enablePublicSong(share,audio.id());
        var principal=new com.qingfeng.music.server.security.CreatorPrincipal(owner);
        community.story(publicId,principal,new com.qingfeng.music.server.web.publicapi.SongCommunityController.StoryText("原故事"));
        when(gateway.check(Kind.SONG_STORY,"待审故事")).thenReturn(new AliyunTextModeration.Decision(Status.PROCESSING,null,null,"TIMEOUT",true));
        var result=community.story(publicId,principal,new com.qingfeng.music.server.web.publicapi.SongCommunityController.StoryText("待审故事"));
        assertEquals("原故事",result.text()); assertEquals(Status.PROCESSING,result.review().status());
        assertEquals(share.id(),result.reviewTarget()); assertFalse(json.writeValueAsString(result.review()).contains("待审故事"));
        assertTrue(texts.status(owner(),share.id(),0).isEmpty());
        texts.retry(owner,result.review().id()); when(gateway.check(Kind.SONG_STORY,"待审故事")).thenReturn(decision(Status.APPROVED,"normal"));
        texts.processOnce(); assertEquals("待审故事",community.ownerStory(publicId,principal).getBody().text());
        when(gateway.check(Kind.SONG_STORY,"撤回后的故事")).thenReturn(new AliyunTextModeration.Decision(Status.PROCESSING,null,null,"TIMEOUT",true));
        var late=community.story(publicId,principal,new com.qingfeng.music.server.web.publicapi.SongCommunityController.StoryText("撤回后的故事"));
        sharing.revokeAll(owner,work.id()); texts.retry(owner,late.review().id());
        when(gateway.check(Kind.SONG_STORY,"撤回后的故事")).thenReturn(decision(Status.APPROVED,"normal"));
        texts.processOnce();
        assertEquals("SUPERSEDED",db.queryForObject("SELECT status FROM text_moderation WHERE id=?",String.class,late.review().id()));
        assertEquals("待审故事",texts.storyText(share.id()));
    }

    private static MockMultipartFile picture() throws Exception {
        var image=new java.awt.image.BufferedImage(96,96,java.awt.image.BufferedImage.TYPE_INT_RGB);
        var output=new java.io.ByteArrayOutputStream(); javax.imageio.ImageIO.write(image,"png",output);
        return new MockMultipartFile("cover","cover.png","image/png",output.toByteArray());
    }

    @Test void publishOnlyTheApprovedProfileFieldAndKeepOldBioUntilManualApproval() {
        String owner = owner();
        String publicId = save(owner, "晚风", "旧简介").publicId();
        profiles.setPublished(owner, true);
        when(gateway.check(Kind.ARTIST_BIO, "等待复审的简介")).thenReturn(decision(Status.PENDING, "ad"));
        save(owner, "夜风", "等待复审的简介");
        assertEquals("夜风", profiles.publishedProfile(publicId).stageName());
        assertEquals("旧简介", profiles.publishedProfile(publicId).tagline());
        assertEquals(Status.PENDING, texts.ownerStatus(owner, owner, 0, Kind.ARTIST_BIO).status());
        assertTrue(texts.profileStatus(owner()).isEmpty());
        var review = pending(owner, Kind.ARTIST_BIO);
        save(owner, "夜风", "旧简介");
        assertEquals(review.id(), pending(owner, Kind.ARTIST_BIO).id());
        texts.decide(review.id(), true, "operator", "");
        assertEquals("等待复审的简介", profiles.publishedProfile(publicId).tagline());
    }

    @Test void newerNameSupersedesPendingReviewAndHighRiskTextRetainsPublishedName() {
        String owner = owner();
        save(owner, "晚风", "");
        when(gateway.check(Kind.ARTIST_NAME, "有歧义")).thenReturn(decision(Status.PENDING, "ad"));
        save(owner, "有歧义", "");
        var old = pending(owner, Kind.ARTIST_NAME);
        save(owner, "新艺名", "");
        assertEquals("TEXT_REVIEW_CONFLICT", assertThrows(DomainException.class,
                () -> texts.decide(old.id(), true, "operator", "")).code());
        when(gateway.check(Kind.ARTIST_NAME, "高风险")).thenReturn(decision(Status.REJECTED, "violence"));
        assertEquals("新艺名", save(owner, "高风险", "").stageName());
        assertTrue(texts.ownerStatus(owner, owner, 0, Kind.ARTIST_NAME).note().contains("暴力"));
    }

    @Test void initialNameForPublicationRequiresApprovalAndCanBeRetriedWithTheApprovedName() {
        String owner = owner();
        var work = works.create(owner, new WorkApi.Draft("", "", "故事", "", "", "歌曲"));
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(wav()));
        when(gateway.check(Kind.ARTIST_NAME, "等待复审")).thenReturn(decision(Status.PENDING, "ad"));
        assertEquals("TEXT_REVIEW_PENDING", assertThrows(DomainException.class,
                () -> profiles.reviewPublicationName(owner, work.id(), asset.id(), "等待复审")).code());
        assertFalse(profiles.selection(owner, work.id()).profileReady());
        texts.decide(pending(owner, Kind.ARTIST_NAME).id(), true, "operator", "");
        assertEquals("等待复审", profiles.mine(owner).stageName());
        assertTrue(profiles.selection(owner, work.id()).profileReady());
    }

    @Test void pendingDescriptionIsVisibleOnlyAsAStatusForItsOwnerAndRejectKeepsThePublicText() {
        String owner = owner();
        save(owner, "艺人", "");
        profiles.setPublished(owner, true);
        var work = works.create(owner, new WorkApi.Draft("", "", "故事", "", "", "歌曲"));
        var revision = lyrics.save(owner, work.id(), 0, "歌曲", "这是一首歌曲");
        lyrics.confirm(owner, work.id(), revision.id());
        var audio = media.importAudio(owner, work.id(), new ByteArrayInputStream(wav()));
        var release = profiles.publishSong(owner, work.id(), audio.id(), null, "歌曲");
        profiles.publishToDiscover(owner, work.id(), release.version());

        assertEquals("旧歌曲简介", songs.description(release.id(), release.version(), owner, "旧歌曲简介").text());
        when(gateway.check(Kind.SONG_DESCRIPTION, "等待复审")).thenReturn(decision(Status.PENDING, "ad"));
        var submitted = songs.description(release.id(), release.version(), owner, "等待复审");
        assertEquals("旧歌曲简介", submitted.text());
        assertEquals(Status.PENDING, submitted.review().status());
        var guest = songs.detail(release.id(), release.version(), null);
        assertEquals("旧歌曲简介", guest.description());
        assertNull(guest.descriptionReview());
        var review = pending(owner, Kind.SONG_DESCRIPTION);
        assertEquals(release.version(), review.version());
        texts.decide(review.id(), false, "operator", "请移除外部联系方式。");
        var author = songs.detail(release.id(), release.version(), owner);
        assertEquals("请移除外部联系方式。", author.descriptionReview().note());
        assertEquals("旧歌曲简介", author.description());

        when(gateway.check(Kind.SONG_DESCRIPTION, "复审通过的简介")).thenReturn(decision(Status.PENDING, "ad"));
        songs.description(release.id(), release.version(), owner, "复审通过的简介");
        texts.decide(pending(owner, Kind.SONG_DESCRIPTION).id(), true, "operator", "");
        assertEquals("复审通过的简介", songs.detail(release.id(), release.version(), null).description());
    }

    @Test void providerClassificationFailsClosedForAnUnrecognizedResponse() {
        assertEquals(Status.APPROVED, classification("normal", null));
        assertEquals(Status.PENDING, classification("ad", "{\"riskLevel\":\"medium\"}"));
        assertEquals(Status.REJECTED, classification("violence", "{\"riskLevel\":\"high\"}"));
        assertEquals(Status.PENDING, classification("unknown", "{}"));
    }

    @Test void completedCleanReceiptRequiresExplicitEmptyFindingsAndNoManualReview() {
        var data = new TextModerationResponseBodyData().setLabels("").setReason("");
        var body = new TextModerationResponseBody().setCode(200).setMessage("OK").setRequestId("request-123").setData(data);
        var response = new TextModerationResponse().setStatusCode(200).setBody(body);
        var clean = AliyunTextModeration.classify(response, json);
        assertEquals(Status.APPROVED, clean.status());
        assertEquals("request-123", clean.requestId());
        data.setLabels(null);
        assertEquals(Status.PENDING, AliyunTextModeration.classify(response, json).status());
        data.setLabels("").setReason(null);
        assertEquals(Status.PENDING, AliyunTextModeration.classify(response, json).status());
        data.setReason("").setManualTaskId("manual-review");
        assertEquals(Status.PENDING, AliyunTextModeration.classify(response, json).status());
        data.setManualTaskId(null).setDescriptions("requires review");
        assertEquals(Status.PENDING, AliyunTextModeration.classify(response, json).status());
        data.setDescriptions(null);
        body.setRequestId(" ");
        assertEquals(Status.PENDING, AliyunTextModeration.classify(response, json).status());
        body.setRequestId("request-123").setMessage(null);
        assertEquals(Status.PENDING, AliyunTextModeration.classify(response, json).status());
    }

    private Status classification(String labels, String reason) {
        var data = new TextModerationResponseBodyData().setLabels(labels).setReason(reason);
        var body = new TextModerationResponseBody().setCode(200).setData(data);
        return AliyunTextModeration.classify(new TextModerationResponse().setStatusCode(200).setBody(body), json).status();
    }

    private String owner() {
        var visitor = identity.create();
        var id = UUID.randomUUID().toString();
        return identity.signInWithGoogle(visitor.token(), visitor.creatorId(), id, id + "@example.test", "测试").creatorId();
    }

    private ArtistProfileService.MyProfile save(String owner, String name, String bio) {
        return profileEditors.saveProfile(owner, name, bio, null, false, null, false, null);
    }

    private TextReviewWorkflow.PendingReview pending(String owner, Kind kind) {
        return texts.pending().stream().filter(row -> row.owner().equals(owner) && row.kind() == kind).findFirst().orElseThrow();
    }

    private static AliyunTextModeration.Decision decision(Status status, String label) {
        return new AliyunTextModeration.Decision(status, "fixture-request", label);
    }

    private static byte[] wav() {
        return ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(40)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short)1).putShort((short)1).putInt(8000).putInt(16000)
                .putShort((short)2).putShort((short)16).put("data".getBytes(StandardCharsets.US_ASCII))
                .putInt(4).putInt(0).array();
    }
}
