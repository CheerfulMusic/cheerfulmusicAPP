package com.qingfeng.music.server.operations;

import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.lyrics.playback.PlaybackLyrics;
import com.qingfeng.music.server.web.AudioResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController @Profile({"mysql","test"})
@ConditionalOnProperty(name="qingfeng.operations.enabled",havingValue="true")
@RequestMapping("/api/admin/songs")
class SongManagementController {
    private final OpsStaff staff;
    private final SongManagementCatalog catalog;
    private final SongAudioJobs jobs;
    private final SongAudioProcessor processor;
    private final MediaFileStore files;
    private final tools.jackson.databind.ObjectMapper json=new tools.jackson.databind.ObjectMapper();
    SongManagementController(OpsStaff staff,SongManagementCatalog catalog,SongAudioJobs jobs,SongAudioProcessor processor,MediaFileStore files){this.staff=staff;this.catalog=catalog;this.jobs=jobs;this.processor=processor;this.files=files;}
    record Capabilities(boolean ready,boolean canDownload,boolean canProcess,boolean canEdit,boolean conversion,boolean separation,boolean timing) {}
    @GetMapping("/capabilities") ResponseEntity<?> capabilities(Authentication auth) {
        var actor=viewer(auth);
        return response(new Capabilities(jobs.available(),actor.canDownloadSongs(),actor.canProcessSongs(),actor.canEditSongs()&&actor.canEdit()&&actor.canPublish(),processor.available(SongAudioJobs.Kind.MP3),processor.available(SongAudioJobs.Kind.SEPARATE),processor.available(SongAudioJobs.Kind.TIMELINE)));
    }
    @GetMapping ResponseEntity<?> list(Authentication auth,@RequestParam(defaultValue="") String q,
            @RequestParam(defaultValue="") String user,
            @RequestParam(defaultValue="") String source,@RequestParam(defaultValue="") String status,
            @RequestParam(required=false) Instant after,@RequestParam(required=false) Instant before,@RequestParam(defaultValue="0") int page) {
        viewer(auth);return response(catalog.list(q,user,source,status,after,before,page));
    }
    @GetMapping("/{source}/{song}") ResponseEntity<?> detail(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song) {
        viewer(auth);return response(catalog.detail(source,song));
    }
    @GetMapping("/{source}/{song}/tasks") ResponseEntity<?> tasks(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song) {
        viewer(auth);catalog.song(source,song);return response(jobs.list(source,song));
    }
    @GetMapping("/{source}/{song}/audit") ResponseEntity<?> audit(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song) {
        viewer(auth);catalog.song(source,song);return response(jobs.audit(source,song));
    }
    @GetMapping("/{source}/{song}/cover") ResponseEntity<?> cover(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,
            @RequestParam(defaultValue="false") boolean download,@RequestHeader(value="Range",required=false) String range)throws IOException {
        var actor=download?downloader(auth):viewer(auth);
        var image=catalog.cover(source,song);
        if(download){ready();jobs.audit(actor,new SongManagementCatalog.Resource(source,song,"cover","","",null,"",0,null,""),"DOWNLOAD_COVER",null);}
        return AudioResponse.from(image,download,range,download?image.filename():null);
    }
    @GetMapping("/{source}/{song}/recordings/{recording}/audio") ResponseEntity<?> audio(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,
            @PathVariable String recording,@RequestParam(defaultValue="false") boolean download,@RequestParam(required=false) String fingerprint,
            @RequestHeader(value="Range",required=false) String range)throws IOException {
        var actor=download?downloader(auth):viewer(auth);var resource=catalog.resource(source,song,recording);
        if(download){ready();checkFingerprint(resource,fingerprint);jobs.audit(actor,resource,"DOWNLOAD_ORIGINAL",null);}
        return AudioResponse.from(catalog.open(resource),download,range,download?filename(resource,null,resource.contentType().contains("wav")?"wav":"mp3"):null);
    }
    @GetMapping("/{source}/{song}/recordings/{recording}/storage") ResponseEntity<?> storage(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,@PathVariable String recording) {
        viewer(auth);return response(catalog.storage(catalog.resource(source,song,recording)));
    }
    @GetMapping("/{source}/{song}/recordings/{recording}/lyrics") ResponseEntity<?> lyrics(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,
            @PathVariable String recording,@RequestParam(required=false) String job,@RequestParam(defaultValue="false") boolean download,
            @RequestParam(required=false) String fingerprint) {
        var actor=download?downloader(auth):viewer(auth);var resource=catalog.resource(source,song,recording);
        var lyrics=job==null?catalog.lyrics(resource):new SongManagementCatalog.Lyrics("REVIEW",resource.lyrics(),List.of(json.readValue(jobs.timeline(resource,job,download),PlaybackLyrics.Line[].class)),"识别结果，请试听核对时间轴");
        if(!download)return response(lyrics);
        ready();checkFingerprint(resource,fingerprint);
        if(lyrics.lines().isEmpty()||job==null&&!lyrics.status().equals("READY"))throw new ResponseStatusException(HttpStatus.CONFLICT,"当前录音没有已完成的时间轴歌词");
        jobs.audit(actor,resource,"DOWNLOAD_TIMELINE",job);
        byte[] text=timedText(lyrics.lines());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(new MediaType("text","plain",StandardCharsets.UTF_8))
                .header("X-Content-Type-Options","nosniff").header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(filename(resource,"时间轴歌词","txt"),StandardCharsets.UTF_8).build().toString()).contentLength(text.length).body(text);
    }
    record Request(@NotNull SongAudioJobs.Kind kind,@NotBlank @Pattern(regexp="[a-f0-9]{64}") String fingerprint) {}
    @PostMapping("/{source}/{song}/recordings/{recording}/tasks") ResponseEntity<?> prepare(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,
            @PathVariable String recording,@Valid @RequestBody Request request) {
        var actor=operator(auth);ready();var resource=catalog.resource(source,song,recording);checkFingerprint(resource,request.fingerprint());
        if(!processor.available(request.kind()))throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,request.kind()==SongAudioJobs.Kind.SEPARATE?"当前环境尚未配置伴奏分离服务":"当前环境尚未开启这项音频处理服务");
        return response(jobs.request(resource,request.kind(),processor.processor(request.kind()),actor));
    }
    @PostMapping("/{source}/{song}/recordings/{recording}/tasks/{job}/retry") ResponseEntity<?> retry(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,@PathVariable String recording,@PathVariable String job) {
        var actor=operator(auth);ready();var resource=catalog.resource(source,song,recording);var task=jobs.checked(resource,job);
        if(!processor.available(task.kind()))throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"处理服务尚未开启");
        return response(jobs.retry(resource,job,actor));
    }
    @PostMapping("/{source}/{song}/recordings/{recording}/tasks/{job}/approve") ResponseEntity<?> approve(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,@PathVariable String recording,@PathVariable String job) {
        var actor=operator(auth);ready();return response(jobs.approve(catalog.resource(source,song,recording),job,actor));
    }
    @PostMapping("/{source}/{song}/recordings/{recording}/tasks/{job}/reconcile") ResponseEntity<?> reconcile(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,@PathVariable String recording,@PathVariable String job) {
        var actor=operator(auth);ready();return response(jobs.reconcile(catalog.resource(source,song,recording),job,actor));
    }
    @GetMapping("/{source}/{song}/recordings/{recording}/tasks/{job}/download") ResponseEntity<?> download(Authentication auth,@PathVariable SongManagementCatalog.Source source,@PathVariable String song,
            @PathVariable String recording,@PathVariable String job,@RequestParam(defaultValue="false") boolean vocal,@RequestParam(defaultValue="false") boolean preview,@RequestHeader(value="Range",required=false) String range)throws IOException {
        var actor=preview?viewer(auth):downloader(auth);ready();var resource=catalog.resource(source,song,recording);var file=jobs.download(resource,job,vocal);
        if(file.key()==null||!files.exists(file.key()))throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"已生成的文件暂不可用，请联系管理员核对存储状态");
        if(!preview)jobs.audit(actor,resource,vocal?"DOWNLOAD_VOCALS":"DOWNLOAD_DERIVATIVE",job);
        var task=jobs.checked(resource,job);String format=file.type().contains("wav")?"wav":"mp3";
        String name=filename(resource,task.kind()==SongAudioJobs.Kind.SEPARATE?(vocal?"人声":"伴奏"):format.equals("wav")?"WAV转换版":null,format);
        return AudioResponse.from(new MediaApi.Content(file.bytes(),file.type(),name,()->files.open(file.key())),!preview,range,name);
    }
    private OpsStaff.Profile viewer(Authentication auth){var actor=staff.require(auth);if(!actor.canViewSongs())throw denied();return actor;}
    private OpsStaff.Profile downloader(Authentication auth){var actor=viewer(auth);if(!actor.canDownloadSongs())throw denied();return actor;}
    private OpsStaff.Profile operator(Authentication auth){var actor=viewer(auth);if(!actor.canProcessSongs())throw denied();return actor;}
    private void ready(){if(!jobs.available())throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"歌曲管理尚未完成数据库准备，请联系管理员");}
    static void checkFingerprint(SongManagementCatalog.Resource resource,String fingerprint){if(!resource.fingerprint().equals(fingerprint))throw new ResponseStatusException(HttpStatus.CONFLICT,"录音资源已更新，请刷新详情后再操作");}
    static byte[] timedText(List<PlaybackLyrics.Line> lines) {
        var text=new StringBuilder();for(var line:lines){long ms=Math.round(line.start()*1000);text.append(String.format(Locale.ROOT,"[%02d:%02d.%03d] %s\r\n",ms/60000,ms/1000%60,ms%1000,line.text()));}return text.toString().getBytes(StandardCharsets.UTF_8);
    }
    private static String filename(SongManagementCatalog.Resource r,String suffix,String extension){return SongManagementCatalog.filename(r.title()+"-"+r.recording().substring(0,Math.min(8,r.recording().length()))+(suffix==null?"":"-"+suffix),extension);}
    private static ResponseStatusException denied(){return new ResponseStatusException(HttpStatus.FORBIDDEN,"当前账号没有此项歌曲管理权限");}
    private static <T> ResponseEntity<T> response(T body){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);}
    @ExceptionHandler(ResponseStatusException.class) ResponseEntity<?> failure(ResponseStatusException error){return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore()).body(Map.of("message",Objects.toString(error.getReason(),"操作失败，请刷新后重试")));}
    @ExceptionHandler(IOException.class) ResponseEntity<?> mediaFailure(){return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(Map.of("message","音频或封面暂时无法读取，请核对资源状态后重试"));}
}
