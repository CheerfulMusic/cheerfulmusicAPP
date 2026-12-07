package com.qingfeng.music.server.operations;

import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.lyrics.playback.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Local bounded encoders; separated recordings are never substituted for the original asset. */
final class SongAudioProcessor {
    static final long LIMIT=128L*1024*1024;
    private final SongManagementCatalog catalog;
    private final MediaFileStore files;
    private final SongAudioJobs jobs;
    private final AudioTranscriptionProvider transcription;
    private final Path staging;
    private final String ffmpeg,ffprobe,demucs;
    private final boolean enabled,separation;
    private final tools.jackson.databind.ObjectMapper json=new tools.jackson.databind.ObjectMapper();
    SongAudioProcessor(SongManagementCatalog catalog,MediaFileStore files,SongAudioJobs jobs,AudioTranscriptionProvider transcription,
                       Path staging,String ffmpeg,String ffprobe,String demucs,boolean enabled,boolean separation) {
        this.catalog=catalog;this.files=files;this.jobs=jobs;this.transcription=transcription;this.staging=staging;
        this.ffmpeg=ffmpeg;this.ffprobe=ffprobe;this.demucs=demucs;this.enabled=enabled;this.separation=separation;
    }
    boolean enabled(){return enabled;}
    boolean available(SongAudioJobs.Kind kind){return enabled&&files.ossAvailable()&&(kind!=SongAudioJobs.Kind.SEPARATE||separation&&!demucs.isBlank())&&(kind!=SongAudioJobs.Kind.TIMELINE||transcription.isConfigured());}
    String processor(SongAudioJobs.Kind kind){return kind==SongAudioJobs.Kind.SEPARATE?"demucs-htdemucs-v4":kind==SongAudioJobs.Kind.TIMELINE?transcription.providerId():"ffmpeg-pcm16-44100-mp3-320-v1";}
    boolean processOnce() {
        if(!enabled)return false;
        var claim=jobs.claim();if(claim==null)return false;
        Path directory=null;
        var saved=new ArrayList<MediaFileStore.Saved>();
        try {
            var resource=catalog.resource(claim.source(),claim.song(),claim.job().recording());
            if(!resource.fingerprint().equals(claim.job().fingerprint()))throw new ProcessingFailure("SOURCE_CHANGED");
            if(!available(claim.job().kind())||!processor(claim.job().kind()).equals(claim.job().processor()))throw new ProcessingFailure("PROCESSOR_UNAVAILABLE");
            Files.createDirectories(staging);directory=Files.createTempDirectory(staging,"song-process-");
            SongAudioJobs.Output output;
            if(claim.job().kind()==SongAudioJobs.Kind.TIMELINE&&claim.providerTask()!=null) {
                output=timeline(claim,resource,null,transcription.poll(claim.providerTask()));
            } else {
                Path input=directory.resolve("source."+(resource.contentType().contains("wav")?"wav":"mp3"));
                try(var stream=catalog.open(resource).source().open();var target=Files.newOutputStream(input)) { copy(stream,target,LIMIT); }
                if(claim.job().kind()==SongAudioJobs.Kind.TIMELINE) {
                    double duration=duration(input,directory);
                    jobs.duration(claim,duration);
                    String url=catalog.temporaryReadUrl(resource).orElse(null);
                    var response=transcription.start(new AudioTranscriptionProvider.Audio(url,claim.lyrics(),duration,resource.contentType(),()->Files.newInputStream(input)),task->jobs.accepted(claim,task));
                    output=timeline(claim,resource,duration,response);
                } else if(claim.job().kind()==SongAudioJobs.Kind.SEPARATE) {
                    double seconds=duration(input,directory);
                    if(seconds>900)throw new ProcessingFailure("SEPARATION_DURATION_LIMIT");
                    Path stems=directory.resolve("stems");
                    run(List.of(demucs,"--name","htdemucs","--two-stems","vocals","--device","cpu","--shifts","0","--out",stems.toString(),input.toString()),directory,1800);
                    Path stemRoot=stems.resolve("htdemucs").resolve(input.getFileName().toString().replaceFirst("\\.[^.]+$",""));
                    Path instrumental=stemRoot.resolve("no_vocals.wav"),vocals=stemRoot.resolve("vocals.wav");
                    var backing=save(instrumental);saved.add(backing);var voice=save(vocals);saved.add(voice);
                    output=new SongAudioJobs.Output(backing.key(),backing.contentType(),backing.size(),voice.key(),voice.contentType(),voice.size(),null,"READY",null);
                } else {
                    String format=claim.job().kind()==SongAudioJobs.Kind.WAV?"wav":"mp3";
                    Path converted=directory.resolve("converted."+format);
                    encode(input,converted,format,directory);
                    var result=save(converted);saved.add(result);
                    output=new SongAudioJobs.Output(result.key(),result.contentType(),result.size(),null,null,0,null,"READY",null);
                }
            }
            if(jobs.finish(claim,output))saved.clear();
        } catch(InterruptedException e){Thread.currentThread().interrupt();jobs.fail(claim,"WORKER_INTERRUPTED",true);}
        catch(AudioTranscriptionProvider.Rejected e){jobs.fail(claim,"TIMELINE_PROVIDER_REJECTED",false);}
        catch(ProcessingFailure e){jobs.fail(claim,e.code,false);}
        catch(Exception e){
            // A provider might have accepted a request before the connection broke. Do not repeat it.
            jobs.fail(claim,claim.job().kind()==SongAudioJobs.Kind.TIMELINE?"TIMELINE_RESULT_UNKNOWN":"AUDIO_PROCESSING_FAILED",claim.job().kind()==SongAudioJobs.Kind.TIMELINE);
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,"song_processing_failed job="+claim.job().id()+" type="+e.getClass().getSimpleName());
        } finally {
            for(var file:saved)try{files.discard(file.key());}catch(IOException ignored){}
            if(directory!=null)try(var paths=Files.walk(directory)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}catch(IOException ignored){}
        }
        return true;
    }
    private SongAudioJobs.Output timeline(SongAudioJobs.Claim claim,SongManagementCatalog.Resource source,Double duration,AudioTranscriptionProvider.Result response) {
        if(Set.of("PENDING","PROCESSING","RUNNING").contains(response.state())) {
            // accepted() persisted the provider id before returning to the queue.
            String task=claim.providerTask();
            if(task==null)task=jobs.providerTask(claim.job().id());
            if(task==null)throw new ProcessingFailure("TIMELINE_MISSING_RECEIPT");
            if(Duration.between(claim.job().createdAt(),Instant.now()).toSeconds()>7200)throw new ProcessingFailure("TIMELINE_TIMEOUT");
            return SongAudioJobs.Output.waiting(task);
        }
        if(!Set.of("SUCCEEDED","READY","SUCCESS").contains(response.state()))throw new ProcessingFailure("TIMELINE_PROVIDER_FAILED");
        double seconds=duration!=null?duration:claim.duration()!=null?claim.duration():0;
        if(seconds<=0)throw new ProcessingFailure("INVALID_AUDIO_DURATION");
        if(!LyricsTimingQuality.validTimes(response.words(),seconds))throw new ProcessingFailure("INVALID_TIMELINE");
        var words=response.words();
        if(!claim.lyrics().isBlank()&&transcription.usesTranscriptMatching()) {
            var match=AsrLyricsMatcher.match(claim.lyrics(),words,seconds);
            if(!match.ready())throw new ProcessingFailure("TIMELINE_TEXT_MISMATCH");
            words=match.lines();
        }
        var lines=PlaybackLyrics.lines(words);
        if(lines.isEmpty())throw new ProcessingFailure("EMPTY_TIMELINE");
        return new SongAudioJobs.Output(null,null,0,null,null,0,json.writeValueAsString(lines),"REVIEW",claim.providerTask());
    }
    private MediaFileStore.Saved save(Path file)throws IOException {
        if(!Files.isRegularFile(file)||Files.size(file)<44||Files.size(file)>LIMIT)throw new ProcessingFailure("INVALID_OUTPUT");
        try(var stream=Files.newInputStream(file)){
            var saved=files.saveImportedToOss(stream,LIMIT);
            if(!files.confirmsFreshUpload(saved)){try{files.discard(saved.key());}catch(IOException ignored){}throw new ProcessingFailure("OSS_VERIFICATION_FAILED");}
            return saved;
        }
    }
    void encode(Path input,Path output,String format,Path directory)throws IOException,InterruptedException {
        var command=new ArrayList<>(List.of(ffmpeg,"-nostdin","-hide_banner","-v","error","-xerror","-y","-protocol_whitelist","file","-i",input.toString(),"-map","0:a:0","-vn","-map_metadata","-1","-threads","1"));
        command.addAll(format.equals("wav")?List.of("-c:a","pcm_s16le","-ar","44100","-ac","2"):List.of("-c:a","libmp3lame","-b:a","320k","-ar","44100","-ac","2"));
        command.addAll(List.of("-fs",Long.toString(LIMIT+1024),output.toString()));run(command,directory,120);
    }
    private double duration(Path input,Path directory)throws IOException,InterruptedException {
        Path output=directory.resolve("duration.txt");
        var process=new ProcessBuilder(ffprobe,"-v","error","-protocol_whitelist","file","-show_entries","format=duration","-of","default=noprint_wrappers=1:nokey=1",input.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(output.toFile()).start();
        waitFor(process,30);
        if(Files.size(output)>100)throw new ProcessingFailure("INVALID_AUDIO_DURATION");
        double seconds=Double.parseDouble(Files.readString(output).strip());
        if(!Double.isFinite(seconds)||seconds<=0||seconds>3600)throw new ProcessingFailure("AUDIO_DURATION_LIMIT");return seconds;
    }
    private void run(List<String> command,Path directory,int seconds)throws IOException,InterruptedException {
        var builder=new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("TORCH_HOME",staging.resolve("models").toAbsolutePath().toString());
        builder.environment().put("TMPDIR",directory.toAbsolutePath().toString());
        builder.environment().put("TEMP",directory.toAbsolutePath().toString());builder.environment().put("TMP",directory.toAbsolutePath().toString());
        waitFor(builder.start(),seconds);
    }
    private static void waitFor(Process process,int seconds)throws IOException,InterruptedException {
        try{if(!process.waitFor(seconds,TimeUnit.SECONDS)||process.exitValue()!=0)throw new IOException("Audio processor unavailable or failed");}
        finally{if(process.isAlive()){process.descendants().forEach(ProcessHandle::destroyForcibly);process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);}}
    }
    static void copy(InputStream input,OutputStream output,long limit)throws IOException {
        byte[] buffer=new byte[65536];long count=0;
        for(int n;(n=input.read(buffer))!=-1;){count+=n;if(count>limit)throw new IOException("Audio exceeds processing limit");output.write(buffer,0,n);}
        if(count==0)throw new IOException("Empty source audio");
    }
    private static class ProcessingFailure extends RuntimeException {final String code;ProcessingFailure(String code){super(code);this.code=code;}}
}
