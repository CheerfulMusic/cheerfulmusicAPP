package com.qingfeng.music.server.download;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.media.api.MediaApi;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** V1 purchases cover a work. Membership purchases cover the specific recording. */
@Service
@Profile({"mysql", "test"})
public class DownloadEntitlements {
    public static final long PRICE = 15;
    private static final long PREVIOUS_RECORDING_PRICE = 19;
    private static final long PREVIOUS_PRICE = 15;
    private static final long LEGACY_PRICE = 10;
    private final JdbcTemplate jdbc;
    private final CreditsLedger ledger;

    private final MusicMembershipAccess access;
    public DownloadEntitlements(JdbcTemplate jdbc, CreditsLedger ledger, MusicMembershipAccess access) {
        this.access=access;
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    public long price() { return access.enabled() ? PRICE : PREVIOUS_PRICE; }
    public void requireMember(String owner) { access.requireMember(owner); }
    public boolean memberPricing() { return access.enabled(); }

    public boolean unlocked(String owner, String work,String asset) {
        requireMember(owner);
        // Preserve download rights purchased before the price change.
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE entry_type='DEBIT' AND reference_id=? AND owner_id=? AND amount IN (?, ?)", Integer.class, reference(owner, work), owner, -LEGACY_PRICE, -PREVIOUS_PRICE);
        if (count != null && count > 0) return true;
        Integer recording=jdbc.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE entry_type='DEBIT' AND reference_id=? AND owner_id=? AND amount IN (?, ?)",
                Integer.class,assetReference(owner,asset),owner,-PRICE,-PREVIOUS_RECORDING_PRICE);
        return recording != null && recording>0;
    }

    public String verifiedOwner(com.qingfeng.music.server.security.CreatorPrincipal principal) {
        if (principal == null) throw new DomainException("DOWNLOAD_LOGIN_REQUIRED", "请先登录后下载。");
        String owner = principal.id();
        Integer count = jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM creator_google_identity WHERE creator_id=?) + (SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=?) + (SELECT COUNT(*) FROM creator_authing_identity WHERE creator_id=?)", Integer.class, owner, owner, owner);
        if (count == null || count == 0) throw new DomainException("DOWNLOAD_LOGIN_REQUIRED", "请先登录后下载。");
        return owner;
    }

    /** Caller must first validate the owner's or active share's access to this exact work and content. */
    @org.springframework.transaction.annotation.Transactional
    public void unlock(String owner, String work,String asset, MediaApi.Content content) {
        if (access.enabled()) jdbc.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,owner);
        if (unlocked(owner,work,asset)) return;
        if (content == null || content.size() <= 0) throw unavailable();
        try {
            if (!content.source().readable()) throw unavailable();
        } catch (IOException e) {
            throw unavailable();
        }
        // The ledger serializes an owner and uniquely constrains type/reference.
        requireMember(owner);
        ledger.debitDownload(owner, price(), access.enabled()?assetReference(owner,asset):reference(owner,work));
    }

    static String reference(String owner, String work) {
        return reference("download-v1:",owner,work);
    }

    static String assetReference(String owner,String asset) {
        return reference("download-v2:",owner,asset.toLowerCase(java.util.Locale.ROOT));
    }

    private static String reference(String prefix,String owner,String work) {
        if (owner == null || owner.isBlank() || work == null || work.isBlank()) throw new IllegalArgumentException("account and work required");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] a = owner.getBytes(StandardCharsets.UTF_8), b = work.getBytes(StandardCharsets.UTF_8);
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(a.length).array());
            digest.update(a);
            return prefix + HexFormat.of().formatHex(digest.digest(b));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static DomainException unavailable() { return new DomainException("AUDIO_UNAVAILABLE", "音频暂时不可用，请稍后重试。"); }
}
