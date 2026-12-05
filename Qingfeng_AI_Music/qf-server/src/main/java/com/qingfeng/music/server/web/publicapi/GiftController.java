package com.qingfeng.music.server.web.publicapi;
import com.qingfeng.music.sharing.api.SharingApi;
import com.qingfeng.music.server.web.AudioResponse;
import org.springframework.core.io.Resource;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile({"mysql","test"})
@RequestMapping("/api/public/gifts/{token}")
public class GiftController {
 private final SharingApi sharing;
 @org.springframework.beans.factory.annotation.Autowired(required=false) private com.qingfeng.music.server.web.MediaCdnSigner cdn;
 private final com.qingfeng.music.server.download.DownloadEntitlements downloads;
 private final com.qingfeng.music.server.download.SharedDownloadGrants grants;
 public GiftController(SharingApi sharing,com.qingfeng.music.server.download.DownloadEntitlements downloads,com.qingfeng.music.server.download.SharedDownloadGrants grants){this.sharing=sharing;this.downloads=downloads;this.grants=grants;}
 public record DownloadStatus(boolean unlocked,long price,boolean perAudio){}
 @GetMapping("/download") public DownloadStatus downloadStatus(@AuthenticationPrincipal com.qingfeng.music.server.security.CreatorPrincipal principal,@PathVariable String token){String owner=downloads.verifiedOwner(principal);boolean unlocked=grants.assetUnlocked(owner,token);return new DownloadStatus(unlocked,unlocked?0:grants.price(owner,token),downloads.memberPricing());}
 @PostMapping("/download") public DownloadStatus unlockDownload(@AuthenticationPrincipal com.qingfeng.music.server.security.CreatorPrincipal principal,@PathVariable String token){String owner=downloads.verifiedOwner(principal);grants.unlock(owner,token);return new DownloadStatus(true,0,downloads.memberPricing());}
 @GetMapping public ResponseEntity<SharingApi.Gift> gift(@PathVariable String token){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-QF-Share-Status","active").body(sharing.get(token));}
 @GetMapping("/audio") public ResponseEntity<Resource> audio(@PathVariable String token,@RequestParam(defaultValue="false") boolean download,@RequestHeader(value="Range",required=false) String range,@AuthenticationPrincipal com.qingfeng.music.server.security.CreatorPrincipal principal){
  if(download){String owner=downloads.verifiedOwner(principal);return AudioResponse.from(grants.contentForToken(owner,token),true,range);}
  return AudioResponse.publicAudio(cdn,()->sharing.audioRef(token),()->sharing.audio(token),range);
 }
 public ResponseEntity<Resource> audio(String token,boolean download){return audio(token,download,null,null);}
 public ResponseEntity<Resource> audio(String token,boolean download,String range){return audio(token,download,range,null);}
 @GetMapping("/cover") public ResponseEntity<Resource> cover(@PathVariable String token){
  return AudioResponse.cover(sharing.cover(token));
 }
}
