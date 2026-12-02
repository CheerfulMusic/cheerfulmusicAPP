package com.qingfeng.music.server.web.app;
import com.qingfeng.music.lyrics.api.LyricLanguage;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.lyrics.application.LyricsCompositionService;
import com.qingfeng.music.lyrics.application.LyricsStructure;
import com.qingfeng.music.lyrics.application.PhotoLyricsWriter;
import com.qingfeng.music.lyrics.application.LyricLineRewriteService;
import com.qingfeng.music.lyrics.application.LyricRhymePreview;
import com.qingfeng.music.lyrics.application.LyricSelectionRewriteService;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.ai.LyricsCapacityHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.async.DeferredResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController @Profile({"mysql","test"})
@RequestMapping("/api/app/works/{work}/lyrics")
public class LyricsController {
 private final CreationQuotes quotes;
 private final LyricsApi lyrics;
 private final LyricsCompositionService composer;
 @Autowired(required=false) private LyricsCapacityHandler capacity;
 @Autowired(required=false) private AiLegacyResults legacyResults;
 private final LyricLineRewriteService lineRewrite;
 private final LyricSelectionRewriteService selectionRewrite;
 public LyricsController(LyricsApi lyrics,LyricsCompositionService composer,LyricLineRewriteService lineRewrite,LyricSelectionRewriteService selectionRewrite, CreationQuotes quotes){this.quotes=quotes;this.lyrics=lyrics;this.composer=composer;this.lineRewrite=lineRewrite;this.selectionRewrite=selectionRewrite;}
 public record LineRewriteRequest(@NotNull UUID requestId,@NotNull LyricLineRewriteService.Action action,
    @NotBlank @Size(max=160) String line,@Size(max=360) String context,@NotBlank @Size(max=LyricLanguage.MAX_LENGTH) @Pattern(regexp=LyricLanguage.REGEX) String language){}
 public record LineRewriteResponse(String text){}
 @PostMapping({"/rewrite-line","/rewrite-line/submit"})
 public LineRewriteResponse rewriteLine(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@Valid @RequestBody LineRewriteRequest request){
     return quotes.execute(CreationQuotes.Action.LINE,creator.id(),work,request.requestId().toString(),request, () -> new LineRewriteResponse(lineRewrite.preview(creator.id(),work,request.requestId(),request.action(),request.line(),request.context(),request.language())));
 }
 public record RhymeLineRequest(@NotNull UUID requestId, @NotBlank @Size(max=160) String line,
     @NotEmpty @Size(max=40) List<@NotBlank @Size(max=160) String> lines, @NotNull @PositiveOrZero Integer lineIndex,
     @PositiveOrZero Integer referenceIndex, @NotBlank @Size(max=LyricLanguage.MAX_LENGTH) @Pattern(regexp=LyricLanguage.REGEX) String language,
     Boolean allowNear, Boolean allowCrossLanguage, Boolean rewriteIfAlreadyRhymes){}
 @PostMapping({"/rhyme-line","/rhyme-line/submit"})
 public LyricRhymePreview.Result rhymeLine(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,
     @Valid @RequestBody RhymeLineRequest request){
     var input=new LyricRhymePreview.Request(
         request.line(),request.lines(),request.lineIndex(),request.referenceIndex(),request.language(),
         Boolean.TRUE.equals(request.allowNear()),Boolean.TRUE.equals(request.allowCrossLanguage()),
         Boolean.TRUE.equals(request.rewriteIfAlreadyRhymes()));
     var local=lineRewrite.localRhyme(creator.id(),work,input);
     if (local!=null) return local;
     return quotes.execute(CreationQuotes.Action.RHYME,creator.id(),work,request.requestId().toString(),request,
             () -> lineRewrite.previewRhyme(creator.id(),work,request.requestId(),input));
 }
 public record SelectionRewriteRequest(@NotNull UUID requestId, @NotNull @PositiveOrZero Long workVersion,
     @NotBlank @Size(max=12000) String lyrics, @NotEmpty @Size(max=12000) List<@NotNull @PositiveOrZero Integer> keptLines,
     @NotBlank @Size(max=LyricLanguage.MAX_LENGTH) @Pattern(regexp=LyricLanguage.REGEX) String language){}
 public record SelectionRewriteResponse(String lyrics){}
 @PostMapping({"/rewrite-selection","/rewrite-selection/submit"})
 public SelectionRewriteResponse rewriteSelection(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String work,
     @Valid @RequestBody SelectionRewriteRequest request){
     return quotes.execute(CreationQuotes.Action.SELECTION,creator.id(),work,request.requestId().toString(),request, () -> new SelectionRewriteResponse(selectionRewrite.preview(creator.id(),work,request.workVersion(),request.requestId(),
         request.lyrics(),request.keptLines(),request.language())));
 }
 public record ComposeRequest(@NotNull @PositiveOrZero Long workVersion,
     @NotBlank @Pattern(regexp="[0-9a-fA-F-]{36}") String requestKey,
     @NotBlank @Size(max=LyricLanguage.MAX_LENGTH) @Pattern(regexp=LyricLanguage.REGEX) String language,
     @Size(max=1000) String instructions, @Pattern(regexp="[0-9a-fA-F-]{36}") String baseRevisionId,
     @Pattern(regexp="AUTO|AAB|ABB|ABC|ABCD|CUSTOM") String templateId, Boolean chorusFirst,
     @Size(max=LyricsStructure.MAX_CUSTOM_SECTIONS) List<String> customSections,
     Boolean rewriteAll, @Size(max=LyricsCompositionService.MAX_REWRITE_SOURCE_LENGTH) String sourceLyrics){
     public ComposeRequest(Long workVersion,String requestKey,String language,String instructions,String baseRevisionId,
                           String templateId,boolean chorusFirst){
         this(workVersion,requestKey,language,instructions,baseRevisionId,templateId,chorusFirst,null);
     }
     public ComposeRequest(Long workVersion,String requestKey,String language,String instructions,String baseRevisionId,
                           String templateId,boolean chorusFirst,List<String> customSections){
         this(workVersion,requestKey,language,instructions,baseRevisionId,templateId,chorusFirst,customSections,false,null);
     }
 }
 @PostMapping({"/generate","/generate/submit"})
 public Object compose(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,
     @Valid @RequestBody ComposeRequest request, @RequestHeader(value="Prefer",required=false) String prefer) {
     return quotes.execute(CreationQuotes.Action.LYRICS,creator.id(),work,request.requestKey(),request,
             () -> submitLyrics(creator,work,request,prefer));
 }
 private Object submitLyrics(CreatorPrincipal creator,String work,ComposeRequest request,String prefer) {
     if (capacity != null) {
         var command = composer.customCommand(request.workVersion(), request.language(), request.instructions(),
             request.baseRevisionId(), request.templateId(), Boolean.TRUE.equals(request.chorusFirst()), request.customSections(),
             Boolean.TRUE.equals(request.rewriteAll()), request.sourceLyrics());
         return queuedResponse(capacity.submit(creator.id(), work, request.requestKey(), command, List.of()), prefer);
     }
     return ResponseEntity.ok(compose(creator,work,request));
 }
 public LyricsApi.Revision compose(CreatorPrincipal creator,String work,ComposeRequest request) {
     return composer.composeCustom(creator.id(),work,request.workVersion(),request.requestKey(),request.language(),
         request.instructions(),request.baseRevisionId(),request.templateId(),Boolean.TRUE.equals(request.chorusFirst()),request.customSections(),
         Boolean.TRUE.equals(request.rewriteAll()),request.sourceLyrics());
 }
 @PostMapping(value={"/generate-photo","/generate-photo/submit"}, consumes="multipart/form-data")
 public Object composePhoto(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String work,
     @RequestParam @PositiveOrZero long workVersion, @RequestParam UUID requestKey,
     @RequestParam @Size(max=LyricLanguage.MAX_LENGTH) @Pattern(regexp=LyricLanguage.REGEX) String language,
     @RequestParam(required=false) String templateId,
     @RequestParam(defaultValue="false") boolean chorusFirst,
     @RequestParam(required=false) List<String> customSections,
     @RequestParam(name="photo", required=false) List<MultipartFile> photo,
     @RequestParam(name="photos", required=false) List<MultipartFile> photos,
     @RequestHeader(value="Prefer",required=false) String prefer) {
     var structure = new LyricsStructure(templateId == null ? PhotoLyricsWriter.DEFAULT_STRUCTURE.templateId() : templateId,
             chorusFirst, customSections);
     var command = composer.photoCommand(workVersion, language, structure);
     var images = PhotoLyricsImage.jpegs(photo,photos);
     var digests = images.stream().map(CreationQuotes::digest).toList();
     // Keep existing quotes and request keys valid for the original photo default.
     var intent = PhotoLyricsWriter.DEFAULT_STRUCTURE.equals(structure) ? List.of(workVersion, language, digests)
             : List.of(workVersion, language, digests, structure);
     return quotes.execute(CreationQuotes.Action.PHOTO, creator.id(), work, requestKey.toString(), intent,
             () -> submitPhoto(creator, work, requestKey.toString(), command, images, prefer));
 }
 private Object submitPhoto(CreatorPrincipal creator, String work, String key, LyricsCompositionService.Command command,
                            List<byte[]> images, String prefer) {
     if (capacity != null)
         return queuedResponse(capacity.submit(creator.id(), work, key, command, images), prefer);
     return ResponseEntity.ok(composer.composePhoto(creator.id(), work, key, command, images));
 }
 private DeferredResult<ResponseEntity<?>> queuedResponse(LyricsCapacityHandler.Submission submission, String prefer) {
     if ("respond-async".equalsIgnoreCase(prefer))
         return AiLegacyResults.immediate(ResponseEntity.accepted().body(submission.state()));
     var job = submission.job();
     if (job.state().terminal()) return AiLegacyResults.immediate(ResponseEntity.ok(capacity.completed(job)));
     return legacyResults.observe(job, finished -> ResponseEntity.ok(capacity.completed(finished)));
 }
 public LyricsApi.Revision composePhoto(CreatorPrincipal creator,String work,long workVersion,UUID requestKey,String language,
        List<MultipartFile> photo,List<MultipartFile> photos) {
     return composer.composePhoto(creator.id(),work,workVersion,requestKey.toString(),language,PhotoLyricsImage.jpegs(photo,photos));
 }
 @GetMapping("/requests/{key}") public LyricsCompositionService.RequestState requestState(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String key){return composer.requestState(creator.id(),work,key);}
 public record Request(@NotNull @PositiveOrZero Long workVersion,@NotBlank @Size(max=100) String title,@NotBlank @Size(max=12000) String lyrics,@Pattern(regexp="[0-9a-fA-F-]{36}") String baseRevisionId){}
 @GetMapping public List<LyricsApi.Revision> list(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work){return lyrics.list(creator.id(),work);}
 @GetMapping("/{revision}") public LyricsApi.Revision get(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String revision){return lyrics.get(creator.id(),work,revision);}
 @PostMapping public LyricsApi.Revision save(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@Valid @RequestBody Request request){return lyrics.save(creator.id(),work,request.workVersion(),request.title(),request.lyrics(),request.baseRevisionId());}
 @PostMapping("/{revision}/confirm") public LyricsApi.Revision confirm(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@PathVariable String revision){return lyrics.confirm(creator.id(),work,revision);}
}
