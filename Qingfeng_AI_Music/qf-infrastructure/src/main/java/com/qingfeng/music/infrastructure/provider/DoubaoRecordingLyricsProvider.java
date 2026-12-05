package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.lyrics.playback.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import tools.jackson.databind.*;

/** SeedASR 2.0 standard: observed word timestamps, not an authored-text forced aligner. */
public final class DoubaoRecordingLyricsProvider implements AudioTranscriptionProvider {
    public static final String RESOURCE="volc.seedasr.auc";
    private final String key,identity;
    private final URI base;
    private final HttpClient http;
    private final ObjectMapper json=new ObjectMapper();
    public DoubaoRecordingLyricsProvider(String key){this(key,URI.create("https://openspeech.bytedance.com/"),HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build());}
    public DoubaoRecordingLyricsProvider(String key,URI base,HttpClient http){
        this.key=key.strip();this.base=base;this.http=http;
        try{identity="doubao-asr:"+RESOURCE+":"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(this.key.getBytes(StandardCharsets.UTF_8))).substring(0,16);}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    public boolean isConfigured(){return !key.isBlank();}
    public String providerId(){return identity;}
    public boolean usesTranscriptMatching(){return true;}
    public int resultWaitSeconds(){return 14400;}
    public String submit(String audio){throw new Rejected("ARCHIVED_AUDIO_REQUIRED");}
    public Result start(Audio audio,Consumer<String> accepted){
        LimitedSupplierSpend.unlisted();
        if(!isConfigured())throw new Rejected("PROVIDER_NOT_CONFIGURED");
        URI url;try{url=URI.create(audio.url());}catch(RuntimeException error){throw new Rejected("ARCHIVED_AUDIO_URL_INVALID");}
        if(!"https".equalsIgnoreCase(url.getScheme())||url.getHost()==null||url.getUserInfo()!=null||url.getFragment()!=null)throw new Rejected("ARCHIVED_AUDIO_URL_INVALID");
        if(!Double.isFinite(audio.duration())||audio.duration()<=0||audio.duration()>1200)throw new Rejected("AUDIO_DURATION_UNVERIFIED");
        String format=switch(audio.contentType()){case "audio/mpeg","audio/mp3"->"mp3";case "audio/wav","audio/x-wav"->"wav";default->throw new Rejected("AUDIO_FORMAT_UNSUPPORTED");};
        if(audio.lyrics()!=null&&audio.lyrics().length()>16000)throw new Rejected("LYRICS_TOO_LARGE");
        String id=UUID.randomUUID().toString();
        // The client supplies the UUID. Persist it BEFORE the POST, including ambiguous submissions.
        accepted.accept(id);
        var options=new LinkedHashMap<String,Object>();options.put("model_name","bigmodel");options.put("show_utterances",true);
        options.put("enable_itn",false);options.put("enable_ddc",false);options.put("enable_punc",false);
        var hints=hotwords(audio.lyrics());
        if(!hints.isEmpty())options.put("corpus",Map.of("context",json.writeValueAsString(Map.of("hotwords",hints.stream().map(w->Map.of("word",w)).toList()))));
        var source=new LinkedHashMap<String,Object>();source.put("url",url.toString());source.put("format",format);
        if(Set.of("zh-CN","en-US").contains(audio.language()))source.put("language",audio.language());
        var reply=send("submit",id,json.writeValueAsString(Map.of("audio",source,"request",options)),false);
        String assigned=reply.value().path("task_id").asText(id);checkedId(assigned);
        if(!assigned.equals(id))accepted.accept(assigned);
        return new Result("PENDING",List.of(),reply.candidate());
    }
    public Result poll(String id){
        checkedId(id);var reply=send("query",id,"{}",true);
        if(reply.code()==20000001||reply.code()==20000002)return new Result("PENDING",List.of(),reply.candidate());
        if(reply.code()==20000003)return new Result("EMPTY",List.of(),reply.candidate());
        var value=reply.value();
        if(value.hasNonNull("task_id")&&!id.equals(value.path("task_id").asText()))throw new IllegalStateException("录音识别任务号不匹配");
        var result=value.path("result");if(result.isArray()){if(result.size()!=1)return new Result("REVIEW",List.of(),reply.candidate());result=result.get(0);}
        var utterances=result.path("utterances");
        if(!utterances.isArray()||utterances.isEmpty()||utterances.size()>2000)return new Result("REVIEW",List.of(),reply.candidate());
        var words=new ArrayList<PlaybackLyrics.Word>();
        for(var line:utterances){
            var tokens=line.path("words");
            // Sentence times are insufficient to invent timestamps for authored line boundaries.
            if(!tokens.isArray()||tokens.isEmpty())return new Result("REVIEW",List.of(),reply.candidate());
            for(var w:tokens){
                // English responses include space separators with -1ms times; they are not lyrics.
                if(LyricsTimingQuality.normalized(w.path("text").asText("")).isEmpty())continue;
                words.add(new PlaybackLyrics.Word(w.path("text").asText(""),w.path("start_time").asDouble(Double.NaN)/1000,w.path("end_time").asDouble(Double.NaN)/1000));
                if(words.size()>2000)return new Result("REVIEW",List.of(),reply.candidate());
            }
        }
        double duration=value.path("audio_info").path("duration").asDouble(0)/1000;
        return new Result("READY",List.copyOf(words),reply.candidate(),duration);
    }
    private record Reply(int code,JsonNode value,String candidate){}
    private Reply send(String operation,String id,String body,boolean polling){
        try{
            var builder=HttpRequest.newBuilder(base.resolve("api/v3/auc/bigmodel/"+operation)).timeout(Duration.ofSeconds(60))
                    .header("X-Api-Key",key).header("X-Api-Resource-Id",RESOURCE).header("X-Api-Request-Id",id)
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
            if(!polling)builder.header("X-Api-Sequence","-1");
            var response=http.send(builder.build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var input=response.body()){
                if(response.statusCode()==401||response.statusCode()==403)throw new Rejected("PROVIDER_"+response.statusCode());
                if(response.statusCode()>=500)throw new IllegalStateException("录音识别请求结果未知");
                byte[] bytes=ProviderResponseBody.read(input,4_000_000,60);
                JsonNode value=bytes.length==0?json.createObjectNode():json.readTree(bytes);
                if(value.has("body"))value=value.path("body");
                String code=response.headers().firstValue("X-Api-Status-Code").orElse("");
                if(code.isBlank())throw new IllegalStateException("录音识别响应缺少状态码");
                int status=Integer.parseInt(code);
                String candidate=json.writeValueAsString(Map.of("statusCode",status,"logId",response.headers().firstValue("X-Tt-Logid").orElse(""),"body",value));
                if(status==20000000||polling&&(status==20000001||status==20000002||status==20000003))return new Reply(status,value,candidate);
                if(polling&&(status==45000001||status==45000092))throw new IllegalStateException("任务暂不可查询，保留原任务号");
                if(response.statusCode()!=200||status>=45000000&&status<50000000)throw new Rejected("ASR_"+status);
                throw new IllegalStateException("录音识别服务状态未知");
            }
        }catch(InterruptedException error){Thread.currentThread().interrupt();throw new IllegalStateException("录音识别请求中断",error);}
        catch(IOException error){throw new IllegalStateException("录音识别请求结果未知",error);}
    }
    /** Small hints only; repeated whole lyrics are not submitted as instructions or forced output. */
    private static List<String> hotwords(String original){
        var result=new LinkedHashSet<String>();int size=0;
        for(String line:LyricsTimingQuality.originalLines(original)){
            if(line.length()>32)continue;
            for(String phrase:line.split("[，。！？、；：,.!?;:\\s]+")){
                if(phrase.length()<2||phrase.length()>16||result.contains(phrase))continue;
                if(size+phrase.length()>240||result.size()>=30)return List.copyOf(result);
                result.add(phrase);size+=phrase.length();
            }
        }
        return List.copyOf(result);
    }
    private static void checkedId(String id){if(id==null||!id.matches("[A-Za-z0-9_-]{1,200}"))throw new IllegalStateException("录音识别无有效任务号");}
}
