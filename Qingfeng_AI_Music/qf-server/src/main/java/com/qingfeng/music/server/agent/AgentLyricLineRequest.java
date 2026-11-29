package com.qingfeng.music.server.agent;

import com.qingfeng.music.agent.api.*;
import com.qingfeng.music.agent.application.AgentChatPolicy;
import com.qingfeng.music.agent.application.ExactLyricEdit;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.conversation.api.AgentMessage;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.databind.ObjectMapper;

/** Resolves a local lyric edit before planning; paid preview and saving remain separate. */
final class AgentLyricLineRequest {
    private static final Pattern POSITION=Pattern.compile("第\\s*([一二三四五六七八九十百0-9]{1,3})\\s*[句行]|(最后)[一]?[句行]|(?i)(first|last|second|third) (?:lyric )?line");
    private static final Pattern CHANGE=Pattern.compile("改|润色|顺口|画面感|押韵|口语|缩短|精炼|简短|更短|rewrite|polish|rhyme|colloquial|shorten",Pattern.CASE_INSENSITIVE);
    private static final Pattern OTHER_MEDIA=Pattern.compile("音高|音量|伴奏|旋律|编曲|和声|音色|唱法|唱腔|混音|节拍|分镜|视频|MV|melody|pitch|volume|accompaniment|arrangement|vocal|tempo|storyboard|video",Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper JSON=new ObjectMapper();
    record Resolved(AgentChatModel.Plan plan,String instruction){}

    static Resolved resolve(String text,SongCard current,List<AgentMessage> history) {
        if(text==null||text.length()>400||AgentChatPolicy.deniesAction(text)||ExactLyricEdit.parse(text)!=null||OTHER_MEDIA.matcher(text).find()
                ||!CHANGE.matcher(text).find()||text.matches("(?is).*(?:整首|整段|所有歌词|音频|录音|重唱|重录|片段|副歌|主歌|桥段|audio|recording|chorus|verse|bridge|whole song|all lyrics|《|》|[0-9a-f]{8}-|(?:另一|上一|下一)首|然后|并且|先聊|只讨论|只解释|(?:等|待).{0,12}(?:确认|同意)|确认后|(?:别|不要|不用|不想|不需要|不)(?:再)?(?:改|润色|重写)).*"))return null;
        var position=POSITION.matcher(text);
        boolean explicit=position.find();
        boolean followup=text.matches("(?is)(?:请|帮我|再|让它|这句|这一句|就|想|要|more|make it|please).*");
        if(!explicit&&!followup)return null;
        if(current==null||current.revisionId()==null||current.lyrics()==null||current.lyrics().isBlank())
            return explicit?new Resolved(new AgentChatModel.Plan("chat",Map.of(),"请先打开要修改的歌词版本，再告诉我想改哪一句。"),text):null;
        String[] rows=current.lyrics().split("\\R",-1);
        int index=-1;String candidate=null;
        if(explicit) {
            var sung=new ArrayList<Integer>();
            for(int i=0;i<rows.length;i++)if(lyric(rows[i]))sung.add(i);
            int n=position.group(1)!=null?ordinal(position.group(1)):
                position.group(2)!=null||"last".equalsIgnoreCase(position.group(3))?sung.size():
                "second".equalsIgnoreCase(position.group(3))?2:"third".equalsIgnoreCase(position.group(3))?3:1;
            if(n<1||n>sung.size())return new Resolved(new AgentChatModel.Plan("chat",Map.of(),"当前歌词没有这一句，请按实际歌词行选择；段落标签和空行不计入句数。"),text);
            index=sung.get(n-1);
        } else {
            // Only a directly preceding preview can supply an implicit line. Never borrow another work.
            for(int i=history.size()-1;i>=0;i--) {
                var message=history.get(i);
                if(!"assistant".equals(message.role()))break;
                var body=JSON.readTree(message.contentJson());
                if("progress".equals(body.path("kind").asText()))continue;
                if(!"lyric_edit".equals(body.path("kind").asText()))break;
                var data=body.path("items").path(0).path("data");
                if(!current.songId().equals(data.path("workId").asText())||!current.revisionId().equals(data.path("revisionId").asText()))
                    throw new DomainException("AGENT_LYRIC_TARGET_CHANGED","歌词版本已变化，请重新选择要改的那一句。");
                index=data.path("lineIndex").asInt(-1);
                if(index>=0&&index<rows.length&&rows[index].equals(data.path("original").asText()))candidate=data.path("replacement").asText(null);
                else return null;
                break;
            }
        }
        if(index<0)return null;
        String mode=text.matches("(?is).*(?:押韵|韵脚|rhyme).*")?"RHYME":
            text.matches("(?is).*(?:口语|colloquial).*")?"COLLOQUIAL":
            text.matches("(?is).*(?:缩短|简短|精炼|更短|shorten).*")?"SHORTEN":"REWRITE";
        var args=new LinkedHashMap<String,Object>();
        args.put("workId",current.songId());args.put("revisionId",current.revisionId());
        args.put("lineIndex",index);args.put("original",rows[index]);
        args.put("line",candidate==null?rows[index]:candidate);args.put("mode",mode);
        args.put("language",current.lyrics().matches("(?s).*\\p{IsHan}.*")?"zh-CN":"en");
        String context=String.join("\n",Arrays.copyOfRange(rows,Math.max(0,index-2),Math.min(rows.length,index+3)));
        String instruction=text.length()>120?text.substring(0,120):text;
        args.put("context",(context.length()>220?context.substring(0,220):context)+"\n改写要求："+instruction);
        return new Resolved(new AgentChatModel.Plan("rewrite_lyric_line",args,""),"润色当前作品的这一句歌词，返回预览，不保存歌词、不生成音频");
    }
    static boolean lyric(String line){String s=line.strip();return !s.isEmpty()&&!s.matches("(?:\\[.*]|【.*】|(?:主歌|副歌|桥段|间奏|前奏|尾奏|Verse|Chorus|Bridge|Intro|Outro)\\s*\\d*[:：]?)");}
    private static int ordinal(String n) {
        if(n.matches("\\d+"))return Integer.parseInt(n);
        if(n.equals("十"))return 10;
        int ten=n.indexOf('十');
        if(ten>=0){int head=ten==0?1:"一二三四五六七八九".indexOf(n.charAt(0))+1;int tail=ten==n.length()-1?0:"一二三四五六七八九".indexOf(n.charAt(ten+1))+1;return head*10+tail;}
        return n.length()==1?"一二三四五六七八九".indexOf(n)+1:0;
    }
}
