package com.qingfeng.music.server.web;

import com.qingfeng.music.server.download.DownloadEntitlements;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.app.MediaController;
import com.qingfeng.music.server.web.publicapi.ArtistPageApiController;
import com.qingfeng.music.server.web.publicapi.GiftController;
import com.qingfeng.music.sharing.api.SharingApi;
import java.io.ByteArrayInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * Web 层分支集成测试：Controller + MediaCdnSigner + AudioResponse 真实协作，
 * 仅对领域接口打桩。不启动 Spring、不连数据库、不访问生产资源。
 */
class CdnRedirectIntegrationTest {
    @Test void publicRecordingsSignOnlyValidatedStorageReferencesWithoutOpeningTheOriginal() {
        var profiles=mock(ArtistProfileService.class);
        var artist=new ArtistPageApiController(profiles);
        var discover=new com.qingfeng.music.server.web.publicapi.DiscoverController(profiles);
        var signer=signer(true);
        org.springframework.test.util.ReflectionTestUtils.setField(artist,"cdn",signer);
        org.springframework.test.util.ReflectionTestUtils.setField(discover,"cdn",signer);
        var ref=audioRef("oss:"+ID+".mp3");
        when(profiles.publicAudioRef("artist","song",1)).thenReturn(ref);
        when(profiles.legacyPublicAudioRef("artist","song",1)).thenReturn(ref);
        when(profiles.discoverAudioRef(ID,1)).thenReturn(ref);
        for(var response:java.util.List.of(artist.audio("artist","song",1,null),artist.legacyAudio("artist","song",1,null),discover.audio(java.util.UUID.fromString(ID),1,null))){
            assertEquals(HttpStatus.FOUND,response.getStatusCode());
            assertTrue(response.getHeaders().getLocation().getPath().endsWith(ID+".mp3"));
            assertEquals("no-store",response.getHeaders().getCacheControl());
        }
        verify(profiles,never()).publicAudio(anyString(),anyString(),anyLong());
        verify(profiles,never()).legacyPublicAudio(anyString(),anyString(),anyLong());
        verify(profiles,never()).discoverAudio(anyString(),anyLong());
        when(profiles.publicAudioRef("artist","revoked",1)).thenThrow(new DomainException("NOT_FOUND","不可访问"));
        assertThrows(DomainException.class,()->artist.audio("artist","revoked",1,null));
    }
    @Test void coverResponsesAcceptTheStoredCoverLimitAndRejectLargerObjectsBeforeOpeningThem() {
        int limit = 5 * 1024 * 1024;
        var valid = new MediaApi.Content(limit, "image/jpeg", "cover.jpg",
                () -> new ByteArrayInputStream(new byte[limit]));
        assertEquals(limit, AudioResponse.cover(valid).getHeaders().getContentLength());

        var source = mock(MediaApi.Source.class);
        var oversized = new MediaApi.Content(limit + 1L, "image/jpeg", "cover.jpg", source);
        assertEquals("COVER_STORAGE_UNAVAILABLE",
                assertThrows(DomainException.class, () -> AudioResponse.cover(oversized)).code());
        verifyNoInteractions(source);
    }
    private static final String ID = "123e4567-e89b-12d3-a456-426614174000";
    private static final CreatorPrincipal OWNER = new CreatorPrincipal("creator-1");

    private MediaCdnSigner signer(boolean enabled){
        return new MediaCdnSigner(enabled,"https://cdn.example.com","primary-key","backup-key",600,"0","qingfeng/audio/","qingfeng/covers/");
    }
    private MediaApi.Content content(){
        return new MediaApi.Content(12,"audio/mpeg","song.mp3",()->new ByteArrayInputStream(new byte[12]));
    }
    private MediaApi.MediaRef audioRef(String key){return new MediaApi.MediaRef(key,12,"audio/mpeg","song.mp3");}
    private MediaApi.MediaRef coverRef(String key){return new MediaApi.MediaRef(key,12,"image/jpeg","cover.jpg");}

    @Test void ossAudioIssues302WithNoStoreAndNoReferrerWithoutOpeningStream(){
        MediaApi media=mock(MediaApi.class);
        when(media.locate("creator-1","w1","a1")).thenReturn(audioRef("oss:"+ID+".mp3"));
        ResponseEntity<Resource> response=new MediaController(media,signer(true),mock(DownloadEntitlements.class)).audio(OWNER,"w1","a1",false);
        assertEquals(HttpStatus.FOUND,response.getStatusCode());
        assertEquals("no-store",response.getHeaders().getCacheControl());
        assertEquals("no-referrer",response.getHeaders().getFirst("Referrer-Policy"));
        assertTrue(response.getHeaders().getLocation().toString().contains("/qingfeng/audio/"+ID+".mp3"));
        assertTrue(response.getHeaders().getLocation().toString().contains("auth_key="));
        verify(media,never()).open(anyString(),anyString(),anyString());
    }

    @Test void privatePreviewKeepsOwnerChecksAtTheOriginWithCdnAndMemberPricingEnabled() {
        var media = mock(MediaApi.class);
        var downloads = mock(DownloadEntitlements.class);
        when(downloads.memberPricing()).thenReturn(true);
        when(media.open("creator-1","w1","a1")).thenReturn(content());
        var controller = new MediaController(media, signer(true), downloads);
        var response = controller.audio(OWNER,"w1","a1",false,"bytes=0-1");
        assertEquals(HttpStatus.PARTIAL_CONTENT,response.getStatusCode());
        assertNull(response.getHeaders().getLocation());
        assertEquals("no-store",response.getHeaders().getCacheControl());
        verify(media).open("creator-1","w1","a1");
        verify(media,never()).locate(anyString(),anyString(),anyString());
        verify(downloads).memberPricing();
        verifyNoMoreInteractions(downloads);
    }

    @Test void downloadAndLocalKeysFallBackToOriginalStreaming(){
        MediaApi media=mock(MediaApi.class);
        when(media.open("creator-1","w1","a1")).thenReturn(content());
        var downloads=mock(com.qingfeng.music.server.download.DownloadEntitlements.class);
        when(downloads.verifiedOwner(OWNER)).thenReturn("creator-1");when(downloads.unlocked("creator-1","w1","a1")).thenReturn(true);
        MediaController controller=new MediaController(media,signer(true),downloads);
        ResponseEntity<Resource> download=controller.audio(OWNER,"w1","a1",true);
        assertEquals(HttpStatus.OK,download.getStatusCode());
        assertTrue(download.getHeaders().getContentDisposition().isAttachment());
        assertEquals("no-store",download.getHeaders().getCacheControl());
        verify(media,never()).locate(anyString(),anyString(),anyString());

        when(media.locate("creator-1","w1","a1")).thenReturn(audioRef("local:"+ID+".mp3"));
        ResponseEntity<Resource> local=controller.audio(OWNER,"w1","a1",false);
        assertEquals(HttpStatus.OK,local.getStatusCode());
        assertNull(local.getHeaders().getLocation());
        verify(media,times(2)).open("creator-1","w1","a1");
    }

    @Test void disabledCdnNeverRedirectsAndSkipsAllExtraLookups(){
        MediaApi media=mock(MediaApi.class);
        when(media.open("creator-1","w1","a1")).thenReturn(content());
        when(media.locate("creator-1","w1","a1")).thenReturn(audioRef("oss:"+ID+".mp3"));
        ResponseEntity<Resource> response=new MediaController(media,signer(false),mock(DownloadEntitlements.class)).audio(OWNER,"w1","a1",false);
        assertEquals(HttpStatus.OK,response.getStatusCode());
        assertNull(response.getHeaders().getLocation());
        // CDN 关闭时行为必须与改动前一致，不得额外触发授权与文件存在性检查。
        verify(media,never()).locate(anyString(),anyString(),anyString());

        SharingApi sharing=mock(SharingApi.class);
        when(sharing.audio("token")).thenReturn(content());
        when(sharing.cover("token")).thenReturn(new MediaApi.Content(12,"image/jpeg","cover.jpg",()->new ByteArrayInputStream(new byte[12])));
        GiftController controller=new GiftController(sharing,null,null);
        assertEquals(HttpStatus.OK,controller.audio("token",false).getStatusCode());
        assertEquals(HttpStatus.OK,controller.cover("token").getStatusCode());
        verify(sharing,never()).audioRef(anyString());
        verify(sharing,never()).coverRef(anyString());
    }

    @Test void revocableArtistAudioKeepsEachRangeRequestAtTheOrigin() {
        var profiles = mock(ArtistProfileService.class);
        when(profiles.publicAudio("artist", "song", 3)).thenReturn(content());
        var response = new ArtistPageApiController(profiles).audio("artist", "song", 3, "bytes=0-7");
        assertEquals(HttpStatus.PARTIAL_CONTENT, response.getStatusCode());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertNull(response.getHeaders().getLocation());
        verify(profiles).publicAudio("artist", "song", 3);
    }

    @Test void onlyTheCurrentPublishedCoverCanBeReadAtTheOrigin() {
        var profiles = mock(ArtistProfileService.class);
        var content = new MediaApi.Content(12, "image/jpeg", "cover.jpg", () -> new ByteArrayInputStream(new byte[12]));
        when(profiles.publicCover("artist", "song", 3)).thenReturn(content);
        when(profiles.publicCover("artist", "song", 2)).thenThrow(new DomainException("NOT_FOUND", "missing"));
        var controller = new ArtistPageApiController(profiles);
        var response = controller.cover("artist", "song", 3);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertNull(response.getHeaders().getLocation());
        assertThrows(DomainException.class, () -> controller.cover("artist", "song", 2));
        verify(profiles, never()).publicCoverRef(anyString(), anyString(), anyLong());
    }

    @Test void anUnavailableArtistVersionStopsBeforeStreaming() {
        var profiles = mock(ArtistProfileService.class);
        var unavailable = new DomainException("ARTIST_NOT_FOUND", "Song is no longer public at this version");
        when(profiles.publicAudio("artist", "song", 2)).thenThrow(unavailable);
        assertSame(unavailable, assertThrows(DomainException.class,
            () -> new ArtistPageApiController(profiles).audio("artist", "song", 2, null)));
        verify(profiles, never()).publicAudioRef(anyString(), anyString(), anyLong());
    }

    @Test void ownerDownloadUsesTheRequestedUnicodeVersionNameAndAudioFormat() {
        MediaApi media=mock(MediaApi.class);
        when(media.open("creator-1","w1","a1")).thenReturn(new MediaApi.Content(
            12,"audio/wav","asset.wav",()->new ByteArrayInputStream(new byte[12])));
        var downloads=mock(com.qingfeng.music.server.download.DownloadEntitlements.class);
        when(downloads.verifiedOwner(OWNER)).thenReturn("creator-1");
        when(downloads.unlocked("creator-1","w1","a1")).thenReturn(true);
        var controller=new MediaController(media,signer(true),downloads);
        var download=controller.audio(OWNER,"w1","a1",true,null,"晚风/新版 · 版本 2");
        assertEquals("晚风_新版 · 版本 2.wav",download.getHeaders().getContentDisposition().getFilename());
    }

    @Test void authorizationFailureFailsClosedAndReRunsOpen(){
        MediaApi media=mock(MediaApi.class);
        DomainException denied=new DomainException("MEDIA_NOT_FOUND","音频不存在");
        when(media.locate("creator-1","w1","a1")).thenThrow(denied);
        when(media.open("creator-1","w1","a1")).thenThrow(denied);
        assertThrows(DomainException.class,()->new MediaController(media,signer(true),mock(DownloadEntitlements.class)).audio(OWNER,"w1","a1",false));
        verify(media).open("creator-1","w1","a1");
    }

    @Test void posterCoverRemainsSameOriginWithCdnEnabledAndRevocationStillApplies(){
        SharingApi sharing=mock(SharingApi.class);
        when(sharing.cover("token")).thenReturn(new MediaApi.Content(12,"image/jpeg","cover.jpg",()->new ByteArrayInputStream(new byte[12])));
        GiftController controller=new GiftController(sharing,null,null);
        var response=controller.cover("token");
        assertEquals(HttpStatus.OK,response.getStatusCode());assertNull(response.getHeaders().getLocation());
        verify(sharing,never()).coverRef(anyString());
        when(sharing.cover("token")).thenThrow(new DomainException("SHARE_NOT_FOUND","已撤销"));
        assertThrows(DomainException.class,()->controller.cover("token"));
    }

    @Test void revocableGiftChecksAudioAndCoverAtTheOrigin() {
        SharingApi sharing = mock(SharingApi.class);
        when(sharing.audioRef("token")).thenReturn(audioRef("oss:" + ID + ".mp3"));
        when(sharing.coverRef("token")).thenReturn(coverRef("oss:qingfeng/covers/" + ID + ".jpg"));
        when(sharing.audio("token")).thenReturn(content());
        when(sharing.cover("token")).thenReturn(new MediaApi.Content(12, "image/jpeg", "cover.jpg", () -> new ByteArrayInputStream(new byte[12])));
        var controller = new GiftController(sharing,null,null);
        var audio = controller.audio("token", false, "bytes=2-5");
        var cover = controller.cover("token");
        assertEquals(HttpStatus.PARTIAL_CONTENT, audio.getStatusCode());
        assertEquals(HttpStatus.OK, cover.getStatusCode());
        for (var response : java.util.List.of(audio, cover)) {
            assertNull(response.getHeaders().getLocation());
            assertEquals("no-store", response.getHeaders().getCacheControl());
        }
    }

    @Test void giftDownloadAndRevocationNeverIssue302(){
        SharingApi sharing=mock(SharingApi.class);
        when(sharing.audio("token")).thenReturn(content());
        var downloads=mock(com.qingfeng.music.server.download.DownloadEntitlements.class);
        var grants=mock(com.qingfeng.music.server.download.SharedDownloadGrants.class);
        when(downloads.verifiedOwner(OWNER)).thenReturn("creator-1");when(grants.contentForToken("creator-1","token")).thenReturn(content());
        GiftController controller=new GiftController(sharing,downloads,grants);
        assertEquals(HttpStatus.OK,controller.audio("token",true,null,OWNER).getStatusCode());
        verify(sharing,never()).audioRef(anyString());

        DomainException revoked=new DomainException("SHARE_NOT_FOUND","礼物已撤销");
        when(sharing.audioRef("revoked")).thenThrow(revoked);
        when(sharing.audio("revoked")).thenThrow(revoked);
        assertThrows(DomainException.class,()->controller.audio("revoked",false));
        when(sharing.coverRef("revoked")).thenThrow(revoked);
        when(sharing.cover("revoked")).thenThrow(revoked);
        assertThrows(DomainException.class,()->controller.cover("revoked"));
    }

    @Test void missingCoverFallsBackAndDoesNotSign(){
        SharingApi sharing=mock(SharingApi.class);
        when(sharing.cover("token")).thenReturn(new MediaApi.Content(12,"image/jpeg","cover.jpg",()->new ByteArrayInputStream(new byte[12])));
        when(sharing.coverRef("token")).thenThrow(new DomainException("COVER_NOT_FOUND","礼物使用默认封面"));
        ResponseEntity<Resource> response=new GiftController(sharing,null,null).cover("token");
        assertEquals(HttpStatus.OK,response.getStatusCode());
        assertNull(response.getHeaders().getLocation());
    }
}
