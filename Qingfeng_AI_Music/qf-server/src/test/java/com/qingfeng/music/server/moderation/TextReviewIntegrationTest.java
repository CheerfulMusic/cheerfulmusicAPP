package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.models.TextModerationResponse;
import com.aliyun.green20220302.models.TextModerationResponseBody;
import com.aliyun.green20220302.models.TextModerationResponseBody.TextModerationResponseBodyData;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.artist.ArtistProfileService;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ActiveProfiles("test")
@Sql(scripts = {"/db/migration/V56__discover_song_community.sql", "/db/migration/V65__text_moderation.sql"},
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:text_moderation;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.text-review.enabled=true"
})
class TextReviewIntegrationTest {
    @MockitoBean AliyunTextModeration gateway;
    @Autowired TextReviewWorkflow texts;
    @Autowired ImageModerationWorkflow profileEditors;
    @Autowired ArtistProfileService profiles;
    @Autowired DiscoverSongService songs;
    @Autowired IdentityApi identity;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired MediaApi media;
    @Autowired ObjectMapper json;

    @BeforeEach void approveByDefault() {
        when(gateway.check(any(), anyString())).thenReturn(decision(Status.APPROVED, "normal"));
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
