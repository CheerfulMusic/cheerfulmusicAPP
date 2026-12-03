package com.qingfeng.music.server.agent;

import com.qingfeng.music.agent.api.AgentApplicationActions.Command;
import com.qingfeng.music.agent.api.AgentChatModel.Plan;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.conversation.application.ConversationService;
import com.qingfeng.music.conversation.api.AgentMessage;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** A browser references a persisted result; it never supplies executable arguments. */
public final class AgentResultCommand {
    private static final Pattern REF=Pattern.compile("#command:([a-fA-F0-9-]{36}):([1-9][0-9]{0,17}):([0-9]{1,2}) (.{1,200})");
    private static final Set<String> ACTIONS=Set.of("get_order","list_audio","list_versions","select_audio","select_version","apply_lyric_line");
    private static final ObjectMapper JSON=new ObjectMapper();
    private AgentResultCommand(){}

    public static Command command(String label,String action,Map<String,Object> args) {
        if(!ACTIONS.contains(action))throw new IllegalArgumentException("Not a result command: "+action);
        return new Command(label,JSON.writeValueAsString(Map.of("action",action,"args",args)),"action");
    }
    static Plan resolve(String text,String owner,String conversation,ConversationService conversations) {
        if(!text.startsWith("#command:"))return null;
        var match=REF.matcher(text);
        if(!match.matches())throw stale();
        long seq=Long.parseLong(match.group(2));
        var rows=conversations.listMessagesBefore(owner,conversation,seq+1,1);
        var row=rows.stream().filter(m->m.seq()==seq&&m.id().equals(match.group(1))
            &&"assistant".equals(m.role())&&"TEXT".equals(m.kind())&&"DONE".equals(m.state())).findFirst().orElseThrow(AgentResultCommand::stale);
        var body=JSON.readTree(row.contentJson());
        var command=body.path("commands").path(Integer.parseInt(match.group(3)));
        if (!match.group(4).equals(command.path("label").asText())) throw stale();
        if ("send".equals(command.path("kind").asText()) && "orders".equals(body.path("kind").asText()))
            return legacyOrderLookup(body, command);
        if (!"action".equals(command.path("kind").asText())) throw stale();
        var payload=JSON.readValue(command.path("text").asText(),Map.class);
        if(!(payload.get("action") instanceof String action)||!ACTIONS.contains(action)||!(payload.get("args") instanceof Map<?,?> raw))throw stale();
        var args=new LinkedHashMap<String,Object>();
        raw.forEach((k,v)->{if(k instanceof String name)args.put(name,v);});
        if("apply_lyric_line".equals(action)&&!"lyric_edit".equals(body.path("kind").asText()))throw stale();
        return new Plan(action,args,"");
    }
    private static Plan legacyOrderLookup(JsonNode body, JsonNode command) {
        for (var item : body.path("items")) {
            String id = item.path("id").asString("");
            var data = item.path("data");
            String provider = data.path("provider").asString("");
            if (id.matches("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
                    && id.equals(data.path("orderId").asString("")) && Set.of("stripe", "paypal", "airwallex").contains(provider)
                    && ("核对订单 " + id).equals(command.path("label").asString(""))
                    && ("查询订单 " + id + "，渠道 " + provider).equals(command.path("text").asString("")))
                return new Plan("get_order", Map.of("orderId", id, "provider", provider), "");
        }
        throw stale();
    }
    static Plan acceptLatest(String text,List<AgentMessage> history){
        if(!text.matches("(?:采用|采用这句|采用这个建议|就用这句)[。！!]*"))return null;
        for(int i=history.size()-1;i>=0;i--){
            var row=history.get(i);
            if(!"assistant".equals(row.role())||!"DONE".equals(row.state()))break;
            var body=JSON.readTree(row.contentJson());
            if("progress".equals(body.path("kind").asText()))continue;
            if(!"lyric_edit".equals(body.path("kind").asText()))break;
            var command=body.path("commands").path(0);
            if(!"action".equals(command.path("kind").asText()))break;
            var payload=JSON.readValue(command.path("text").asText(),Map.class);
            if(!"apply_lyric_line".equals(payload.get("action"))||!(payload.get("args") instanceof Map<?,?> raw))break;
            var args=new LinkedHashMap<String,Object>();raw.forEach((k,v)->{if(k instanceof String name)args.put(name,v);});
            return new Plan("apply_lyric_line",args,"");
        }
        return new Plan("chat",Map.of(),"目前没有可采用的单句建议，请先选择歌词并生成修改预览。");
    }
    private static DomainException stale(){return new DomainException("AGENT_RESULT_CHANGED","这项操作已失效，请重新查看结果后选择。");}
}
