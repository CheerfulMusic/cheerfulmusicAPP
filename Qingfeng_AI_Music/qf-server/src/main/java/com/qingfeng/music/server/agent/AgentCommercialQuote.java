package com.qingfeng.music.server.agent;

import com.qingfeng.music.agent.api.SongCard;
import com.qingfeng.music.credits.CreationSpending;
import com.qingfeng.music.server.web.app.CreationQuotes;
import com.qingfeng.music.server.web.app.CreationQuotes.Action;
import java.util.*;

record AgentCommercialQuote(Action action,String work,String flow,Map<String,Object> intent) {
    static final String KEY="_creationRequest", RECEIPT="_creationReceipt";
    static AgentCommercialQuote forStep(String tool,Map<String,Object> args,SongCard current,String conversation,String instruction) {
        boolean newWork=current==null || "new".equals(args.get("mode")) || com.qingfeng.music.agent.application.AgentChatPolicy.newLyricsRequested(instruction);
        Action action=switch(tool) {
            case "start_quick_creation" -> Action.QUICK;
            case "retry_quick_creation" -> Action.RETRY;
            case "rewrite_lyric_line" -> Action.LINE;
            case "rhyme_lyric_line" -> Action.RHYME;
            case "rewrite_lyric_selection" -> Action.SELECTION;
            case "rewrite_inspiration" -> Action.INSPIRATION;
            case "generate_avatar" -> Action.AVATAR;
            case "generate_lyrics" -> newWork?Action.NEW_LYRICS:Action.LYRICS;
            default -> null;
        };
        if (action==null) return null;
        String work=switch(action) {
            case INSPIRATION, AVATAR, NEW_LYRICS -> null;
            default -> Objects.toString(args.get("workId"),current==null?null:current.songId());
        };
        var bound=new TreeMap<String,Object>(args);
        bound.remove(KEY);bound.remove(RECEIPT);bound.remove("confirmationSummary");
        bound.put("_conversation",conversation);
        bound.put("_instruction",instruction);
        return new AgentCommercialQuote(action,work,Objects.toString(args.get("creationId"),null),bound);
    }

    CreationQuotes.Offer offer(CreationQuotes quotes,String owner,Map<String,Object> args) {
        String key=UUID.randomUUID().toString();
        var offer=quotes.offerForConversation(action,owner,work,key,intent,flow);
        args.put(KEY,key);args.put(RECEIPT,offer.id());
        return offer;
    }

    static String description(CreationQuotes.Offer offer) {
        var labels=Map.of(CreationSpending.Item.MUSIC,"歌曲",CreationSpending.Item.LYRICS,"歌词",
                CreationSpending.Item.REWRITE,"改写",CreationSpending.Item.AVATAR,"头像");
        var rows=offer.items().entrySet().stream().map(item->labels.get(item.getKey())+" "+item.getValue()+" 积分").toList();
        return String.join("，",rows)+"。本次共 "+offer.total()+" 积分，请确认后继续。";
    }

    CreationSpending confirm(CreationQuotes quotes,String owner,Map<String,Object> args) {
        return quotes.confirmForConversation(action,owner,work,Objects.toString(args.get(KEY),null),intent,flow,Objects.toString(args.get(RECEIPT),null));
    }
}
