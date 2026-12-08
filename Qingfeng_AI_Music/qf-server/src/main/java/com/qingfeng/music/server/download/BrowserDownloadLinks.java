package com.qingfeng.music.server.download;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.MediaCdnSigner;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** A short-lived bearer capability for one already purchased recording; never an account session. */
@Service @Profile({"mysql", "test"})
public class BrowserDownloadLinks {
    public static final String PUBLIC_PATH = "/api/public/download-links";
    private static final long LIFETIME = 900;
    private static final Pattern PRIVATE = Pattern.compile("app/works/([A-Za-z0-9-]{1,80})/audio/([A-Za-z0-9-]{1,80})/download");
    private static final Pattern GIFT = Pattern.compile("public/gifts/[A-Za-z0-9_-]{43}/download");
    private final MediaApi media;
    private final DownloadEntitlements accounts;
    private final SharedDownloadGrants gifts;
    private final String key;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public BrowserDownloadLinks(MediaApi media, DownloadEntitlements accounts, SharedDownloadGrants gifts,
            MediaCdnSigner cdn, @Value("${qingfeng.download.handoff-key:}") String key) {
        this(media, accounts, gifts, key.isBlank() ? cdn.primaryKey() : key, Clock.systemUTC());
    }
    BrowserDownloadLinks(MediaApi media, DownloadEntitlements accounts, SharedDownloadGrants gifts, String key, Clock clock) {
        this.media = media; this.accounts = accounts; this.gifts = gifts; this.key = key; this.clock = clock;
    }
    public record Link(String path, Instant expiresAt) {}
    public record File(MediaApi.Content content, String filename) {}
    public boolean available() { return key != null && key.length() >= 16; }

    public Link issue(CreatorPrincipal principal, String source, String filename) {
        requireKey();
        String owner = accounts.verifiedOwner(principal);
        var content = authorized(owner, source);
        String name = filename == null ? "song" : filename;
        name = name.replaceAll("[\\p{Cntrl}\\p{Cf}<>:\"/\\\\|?*]+", "_").strip();
        if (name.length() > 120) name = name.substring(0, 120);
        name = name.replaceFirst("(?i)\\.(mp3|wav)$", "");
        if (name.isBlank() || name.matches("[. ]+")) name = "song";
        name += "audio/wav".equals(content.contentType()) ? ".wav" : ".mp3";
        var expiry = clock.instant().plusSeconds(LIFETIME);
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                String.join("\n", owner, source, name, Long.toString(expiry.getEpochSecond()), UUID.randomUUID().toString()).getBytes(StandardCharsets.UTF_8));
        return new Link(PUBLIC_PATH + "/" + payload + "." + signature(payload), expiry);
    }
    public File resolve(String token) {
        requireKey();
        try {
            if (token == null || !token.matches("[A-Za-z0-9_-]{1,2048}\\.[A-Za-z0-9_-]{43}")) throw invalid();
            String[] pair = token.split("\\.", -1);
            if (!MessageDigest.isEqual(signature(pair[0]).getBytes(StandardCharsets.US_ASCII), pair[1].getBytes(StandardCharsets.US_ASCII))) throw invalid();
            String[] fields = new String(Base64.getUrlDecoder().decode(pair[0]), StandardCharsets.UTF_8).split("\n", -1);
            if (fields.length != 5) throw invalid();
            long until = Long.parseLong(fields[3]), now = clock.instant().getEpochSecond();
            if (until <= now || until > now + LIFETIME) throw invalid();
            accounts.verifiedOwner(new CreatorPrincipal(fields[0]));
            return new File(authorized(fields[0], fields[1]), fields[2]);
        } catch (IllegalArgumentException e) { throw invalid(); }
    }
    private MediaApi.Content authorized(String owner, String source) {
        if (source == null) throw invalid();
        var match = PRIVATE.matcher(source);
        MediaApi.Content content;
        if (match.matches()) {
            // Revalidate ownership even for previously paid work-level entitlements.
            media.get(owner, match.group(1), match.group(2));
            if (!accounts.unlocked(owner, match.group(1), match.group(2)))
                throw new DomainException("DOWNLOAD_LOCKED", "请先解锁下载。");
            content = media.open(owner, match.group(1), match.group(2));
        } else if (GIFT.matcher(source).matches()) {
            content = gifts.contentForToken(owner, source.split("/")[2]);
        } else throw invalid();
        if (content == null || content.size() <= 0 || !java.util.Set.of("audio/mpeg", "audio/mp3", "audio/wav").contains(content.contentType())) throw invalid();
        return content;
    }
    private void requireKey() {
        if (key == null || key.length() < 16) throw new DomainException("DOWNLOAD_LINK_UNAVAILABLE", "下载链接暂不可用，请稍后重试；已解锁的版本不会重复扣费。");
    }
    private String signature(String payload) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(("qf-browser-download-v1\n" + payload).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
    private static DomainException invalid() { return new DomainException("DOWNLOAD_LINK_EXPIRED", "下载链接已失效，请回到原页面重新获取；已解锁的版本不会重复扣费。"); }
}
