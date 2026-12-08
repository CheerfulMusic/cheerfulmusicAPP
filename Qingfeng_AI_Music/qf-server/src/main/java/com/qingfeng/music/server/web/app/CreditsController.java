package com.qingfeng.music.server.web.app;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.credits.CreditsPricing;
import com.qingfeng.music.credits.RewriteCharges;
import com.qingfeng.music.server.security.CreatorPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile({"mysql","test"})
@RequestMapping("/api/app/credits")
public class CreditsController {
    @org.springframework.beans.factory.annotation.Autowired
    private com.qingfeng.music.server.query.CreditHistoryQuery history;
    @GetMapping("/history")
    public com.qingfeng.music.server.query.CreditHistoryQuery.Page history(@AuthenticationPrincipal CreatorPrincipal creator,
        @RequestParam java.time.Instant from,@RequestParam java.time.Instant to,
        @RequestParam(defaultValue="CONSUMPTION") String scope,@RequestParam(defaultValue="ALL") String kind,
        @RequestParam(defaultValue="ALL") String state,@RequestParam(defaultValue="0") int page,
        @RequestParam(required=false) String cursor) {
        return history.list(creator.id(),from,to,scope,kind,state,page,cursor);
    }
    private final CreditsLedger credits; private final CreditsPricing pricing; private final RewriteCharges rewrites;
    private final com.qingfeng.music.credits.LyricFreeAllowance lyricFreeAllowance;
    private final com.qingfeng.music.server.download.DownloadEntitlements downloads;
    private final com.qingfeng.music.server.download.MusicMembershipAccess membership;
    public CreditsController(CreditsLedger credits, CreditsPricing pricing, RewriteCharges rewrites,com.qingfeng.music.credits.LyricFreeAllowance lyricFreeAllowance, com.qingfeng.music.server.download.DownloadEntitlements downloads, com.qingfeng.music.server.download.MusicMembershipAccess membership){this.membership=membership;this.downloads=downloads;this.credits=credits;this.pricing=pricing;this.rewrites=rewrites;this.lyricFreeAllowance=lyricFreeAllowance;}
    /** 余额与价格都由服务端下发；前端不得硬编码积分价格，改价不需要重新发布前端。 */
    public record View(long balance,boolean enabled,long musicCost,long lyricsCost,long lyricsNextCost,long rewriteCost,long rewriteFreeRemaining,long downloadCost,long downloadBalance,boolean perAudioDownload,java.time.Instant memberMusicUntil) {}
    @GetMapping public View get(@AuthenticationPrincipal CreatorPrincipal creator,@RequestParam(required=false) String workId){
        long lyricCost=pricing.cost(CreditsPricing.Kind.LYRICS);
        long nextCost=!pricing.enabled()||workId==null||workId.isBlank()||lyricFreeAllowance.freeAvailable(creator.id(),workId)?0:lyricCost;
        var balances = credits.balances(creator.id());
        return new View(balances.total(),pricing.enabled(),pricing.cost(CreditsPricing.Kind.MUSIC),lyricCost,nextCost,
            pricing.cost(CreditsPricing.Kind.REWRITE),rewrites.freeRemaining(creator.id()),downloads.price(),
            balances.forDownload(),downloads.memberPricing(),membership.paidUntil(creator.id()));
    }
}
