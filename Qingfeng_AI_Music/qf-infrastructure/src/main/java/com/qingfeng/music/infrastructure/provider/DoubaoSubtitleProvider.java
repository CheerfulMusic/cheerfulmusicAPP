package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.lyrics.playback.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import tools.jackson.databind.*;

/** Dedicated singing subtitles + automatic timestamp alignment; independent of Ark API keys. */
public final class DoubaoSubtitleProvider implements AudioTranscriptionProvider {
    private final String appId,token;
    private final URI base;
    private final HttpClient http;
    private final ObjectMapper json=new ObjectMapper();
    public DoubaoSubtitleProvider(String appId,String token) {
        this(appId,token,URI.create("https://openspeech.bytedance.com/"),HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build());
    }
    public DoubaoSubtitleProvider(String appId,String token,URI base,HttpClient http){this.appId=appId.trim();this.token=token.trim();this.base=base;this.http=http;}
    public boolean isConfigured(){return !appId.isBlank()&&!token.isBlank();}
    public String providerId(){return "doubao-subtitle:"+UUID.nameUUIDFromBytes(appId.getBytes(StandardCharsets.UTF_8));}
    public boolean supportsAlignment(){return true;}
    public String submit(String audioUrl){throw new Rejected("ARCHIVED_AUDIO_REQUIRED");}
    public Result start(Audio audio,Consumer<String> accepted) {
        LimitedSupplierSpend.unlisted();
        if(audio.source()==null)throw new Rejected("ARCHIVED_AUDIO_REQUIRED");
        if(!Double.isFinite(audio.duration())||audio.duration()<=0||audio.duration()>1200)throw new Rejected("AUDIO_DURATION_UNVERIFIED");
        if(!Set.of("audio/mpeg","audio/mp3","audio/wav","audio/x-wav").contains(audio.contentType()))throw new Rejected("AUDIO_FORMAT_UNSUPPORTED");
        byte[] bytes;
        try(var input=audio.source().open()){bytes=input.readNBytes(10_000_001);}
        catch(IOException error){throw new Rejected("ARCHIVED_AUDIO_UNAVAILABLE");}
        if(bytes.length==0||bytes.length>10_000_000)throw new Rejected("AUDIO_TOO_LARGE");
        boolean align=audio.lyrics()!=null&&!audio.lyrics().isBlank();
        if(align&&audio.lyrics().length()>16000)throw new Rejected("LYRICS_TOO_LARGE");
        String path=align?"api/v1/vc/ata/":"api/v1/vc/";
        String query="appid="+encode(appId)+"&caption_type=singing";
        String type=audio.contentType();
        if(align) {
            String boundary="qflyrics"+UUID.randomUUID().toString().replace("-","");
            var body=new ByteArrayOutputStream();
            try {
                body.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"data\"; filename=\"song\"\r\nContent-Type: "+type+"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                body.write(bytes);
                body.write(("\r\n--"+boundary+"\r\nContent-Disposition: form-data; name=\"audio-text\"\r\n\r\n"+String.join("\n",LyricsTimingQuality.originalLines(audio.lyrics()))+"\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8));
            }catch(IOException impossible){throw new IllegalStateException(impossible);}
            bytes=body.toByteArray();type="multipart/form-data; boundary="+boundary;query+="&sta_punc_mode=3";
        }else query+="&words_per_line=15&max_lines=1&language="+encode(audio.language());
        var value=send(path+"submit?"+query,bytes,type);
        String id=value.path("id").asText("");checkedId(id);
        accepted.accept((align?"align:":"recognize:")+id);
        return new Result("PENDING",List.of(),json.writeValueAsString(value));
    }
    public Result poll(String saved) {
        boolean align=saved.startsWith("align:");
        if(!align&&!saved.startsWith("recognize:"))throw new IllegalStateException("字幕任务通道不匹配");
        String id=saved.substring(saved.indexOf(':')+1);checkedId(id);
        var value=send((align?"api/v1/vc/ata/":"api/v1/vc/")+"query?appid="+encode(appId)+"&id="+encode(id)+"&blocking=0",null,null);
        if(!id.equals(value.path("id").asText()))throw new IllegalStateException("字幕任务号不匹配");
        String raw=json.writeValueAsString(value);
        if(value.path("code").asInt(-1)==2000)return new Result("PENDING",List.of(),raw);
        var utterances=value.path("utterances");
        if(!utterances.isArray()||utterances.size()>2000)return new Result("REVIEW",List.of(),raw);
        var words=new ArrayList<PlaybackLyrics.Word>();
        for(var line:utterances) {
            var parts=line.path("words");
            if(parts.isArray()&&!parts.isEmpty()) {
                for(var w:parts)words.add(new PlaybackLyrics.Word(w.path("text").asText("") ,w.path("start_time").asDouble(Double.NaN)/1000,w.path("end_time").asDouble(Double.NaN)/1000));
                var last=words.remove(words.size()-1);words.add(new PlaybackLyrics.Word(last.text()+"\n",last.start(),last.end()));
            }else words.add(new PlaybackLyrics.Word(line.path("text").asText("")+"\n",line.path("start_time").asDouble(Double.NaN)/1000,line.path("end_time").asDouble(Double.NaN)/1000));
        }
        return new Result(words.isEmpty()?"REVIEW":"READY",List.copyOf(words),raw);
    }
    private JsonNode send(String path,byte[] body,String type) {
        try {
            var request=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(60)).header("Authorization","Bearer; "+token).header("Accept","application/json");
            if(body!=null)request.header("Content-Type",type).POST(HttpRequest.BodyPublishers.ofByteArray(body));
            var response=http.send(request.build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var input=response.body()) {
                if(response.statusCode()>=500)throw new IllegalStateException("字幕提交或查询结果未知");
                if(response.statusCode()!=200)throw new Rejected("PROVIDER_"+response.statusCode());
                var bytes=ProviderResponseBody.read(input,4_000_000,60);
                var value=json.readTree(bytes);int code=value.path("code").asInt(-1);
                if(code!=0&&code!=2000)throw new Rejected("SUBTITLE_"+code);
                return value;
            }
        }catch(InterruptedException error){Thread.currentThread().interrupt();throw new IllegalStateException("字幕请求中断",error);}
        catch(IOException error){throw new IllegalStateException("字幕提交或查询结果未知",error);}
    }
    private static String encode(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
    private static void checkedId(String id){if(id==null||!id.matches("[A-Za-z0-9_-]{1,200}"))throw new IllegalStateException("字幕服务未返回有效任务号");}
}
