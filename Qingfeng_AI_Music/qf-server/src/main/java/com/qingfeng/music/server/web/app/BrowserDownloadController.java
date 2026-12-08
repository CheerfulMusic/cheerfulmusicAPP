package com.qingfeng.music.server.web.app;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.server.download.BrowserDownloadLinks;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.AudioResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile({"mysql", "test"})
public class BrowserDownloadController {
    private final BrowserDownloadLinks links;
    public BrowserDownloadController(BrowserDownloadLinks links) { this.links = links; }
    @GetMapping("/api/app/download-links/status")
    public java.util.Map<String, Boolean> status() { return java.util.Map.of("available", links.available()); }
    public record Request(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max=250) String source,
            @jakarta.validation.constraints.Size(max=150) String filename) {}
    @PostMapping("/api/app/download-links")
    public BrowserDownloadLinks.Link issue(@AuthenticationPrincipal CreatorPrincipal principal, @jakarta.validation.Valid @RequestBody Request request) {
        return links.issue(principal, request.source(), request.filename());
    }
    @GetMapping(BrowserDownloadLinks.PUBLIC_PATH + "/{token}")
    public ResponseEntity<String> page(@PathVariable String token) {
        try {
            var file = links.resolve(token);
            return html(200, "<h1>下载歌曲 / Download song</h1><p>" + escape(file.filename()) + "</p>"
                    + "<p>无需重新登录。链接在生成后15分钟内有效，请勿转发。<br>No sign-in needed. Valid for 15 minutes after creation. Keep this link private.</p>"
                    + "<p><a download rel=\"noreferrer\" href=\"" + BrowserDownloadLinks.PUBLIC_PATH + "/" + token + "/file\">保存音频 / Save audio</a></p>"
                    + "<p>若仍在社交App内，请复制当前链接到 Safari 或 Chrome 打开。<br>In a social app? Copy this link into Safari or Chrome.</p>");
        } catch (DomainException failure) {
            return html(410, "<h1>链接已失效 / Link unavailable</h1><p>请回原页面重新获取，已解锁版本不会重复扣费。<br>Get a new link from the original page. An unlocked recording will not be charged again.</p>");
        }
    }
    @GetMapping(BrowserDownloadLinks.PUBLIC_PATH + "/{token}/file")
    public ResponseEntity<Resource> file(@PathVariable String token, @RequestHeader(value="Range", required=false) String range) {
        try {
            var file = links.resolve(token);
            return AudioResponse.from(file.content(), true, range, file.filename());
        } catch (DomainException failure) {
            return ResponseEntity.status(410).cacheControl(CacheControl.noStore()).header("Referrer-Policy", "no-referrer").build();
        }
    }
    private static ResponseEntity<String> html(int status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.parseMediaType("text/html;charset=UTF-8")).cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer").header("X-Robots-Tag", "noindex, nofollow")
                .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
                .body("<!doctype html><html lang=\"zh-CN\"><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><title>Cheerful Music · Download</title>"
                    + "<style>body{font:16px/1.7 system-ui;color:#302526;background:#fffafb;margin:8vh auto;padding:24px;max-width:560px;overflow-wrap:anywhere}h1{font-size:26px}a{display:inline-block;background:#ff4635;color:white;padding:14px 24px;border-radius:24px;text-decoration:none}</style><main>" + body + "</main></html>");
    }
    private static String escape(String value) { return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;"); }
}
