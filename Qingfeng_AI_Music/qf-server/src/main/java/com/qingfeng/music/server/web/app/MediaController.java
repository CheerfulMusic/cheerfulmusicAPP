package com.qingfeng.music.server.web.app;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.artist.FinalizedSongPublication;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.AudioResponse;
import com.qingfeng.music.server.web.MediaCdnSigner;
import java.io.IOException;
import java.util.List;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;

@RestController @Profile({"mysql","test"})
@RequestMapping("/api/app/works/{work}/audio")
public class MediaController {
 private static final long MAX_UPLOAD_BYTES = 20L * 1024 * 1024;
 private final MediaApi media;
 private final MediaCdnSigner signer;
 private final com.qingfeng.music.server.download.DownloadEntitlements downloads;
 private final FinalizedSongPublication publications;
 @org.springframework.beans.factory.annotation.Autowired
 public MediaController(MediaApi media,MediaCdnSigner signer,com.qingfeng.music.server.download.DownloadEntitlements downloads,FinalizedSongPublication publications){this.media=media;this.signer=signer;this.downloads=downloads;this.publications=publications;}
 public MediaController(MediaApi media,MediaCdnSigner signer,com.qingfeng.music.server.download.DownloadEntitlements downloads){this(media,signer,downloads,null);}
 public record DownloadStatus(boolean unlocked,long price,boolean perAudio){}
 @GetMapping("/{asset}/download") public DownloadStatus downloadStatus(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String asset){String owner=downloads.verifiedOwner(creator);media.get(owner,work,asset);boolean unlocked=downloads.unlocked(owner,work,asset);return new DownloadStatus(unlocked,unlocked?0:downloads.price(),downloads.memberPricing());}
 @PostMapping("/{asset}/download") public DownloadStatus unlockDownload(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String asset){String owner=downloads.verifiedOwner(creator);downloads.requireMember(owner);downloads.unlock(owner,work,asset,media.open(owner,work,asset));return new DownloadStatus(true,0,downloads.memberPricing());}
 @GetMapping public List<MediaApi.Asset> list(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work){return media.list(creator.id(),work);}
 public record NoteRequest(@jakarta.validation.constraints.NotNull @jakarta.validation.constraints.Size(max=500) String note,@jakarta.validation.constraints.PositiveOrZero long version){}
 @PutMapping("/{asset}/note") public MediaApi.Asset note(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String asset,@jakarta.validation.Valid @RequestBody NoteRequest request){return media.saveNote(creator.id(),work,asset,request.note(),request.version());}
 public record FinalizeRequest(@jakarta.validation.constraints.Positive int version,
     @jakarta.validation.constraints.PositiveOrZero long workVersion,
     @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max=100) String title){}
 @PostMapping("/{asset}/finalize")
 public MediaApi.Asset finalizeVersion(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,
     @PathVariable String asset,@jakarta.validation.Valid @RequestBody FinalizeRequest request){
  return publications.finalizePrivately(creator.id(),work,asset,request.version(),request.workVersion(),request.title());
 }
 public record DeletedVersion(boolean deleted,String assetId){}
 public record TitleRequest(@jakarta.validation.constraints.PositiveOrZero long workVersion,
     @jakarta.validation.constraints.Size(max=100) String previousTitle,
     @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max=100) String title){}
 @PutMapping("/{asset}/title")
 public FinalizedSongPublication.Renamed renameTitle(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,
     @PathVariable String asset,@jakarta.validation.Valid @RequestBody TitleRequest request){
  return publications.renameTitle(creator.id(),work,asset,request.workVersion(),request.previousTitle(),request.title());
 }
 @DeleteMapping("/{asset}") public DeletedVersion delete(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String asset){media.deleteVersion(creator.id(),work,asset);return new DeletedVersion(true,asset);}
 @GetMapping("/selection") public MediaApi.Selection selection(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work){return media.selection(creator.id(),work);}
 public record SelectionRequest(@jakarta.validation.constraints.NotBlank String assetId,@jakarta.validation.constraints.PositiveOrZero long version){}
 @PutMapping("/selection") public MediaApi.Selection select(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@jakarta.validation.Valid @RequestBody SelectionRequest request){return media.select(creator.id(),work,request.assetId(),request.version());}
 @PostMapping(consumes="multipart/form-data")
 public MediaApi.Asset upload(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@RequestParam("file") MultipartFile file)throws IOException{
  if(file.getSize()>MAX_UPLOAD_BYTES)throw new MaxUploadSizeExceededException(MAX_UPLOAD_BYTES);
  try(var input=file.getInputStream()){return media.importAudio(creator.id(),work,input);}
 }
 @GetMapping("/{asset}") public ResponseEntity<Resource> audio(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String asset,@RequestParam(defaultValue="false") boolean download,@RequestHeader(value="Range",required=false) String range,@RequestParam(required=false) String downloadName){
  if(download){
   downloads.requireMember(creator.id());
   String owner=downloads.verifiedOwner(creator);
   if(!downloads.unlocked(owner,work,asset))throw new com.qingfeng.music.common.exception.DomainException("DOWNLOAD_LOCKED","请先解锁下载。");
  }
  // Under membership pricing, private playback keeps checking ownership at the origin on each range request.
  if(!download&&!downloads.memberPricing()&&signer.enabled())try{var location=signer.audio(media.locate(creator.id(),work,asset).storageKey());if(location.isPresent())return AudioResponse.redirect(location.get());}catch(RuntimeException ignored){/* fail-closed：回退原中转，由 open() 重新执行完整授权 */}
  var content=media.open(creator.id(),work,asset);
  return AudioResponse.from(content,download,range,download?downloadFilename(downloadName,content.contentType()):null);
 }
 private static String downloadFilename(String name,String contentType){
  if(name==null||name.length()>150)return null;
  String stem=name.replaceAll("[\\p{Cntrl}\\p{Cf}<>:\"/\\\\|?*]+","_").strip().replaceAll("^[. ]+|[. ]+$","");
  return stem.isBlank()?null:stem+("audio/wav".equals(contentType)?".wav":".mp3");
 }
 public ResponseEntity<Resource> audio(CreatorPrincipal creator,String work,String asset,boolean download,String range){return audio(creator,work,asset,download,range,null);}
 public ResponseEntity<Resource> audio(CreatorPrincipal creator,String work,String asset,boolean download){return audio(creator,work,asset,download,null);}
}
