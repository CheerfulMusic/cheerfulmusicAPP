package com.qingfeng.music.server.web;

import com.qingfeng.music.server.web.util.SongShareTitle;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.util.HtmlUtils;

public final class WechatSongSharePage {
    public enum Destination { MENU, FRIEND, TIMELINE }

    private static final ClassPathResource TEMPLATE = new ClassPathResource("/wechat-song-share.html", WechatSongSharePage.class);

    private WechatSongSharePage() {}

    public static Optional<Destination> destination(HttpServletRequest request) {
        String value = request.getParameter("wechatShare");
        if ("1".equals(value)) return Optional.of(Destination.MENU);
        if ("friend".equals(value)) return Optional.of(Destination.FRIEND);
        if ("timeline".equals(value)) return Optional.of(Destination.TIMELINE);
        return Optional.empty();
    }

    public static String render(Destination destination, boolean english, String title, String creator,
            String url, String cover, String description) throws IOException {
        String heading = switch (destination) {
            case MENU -> english ? "Share to WeChat" : "分享到微信";
            case FRIEND -> english ? "Send to WeChat friends" : "发给微信好友";
            case TIMELINE -> english ? "Share to WeChat Moments" : "分享到朋友圈";
        };
        String instruction = switch (destination) {
            case MENU -> english ? "Tap … in WeChat, then choose Send to Chat or Share to Moments."
                    : "点微信右上角「…」，选择「发送给朋友」或「分享到朋友圈」。";
            case FRIEND -> english ? "Tap … in WeChat, then choose Send to Chat." : "点微信右上角「…」，选择「发送给朋友」。";
            case TIMELINE -> english ? "Tap … in WeChat, then choose Share to Moments." : "点微信右上角「…」，选择「分享到朋友圈」。";
        };
        String credit = creator == null ? "" : creator.strip();
        String friendTitle = credit.isEmpty() ? title : title + " · " + credit;
        String summary = description == null || description.isBlank()
                ? (english ? "Listen to this song on Cheerful Music." : "在青风音乐收听这首歌。") : description;
        return TEMPLATE.getContentAsString(StandardCharsets.UTF_8).formatted(
                english ? "en" : "zh-CN", heading, escape(url), escape(friendTitle), escape(cover), escape(summary),
                escape(url), escape(SongShareTitle.forTimeline(title, credit)), heading, escape(cover), escape(title),
                escape(credit), instruction);
    }

    public static ResponseEntity<String> response(String html) {
        return ResponseEntity.ok().contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore()).header("X-Robots-Tag", "noindex")
                .header("Referrer-Policy", "no-referrer").body(html);
    }

    private static String escape(String value) { return HtmlUtils.htmlEscape(value, "UTF-8"); }
}
