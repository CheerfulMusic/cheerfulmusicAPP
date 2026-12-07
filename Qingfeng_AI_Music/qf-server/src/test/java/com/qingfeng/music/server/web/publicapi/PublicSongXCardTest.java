package com.qingfeng.music.server.web.publicapi;

import com.qingfeng.music.lyrics.playback.PlaybackLyricsRepository;
import com.qingfeng.music.server.web.publicapi.PublicSongController.Song;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicSongXCardTest {
    private static final String ID = "A".repeat(43);
    private static final String ORIGIN = "https://cheerfulmusic.com";

    @Test void usesAConfiguredSiteHandleOnlyInTheOptInCard() throws Exception {
        var controller = controller(" @fixture_account ");
        var cardRequest = new MockHttpServletRequest("HEAD", "/song/" + ID);
        cardRequest.addParameter("card", "x");
        String player = controller.page(ID, cardRequest).getBody();
        assertTrue(player.contains("name=\"twitter:site\" content=\"@fixture_account\""));
        assertTrue(player.contains("name=\"twitter:player\" content=\"" + ORIGIN + "/song/" + ID + "/x-player\""));

        var ordinaryRequest = new MockHttpServletRequest("HEAD", "/song/" + ID);
        String summary = controller.page(ID, ordinaryRequest).getBody();
        assertFalse(summary.contains("name=\"twitter:site\""));
        assertFalse(summary.contains("name=\"twitter:player\""));
    }

    @Test void rejectsAnInvalidSiteHandle() {
        assertThrows(IllegalArgumentException.class, () -> controller("https://x.com/fixture_account"));
    }

    @Test void qrHandoffShowsTheChosenShareGuideAndKeepsTheNormalListeningUrl() throws Exception {
        var controller = controller("");
        var friend = new MockHttpServletRequest("GET", "/song/" + ID);
        friend.addParameter("wechatShare", "friend");
        var full = controller.page(ID, friend);
        assertEquals("noindex", full.getHeaders().getFirst("X-Robots-Tag"));
        assertTrue(full.getBody().contains("class=\"wechat-menu-arrow\""));
        assertTrue(full.getBody().contains("② 选择「发送给朋友」"));
        assertTrue(full.getBody().contains("property=\"og:url\" content=\"" + ORIGIN + "/song/" + ID + "\""));
        assertFalse(full.getBody().contains("<audio"));

        String code = ID.substring(0, 22);
        var timeline = new MockHttpServletRequest("GET", "/s/" + code);
        timeline.addParameter("wechatShare", "timeline");
        String shortGuide = controller.shortPage(code, timeline).getBody();
        assertTrue(shortGuide.contains("② 选择「分享到朋友圈」"));
        assertTrue(shortGuide.contains("property=\"og:url\" content=\"" + ORIGIN + "/s/" + code + "\""));
        assertTrue(shortGuide.contains(ORIGIN + "/api/songs/" + ID + "/thumbnail.png"));
        assertFalse(shortGuide.contains("<audio"));

        var menu = new MockHttpServletRequest("GET", "/s/" + code);
        menu.addParameter("wechatShare", "1");
        String menuGuide = controller.shortPage(code, menu).getBody();
        assertTrue(menuGuide.contains("<h1>分享到微信</h1>"));
        assertTrue(menuGuide.contains("② 选择「发送给朋友」或「分享到朋友圈」"));
        assertTrue(menuGuide.contains("property=\"og:url\" content=\"" + ORIGIN + "/s/" + code + "\""));
        assertFalse(menuGuide.contains("<audio"));

        menu.addParameter("lang", "en");
        String englishGuide = controller.shortPage(code, menu).getBody();
        assertTrue(englishGuide.contains("<h1>Share to WeChat</h1>"));
        assertTrue(englishGuide.contains("② Choose Send to Chat or Share to Moments"));
        assertTrue(englishGuide.contains("property=\"og:url\" content=\"" + ORIGIN + "/s/" + code + "?lang=en\""));
    }

    @Test void thumbnailRejectsOversizedSourceBytesAndDimensions() throws Exception {
        assertNull(PublicSongController.thumbnailBytes(new ByteArrayInputStream(new byte[5 * 1024 * 1024 + 1])));

        var image = new BufferedImage(8001, 1, BufferedImage.TYPE_INT_RGB);
        var encoded = new ByteArrayOutputStream();
        ImageIO.write(image, "png", encoded);
        assertNull(PublicSongController.thumbnailBytes(new ByteArrayInputStream(encoded.toByteArray())));
    }

    private PublicSongController controller(String site) {
        var access = mock(PublicSongAccess.class);
        var grant = new PublicSongAccess.Grant("share", "Song", "Singer", "work", "audio", null, "owner", null);
        when(access.require(ID)).thenReturn(grant);
        when(access.resolveShortCode(ID.substring(0, 22))).thenReturn(ID);
        var db = mock(JdbcTemplate.class);
        String media = ORIGIN + "/api/songs/" + ID;
        when(db.queryForObject(anyString(), ArgumentMatchers.<RowMapper<Song>>any(), eq(grant.id())))
                .thenReturn(new Song(grant.title(), grant.creator(), ORIGIN + "/song/" + ID, media + "/cover",
                        media + "/thumbnail.png", media + "/audio", "", null, null));
        return new PublicSongController(access, null, null, mock(PlaybackLyricsRepository.class), db, ORIGIN, site,
                new ClassPathResource("song.html"), new ClassPathResource("song-x-player.html"),
                new ClassPathResource("static/brand/share-default-cover.png"));
    }
}
