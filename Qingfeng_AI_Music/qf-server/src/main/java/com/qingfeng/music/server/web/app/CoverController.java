package com.qingfeng.music.server.web.app;
import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.server.payment.CoverMembershipAccess;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.AudioResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.multipart.MultipartFile;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.util.List;
@RestController @Profile({"mysql","test"}) @RequestMapping("/api/app/works/{work}/covers")
public class CoverController {
 private final CoverApi covers;
 private final com.qingfeng.music.server.moderation.ImageModerationWorkflow images;
 private final CoverMembershipAccess membership;
 public CoverController(CoverApi covers, com.qingfeng.music.server.moderation.ImageModerationWorkflow images,
                        CoverMembershipAccess membership){this.covers=covers;this.images=images;this.membership=membership;}
 public record State(String currentCoverId, long version, List<CoverApi.Asset> assets, List<CoverApi.Edit> edits,
                     boolean aiAvailable, boolean automaticPending, boolean canChangeCover) {}
 @GetMapping public State state(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work){
     var state = covers.state(creator.id(), work);
     return new State(state.currentCoverId(), state.version(), state.assets(), state.edits(),
             state.aiAvailable(), state.automaticPending(), membership.allowed(creator.id()));
 }
 @PostMapping(consumes="multipart/form-data") public CoverApi.Asset upload(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@RequestParam("file")MultipartFile file)throws IOException{
     membership.require(creator.id());
     return images.uploadSongCover(creator.id(),work,file);
 }
 public record Selection(@Pattern(regexp="[0-9a-fA-F-]{36}")String coverId,@PositiveOrZero long expectedVersion){}
 @PutMapping("/selection") public CoverApi.State select(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@Valid @RequestBody Selection selection){
     membership.require(creator.id());
     return covers.select(creator.id(),work,selection.coverId(),selection.expectedVersion());
 }
 @GetMapping("/{cover}") public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> image(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String cover){return AudioResponse.from(covers.open(creator.id(),work,cover),false);}
 public record Edit(@NotNull @Pattern(regexp="[0-9a-fA-F-]{36}")String sourceId,@NotBlank @Size(max=1000)String prompt,@NotBlank @Pattern(regexp="[0-9a-fA-F-]{36}")String requestKey){}
 @PostMapping("/edits") public CoverApi.Edit edit(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@Valid @RequestBody Edit edit){
     membership.require(creator.id());
     return covers.edit(creator.id(),work,edit.sourceId(),edit.prompt(),edit.requestKey());
 }
}
