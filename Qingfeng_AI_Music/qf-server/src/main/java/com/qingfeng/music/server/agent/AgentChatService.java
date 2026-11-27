package com.qingfeng.music.server.agent;

import com.qingfeng.music.agent.api.*;
import com.qingfeng.music.agent.api.AgentApplicationActions.*;
import com.qingfeng.music.agent.api.AgentChatModel.Step;
import com.qingfeng.music.agent.application.AgentChatPolicy;
import com.qingfeng.music.agent.application.AgentLyricInput;
import com.qingfeng.music.agent.application.LyricPolishRequest;
import com.qingfeng.music.agent.application.AgentReadOnlyLookup;
import com.qingfeng.music.agent.application.AgentVideoResolution;
import com.qingfeng.music.agent.application.AgentToolDispatcher;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.common.concurrent.AgentRequestScope;
import com.qingfeng.music.conversation.api.AgentMessage;
import com.qingfeng.music.conversation.application.ConversationService;
import com.qingfeng.music.server.web.app.AgentConversationController.MessageView;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import com.qingfeng.music.credits.ConfirmedCreation;
import com.qingfeng.music.credits.CreditsPricing;
import com.qingfeng.music.credits.LyricFreeAllowance;
import com.qingfeng.music.usage.UsageBudget;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bounded durable plans: model proposals never grant execution authority. */
public final class AgentChatService {
    public record Continuation(String requestKey,String text) {}
    public record DisplayedList(String messageId,long seq) {}
    public record DisplayedMedia(String assetId,String taskId) {}
    public record DisplayedContext(String workId,String revisionId,DisplayedList workList,Long historyEpoch,String promptId,DisplayedMedia media,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) AgentCreationRequest.Action creationAction,
                                   @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String creationChoice) {
        public DisplayedContext(String workId,String revisionId,DisplayedList workList,Long historyEpoch,String promptId,DisplayedMedia media){
            this(workId,revisionId,workList,historyEpoch,promptId,media,null,null);
        }
        boolean matches(SongCard current) {
            return Objects.equals(workId,current==null?null:current.songId())
                && Objects.equals(revisionId,current==null?null:current.revisionId());
        }
        static DisplayedContext forCard(SongCard card){
            return card==null?new DisplayedContext(null,null,null,null,null,null):
                new DisplayedContext(card.songId(),card.revisionId(),null,null,null,new DisplayedMedia(card.assetId(),card.taskId()));
        }
    }
    public record Snapshot(List<MessageView> messages, SongCard songCard, String taskId,
                           String action, String shareUrl, boolean liked, Continuation continuation,
                           String messagesMode,boolean hasOlderMessages,long oldestSeq,long latestSeq,long historyEpoch,boolean hasNewerMessages) {
        public Snapshot(List<MessageView> messages,SongCard songCard,String taskId,String action,String shareUrl,boolean liked,Continuation continuation){this(messages,songCard,taskId,action,shareUrl,liked,continuation,"replace",false,0,0,0,false);}
    }
    private record Outcome(String action,String shareUrl,String songId,String revisionId,String assetId) {}
    private record Quote(String id,String action,String workId,String revisionId,long workVersion,long credits,String assetId) {}
    private record Pending(String messageId,List<Step> steps,String authorizedText,String songId,String revisionId,
                           String taskId,String continuationKey,Instant createdAt,boolean workResolved,boolean versionResolved,DisplayedMedia media,Quote quote) {
        boolean automatic(){return continuationKey!=null;}
    }
    static final String CONTINUE="继续已安排的操作";
    private static final Set<String> SOCIAL=Set.of("share","revoke_share","like","unlike","play","download","cancel");
    private static final Set<String> CLIENT_MEDIA=Set.of("play","download");
    private static final Set<String> CANCEL_PLAN=Set.of("取消操作","取消确认","算了","不用了","停止后续操作");
    private static final Set<String> LYRIC_TARGET=Set.of("generate_song","generate_lyrics","replace_lyric_line","modify_section","save_lyrics",
        "confirm_lyrics","rewrite_lyric_line","apply_lyric_line","rewrite_lyric_selection","rhyme_lyric_line","sync_playback_lyrics",
        "start_quick_creation","create_music_video","publish_to_discover","publish_artist_song","download_lyrics","generation_preflight");
    private static final Set<String> WORK_TARGET=Set.of("set_style","update_music_settings","edit_cover","delete_work","rename_work","update_work",
        "close_checking","retry_archive","remove_artist_song","withdraw_from_discover","retry_quick_creation");
    private static final Set<String> AUDIO_TARGET=Set.of("share","download","play","modify_section","sync_playback_lyrics","create_music_video","publish_to_discover","publish_artist_song");
    private static final Set<String> ACTIVE=Set.of("QUEUED","SUBMITTING","RUNNING","SAVING","SUBMISSION_UNKNOWN");
    private final ConversationService conversations;
    private final AgentToolDispatcher tools;
    private final AgentChatModel model;
    private final AgentTurnStore turns;
    private final AgentSocialActions social;
    private final List<AgentApplicationActions> applications;
    private final ObjectMapper json=new ObjectMapper();
    private CreditsPricing pricing;
    private com.qingfeng.music.server.web.app.CreationQuotes commercialQuotes;
    public AgentChatService withCommercialQuotes(com.qingfeng.music.server.web.app.CreationQuotes quotes) {
        this.commercialQuotes=Objects.requireNonNull(quotes);return this;
    }
    private LyricFreeAllowance lyricAllowance;
    public AgentChatService withCreationPricing(CreditsPricing pricing,LyricFreeAllowance allowance){
        this.pricing=Objects.requireNonNull(pricing);this.lyricAllowance=Objects.requireNonNull(allowance);return this;
    }
    private boolean progressEnabled;
    /** Observable execution uses the same durable turn; it never starts another model/tool loop. */
    public AgentChatService withProgress(boolean enabled){this.progressEnabled=enabled;return this;}
    public AgentChatService(ConversationService c,AgentToolDispatcher t,AgentChatModel m,AgentTurnStore ts,AgentSocialActions s){this(c,t,m,ts,s,List.of());}
    public AgentChatService(ConversationService c,AgentToolDispatcher t,AgentChatModel m,AgentTurnStore ts,AgentSocialActions s,List<AgentApplicationActions> apps){
        conversations=c;tools=t;model=m;turns=ts;social=s;applications=List.copyOf(apps);
        var ids=new HashSet<String>();
        for(var capability:capabilities())if(!ids.add(capability.id()))throw new IllegalArgumentException("Duplicate agent capability: "+capability.id());
    }
    public Snapshot state(String owner,String conversation){return snapshot(owner,conversation,null);}
    public Snapshot state(String owner,String conversation,Long afterSeq,Long historyEpoch){return snapshot(owner,conversation,null,null,afterSeq,historyEpoch);}
    boolean hasCompleted(String owner, String conversation, String requestKey) {
        return turns.completedResult(owner, conversation, requestKey).isPresent();
    }

    boolean reconcileLyrics(String owner, String conversation, String key, String work) {
        if (!turns.lockIfActive(owner, conversation, key)) return false;
        append(owner, conversation, Map.of("text", "歌词已生成并保存到作品。请查看歌词结果，重新确认需要继续的步骤。",
            "songId", work, "action", "generate_lyrics"));
        turns.complete(owner, conversation, key, json.writeValueAsString(new Outcome("generate_lyrics", null, work, null, null)));
        return true;
    }

    public Optional<Snapshot> completed(String owner, String conversation, String requestKey) {
        return turns.completedResult(owner, conversation, requestKey).map(result -> {
            var outcome = json.readValue(result, Outcome.class);
            return snapshot(owner, conversation, outcome.action(), outcome);
        });
    }

    public Snapshot send(String owner,String conversation,String text,String key,String locale) {
        return send(owner,conversation,text,key,locale,null,Supplier::get);
    }
    Snapshot send(String owner,String conversation,String text,String key,String locale,DisplayedContext displayedContext,
                  Function<Supplier<AgentTurnStore.Claim>,AgentTurnStore.Claim> begin) {
        if(text==null||text.isBlank()||text.length()>4000)throw new DomainException("INVALID_AGENT_MESSAGE","请输入 1–4000 字的消息。");
        try{UUID.fromString(key);}catch(Exception ignored){throw new DomainException("INVALID_REQUEST_KEY","缺少有效的消息请求标识。");}
        text=text.trim();
        AgentRequestScope.check();
        String message=text;
        Runnable validate=()->validateDecision(owner,conversation,message,displayedContext);
        var claim=begin.apply(()->displayedContext==null||displayedContext.creationAction()==null
                ?turns.claim(owner,conversation,key,message,validate)
                :turns.claim(owner,conversation,key,message,json.writeValueAsString(displayedContext),validate));
        if(!claim.fresh()) {
            var previous=json.readValue(claim.resultJson(),Outcome.class);
            return snapshot(owner,conversation,previous.action(),previous);
        }
        var execution = new AgentChatModel.Execution(owner, conversation, key, new AgentChatModel.ModelRequest());
        String action=null,shareUrl=null,clientAction=null;SongCard sharedCard=null,clientCard=null;
        try {
            var history=conversations.listMessagesBefore(owner,conversation,claim.userSeq(),80);
            SongCard current=current(owner);
            Pending pending=pending(history);
            var lineRequest=AgentLyricLineRequest.resolve(text,current,history);
            var entry=AgentCreationRequest.from(displayedContext==null?null:displayedContext.creationAction(),text,displayedContext==null?null:displayedContext.creationChoice());
            if(lineRequest!=null&&(displayedContext==null||displayedContext.creationAction()==null))entry=null;
            if(entry!=null && entry.action()==AgentCreationRequest.Action.GENERATE_SONG
                    && (displayedContext==null||displayedContext.creationAction()==null)
                    && !AgentCreationRequest.priceOnly(entry.brief())&&!AgentCreationRequest.paused(entry.brief())
                    && !recentSuppliedLyrics(history).isBlank())entry=null;
            if(entry!=null && displayedContext!=null && !displayedContext.matches(current))
                throw new DomainException("AGENT_LYRIC_TARGET_CHANGED","当前作品或歌词版本已切换，请重新选择作品。");
            if(entry!=null && entry.action()==AgentCreationRequest.Action.PREVIEW_MV && displayedContext!=null
                    && displayedContext.creationAction()!=null && current!=null && current.assetId()!=null
                    &&(displayedContext.media()==null||!Objects.equals(current.assetId(),displayedContext.media().assetId())))
                throw new DomainException("AGENT_MEDIA_TARGET_CHANGED","请先选定要预览的音频版本。");
            boolean approvalCommand=text.startsWith("#approve:");
            boolean confirmation=entry==null&&(AgentChatPolicy.confirmed(text)||approvalCommand)&&pending!=null&&!pending.automatic();
            boolean continuation=CONTINUE.equals(text);
            if(continuation && (pending==null || !pending.automatic() || !key.equals(pending.continuationKey())))
                throw new DomainException("AGENT_PLAN_STALE","之前的操作计划已停止，请重新说明要执行的操作。");
            String authorizedText=text;
            if(pending==null&&text.matches("(?:需要|好的|可以|继续)[。！!]*")&&recentStoryboardRequest(history))
                authorizedText="查看当前作品的 MV 分镜方案和费用";
            AgentChatModel.Plan plan;
            Step librarySelection=null;
            int modelCalls=0;
            var polish = LyricPolishRequest.parse(text);
            var videoChoice=AgentVideoResolution.parse(text);
            boolean shortResolution=text.matches("(?i)(480|720|1080)p[。！!.]?");
            var lastVideo=videoChoice!=null||shortResolution||pending==null&&AgentChatPolicy.confirmed(text)
                    ?AgentVideoPreview.latestResult(history,json):null;
            if(shortResolution&&lastVideo!=null&&"video_plan".equals(lastVideo.path("kind").asText())){
                var data=lastVideo.path("items").path(0).path("data");
                videoChoice=new AgentVideoResolution(text.replaceAll("[。！!.]$","").toUpperCase(Locale.ROOT),data.path("workId").asText(""),data.path("assetId").asText(""));
            }
            boolean videoPreview=videoChoice==null&&(AgentChatPolicy.videoPreviewOnly(authorizedText)
                    ||pending==null&&AgentChatPolicy.confirmed(text)&&lastVideo!=null);
            boolean songStatus=AgentChatPolicy.songStatusRequested(text);
            var selection=AgentChoiceMenu.select(text,history,locale);
            if(entry!=null){
                authorizedText=entry.instruction();
                songStatus=AgentChatPolicy.songStatusRequested(entry.brief());
                plan=entry.plan(current,pricing,lyricAllowance,owner);
                videoPreview=entry.action()==AgentCreationRequest.Action.PREVIEW_MV;
            } else if(selection!=null){
                authorizedText=selection.intent();
                plan=selection.plan();
            } else if(pending!=null&&CANCEL_PLAN.contains(text)) {
                plan=new AgentChatModel.Plan("chat",Map.of(),"已停止后续操作。已经完成的操作和已提交的生成任务会保留。");
            } else if(confirmation||continuation) {
                if(!pendingValid(pending,current,continuation)||continuation&&!key.equals(pending.continuationKey()))
                    throw new DomainException("AGENT_PLAN_STALE","作品或任务状态已变化，之前的操作计划已停止。请重新说明要执行的操作。");
                authorizedText=pending.authorizedText();
                plan=new AgentChatModel.Plan(null,Map.of(),"",pending.steps());
            } else if(lineRequest!=null&&executor("rewrite_lyric_line")!=null) {
                authorizedText=lineRequest.instruction();
                plan=lineRequest.plan();
            } else if (songStatus) {
                plan=new AgentChatModel.Plan("get_current_song",Map.of(),"");
            } else if (videoChoice!=null) {
                authorizedText=videoChoice.command();
                plan=AgentVideoPreview.select(videoChoice,current,lastVideo,executor("create_music_video")!=null,json);
            } else if (videoPreview) {
                if(executor("video_capabilities")==null)
                    plan=new AgentChatModel.Plan("chat",Map.of(),"当前无法读取 MV 报价，请稍后再试。");
                else if(!AgentChatPolicy.previousVideoPrice(text)&&text.matches("(?is).*(?:《[^》]+》|(?:上|下)一(?:首|版)|第[一二三四五六七八九十0-9]+首|(?:previous|next) (?:song|version)|workId|assetId|[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}).*"))
                    plan=new AgentChatModel.Plan("chat",Map.of(),"请先打开要设计 MV 的那首作品和音频版本，再查看它的分镜与报价。");
                else plan=new AgentChatModel.Plan("video_capabilities",Map.of(),"");
            } else if (AgentChatPolicy.generalPriceOnly(text)&&executor("get_credits")!=null) {
                plan=new AgentChatModel.Plan("get_credits",Map.of(),"");
            } else if (pending!=null&&pending.quote()!=null&&AgentCreationRequest.paused(text)&&!AgentCreationRequest.priceOnly(text)){
                plan=AgentCreationRequest.reply("已取消这份报价。");
            } else if ((AgentCreationRequest.priceOnly(text)||AgentCreationRequest.paused(text)) && polish==null
                    &&com.qingfeng.music.agent.application.ExactLyricEdit.parse(text)==null
                    &&!AgentChatPolicy.lyricsRequested(text)
                    &&(AgentChatPolicy.musicRequested(text)||text.matches("(?is)(?:先别生成|只看价格)[。！!]*")||text.matches("(?is).*(?:生成音乐|生成歌曲|打磨歌词).*(?:只看|只想|报价).*"))) {
                var kind=text.contains("打磨歌词")?AgentCreationRequest.Action.POLISH_LYRICS:AgentCreationRequest.Action.GENERATE_SONG;
                plan=new AgentCreationRequest(kind,text).plan(current,pricing,lyricAllowance,owner);
            } else if (text.matches("(?i)(?:用当前歌词生成音乐|生成歌曲|generate music from the current lyrics)[。.!！]*")) {
                plan=new AgentCreationRequest(AgentCreationRequest.Action.GENERATE_SONG,text).plan(current,pricing,lyricAllowance,owner);
            } else if (AgentChatPolicy.confirmed(text) && pending==null) {
                plan=AgentCreationRequest.reply("目前没有待确认的创作报价，请先选择作品和操作。");
            } else if (polish != null) {
                String topic = polish == LyricPolishRequest.FROM_CONTEXT ? recentInspirationTopic(history, text) : "";
                if (!topic.isEmpty()) {
                    plan=AgentCreationRequest.reply("你想按「"+topic+"」写首稿，还是打磨已有歌词？写首稿可以说「帮我写一首歌词，主题是 "+topic+"」，打磨请先打开目标版本。");
                } else if (current != null && current.revisionId() != null && current.lyrics() != null && !current.lyrics().isBlank()) {
                    plan = new AgentChatModel.Plan("generate_lyrics", Map.of("mode", "rewrite", "revisionId", current.revisionId(), "text", text), "");
                } else {
                    String reply = locale != null && locale.startsWith("en")
                            ? "Open the lyric version you want to polish, or say “Write lyrics about …” with a topic for a first draft."
                            : "请先打开想润色的歌词版本。要从头写一版，可以直接说「帮我写一首歌词，主题是……」。";
                    plan = new AgentChatModel.Plan("chat", Map.of(), reply);
                }
            } else if(com.qingfeng.music.agent.application.ExactLyricEdit.needsReplacement(text)) {
                plan=new AgentChatModel.Plan("chat",Map.of(),"想把这句改成什么？请把新句写在「改成」后面，我会只替换你指定的那一行。");
            } else {
                var supplied=AgentLyricInput.parse(text);
                if(!supplied.lyrics().isBlank()&&supplied.instruction().isBlank()) {
                    ask(owner,conversation,lyricSteps(supplied.lyrics(),false,""),"保存提供的歌词",current,
                        "已收到你的完整歌词。确认后会新建作品并原样保存，不改写、不生成音乐。也可以直接告诉我曲风并说「用这些歌词生成音乐」。",null,null,false,false);
                    var outcome=new Outcome(null,null,current==null?null:current.songId(),current==null?null:current.revisionId(),current==null?null:current.assetId());
                    turns.complete(owner,conversation,key,json.writeValueAsString(outcome));
                    return snapshot(owner,conversation,null,outcome);
                }
                String suppliedLyrics=supplied.lyrics();
                if(suppliedLyrics.isBlank()&&AgentChatPolicy.musicRequested(text))suppliedLyrics=recentSuppliedLyrics(history);
                if(!suppliedLyrics.isBlank()&&(AgentChatPolicy.musicRequested(text)||AgentChatPolicy.actionRequested("save_lyrics",text))) {
                    authorizedText="保存提供的歌词，"+supplied.instruction();
                    plan=new AgentChatModel.Plan(null,Map.of(),"",lyricSteps(suppliedLyrics,AgentChatPolicy.musicRequested(text),supplied.instruction()));
                } else {
                    var exact=com.qingfeng.music.agent.application.ExactLyricEdit.parse(text);
                    String fast=AgentChatPolicy.currentSocial(text);
                    String lookup=AgentReadOnlyLookup.match(text,capabilities(),false);
                    var libraryCommand=libraryPlan(owner,conversation,text,displayedContext);
                    var acceptedLine=AgentResultCommand.acceptLatest(text,history);
                    if(exact!=null)plan=new AgentChatModel.Plan("replace_lyric_line",Map.of(),"");
                    else if(acceptedLine!=null){plan=acceptedLine;librarySelection=plan.orderedSteps().get(0);}
                    else if(lookup!=null)plan=new AgentChatModel.Plan(lookup,Map.of(),"");
                    else if(libraryCommand!=null&&executor(libraryCommand.action())!=null){
                        plan=libraryCommand;
                        librarySelection=plan.orderedSteps().get(0);
                    }
                    else if(AgentChatPolicy.newLyricBrief(text))plan=new AgentChatModel.Plan("generate_lyrics",Map.of("mode","new","text",text),"");
                    else if(AgentChatPolicy.usesCurrentLyrics(text)&&AgentChatPolicy.musicRequested(text)&&(current==null||current.revisionId()==null))
                        plan=new AgentChatModel.Plan("chat",Map.of(),"请先选择要谱曲的歌词版本。");
                    else if(text.matches("(?:请)?(?:看|看看|查看|打开|切换到)上一版(?:的)?歌词[。！!]*")&&executor("select_version")!=null)
                        plan=new AgentChatModel.Plan("select_version",Map.of("relative","previous"),"");
                    else if(fast!=null)plan=new AgentChatModel.Plan(fast,Map.of(),"");
                    else if(text.matches("(?:查看|列出|显示)?(?:全部|所有|可用)(?:功能|能力)|能力清单"))plan=new AgentChatModel.Plan("list_capabilities",Map.of(),"");
                    else if(!authorizedText.equals(text)&&executor("video_capabilities")!=null)plan=new AgentChatModel.Plan("video_capabilities",Map.of(),"");
                    else {
                        var state=conversations.state(owner,conversation);
                        progress(owner,conversation,key,"planning",null,0,"正在理解你的要求。");
                        plan=model.respond(new AgentChatModel.Context(text,locale==null?"zh-CN":locale,history(history),current,
                            state==null?null:state.currentSongJson(),capabilities(),results(history)).withExecution(execution));
                        modelCalls++;
                    }
                    plan=ensureExecutable(plan,authorizedText,current);
                }
            }
            List<Step> steps=normalizedSteps(plan.orderedSteps(),authorizedText);validatePlan(steps);
            final String originalIntent=authorizedText;
            String writtenLyricsWork=null;
            // Confirmations/continuations already carry a server-frozen object binding.
            boolean resolvedWork=(confirmation||continuation)&&pending.workResolved(),resolvedVersion=(confirmation||continuation)&&pending.versionResolved();
            SongCard resolvedTarget=resolvedWork||resolvedVersion?current:null;
            DisplayedContext expected=confirmation||continuation||((polish!=null||lineRequest!=null||videoPreview||videoChoice!=null)&&displayedContext==null)?DisplayedContext.forCard(current):displayedContext;
            for(int i=0;i<steps.size();i++) {
                AgentRequestScope.check();
                turns.assertActive(owner,conversation,key);
                current=current(owner);
                Step step=steps.get(i);String proposed=step.action();
                boolean libraryButton=step.equals(librarySelection);
                if(!libraryButton&&expected!=null)validateTarget(expected,current,step,authorizedText);
                Map<String,Object> args=new LinkedHashMap<>(step.args());
                // A preceding edit or selection can replace the revision captured by the planner.
                if(i>0&&("generate_song".equals(proposed)||"generate_lyrics".equals(proposed)))args.remove("revisionId");
                if(!libraryButton&&(WORK_TARGET.contains(proposed)||LYRIC_TARGET.contains(proposed))
                        &&AgentChatPolicy.currentWorkReference(authorizedText)&&!AgentChatPolicy.newLyricsRequested(authorizedText))
                    bindCurrent(proposed,args,current);
                boolean explicitlyConfirmed=confirmation&&i==0;
                if (!explicitlyConfirmed) {
                    args.remove(AgentCommercialQuote.KEY);
                    args.remove(AgentCommercialQuote.RECEIPT);
                }
                boolean rewrite = "generate_lyrics".equals(proposed) && AgentCreationRequest.rewriteRequested(authorizedText);
                boolean requested=libraryButton||entry!=null&&entry.action()==AgentCreationRequest.Action.POLISH_LYRICS&&"generate_lyrics".equals(proposed)
                        ||rewrite&&!AgentCreationRequest.priceOnly(authorizedText)&&!AgentCreationRequest.paused(authorizedText)
                        ||AgentChatPolicy.actionRequested(proposed,authorizedText);
                boolean sectionEdit="modify_section".equals(proposed);
                boolean quotedAction=sectionEdit||"generate_song".equals(proposed)||"create_music_video".equals(proposed)
                        ||("generate_lyrics".equals(proposed)&&!AgentChatPolicy.newLyricsRequested(authorizedText)
                            &&(polish!=null||rewrite
                                ||current!=null&&current.revisionId()!=null
                                    &&(!"new".equals(args.get("mode"))||AgentChatPolicy.currentWorkReference(authorizedText))));
                if("chat".equals(proposed)){append(owner,conversation,AgentChoiceMenu.reply(plan,safeReply(plan.reply()),locale));break;}
                var capability=capability(proposed);
                boolean proposedQuote="generate_song".equals(proposed)&&!AgentChatPolicy.chatOnly(authorizedText)&&!AgentChatPolicy.deniesAction(authorizedText)
                        && !AgentCreationRequest.priceOnly(authorizedText)&&!AgentCreationRequest.paused(authorizedText);
                if(!requested&&!explicitlyConfirmed&&!proposedQuote&&!"read".equals(capability.effect())) {
                    if(!quotedAction&&AgentChatPolicy.paidMusicAction(proposed)&&!AgentChatPolicy.chatOnly(authorizedText)&&!AgentChatPolicy.deniesAction(authorizedText)){
                        args.putIfAbsent("text",authorizedText);
                        ask(owner,conversation,replaceFirst(steps.subList(i,steps.size()),proposed,args),authorizedText,current,
                             "创作方向已准备好。生成音频会使用创作额度；确认后开始。",null,null,resolvedWork,resolvedVersion);
                    } else append(owner,conversation,Map.of("text","还没有执行「"+capability.description()+"」。这一步与本条指令未能对应；请说明要对当前作品执行该操作，或先选择另一首作品。","errorCode","AGENT_INTENT_UNRESOLVED"));
                    break;
                }
                if(!explicitlyConfirmed&&!"replace_lyric_line".equals(proposed)&&AgentChatPolicy.chatOnly(authorizedText)&&!"read".equals(capability.effect())){
                    append(owner,conversation,Map.of("text","我们可以先讨论这个功能，需要执行时再告诉我具体要求。"));break;
                }
                AgentApplicationActions executor=executor(proposed);
                // A confirmation is tied to the exact object/version that was shown. Preparing again
                // would silently replace expectedVersion and authorize deleting changed content.
                if(!explicitlyConfirmed){
                    args.remove("confirmationSummary");
                    if(executor!=null&&!"preview_music_video".equals(proposed))args=new LinkedHashMap<>(executor.prepare(owner,conversation,proposed,args,current));
                }
                Quote approved=null;
                if(quotedAction){
                    boolean video="create_music_video".equals(proposed);
                    if(current==null || (!video && current.revisionId()==null) || ((video||sectionEdit) && current.assetId()==null)){
                        append(owner,conversation,Map.of("text","请先选择要处理的作品和版本，再查看报价。")); break;
                    }
                    if(args.get("workId")!=null&&!current.songId().equals(args.get("workId"))
                            ||args.get("revisionId")!=null&&!Objects.equals(current.revisionId(),args.get("revisionId"))
                            ||(video||sectionEdit)&&args.get("assetId")!=null&&!Objects.equals(current.assetId(),args.get("assetId")))
                        throw new DomainException("AGENT_QUOTE_STALE","作品或版本不匹配，请重新选择后报价。");
                    if(!video&&!sectionEdit){
                        args.put("revisionId",current.revisionId());
                        args.put("mode","generate_song".equals(proposed)?"regenerate":"rewrite");
                    } else if(video && explicitlyConfirmed && pending.quote()==null){
                        args=new LinkedHashMap<>(executor.prepare(owner,conversation,proposed,args,current));
                    }
                    if(video && !(args.get("quotedCredits") instanceof Number))
                        throw new DomainException("AGENT_PRICE_UNAVAILABLE","请重新获取 MV 分镜和报价。");
                    long amount=video?((Number)args.get("quotedCredits")).longValue():AgentCreationRequest.amount(pricing,lyricAllowance,owner,current,proposed);
                    String sourceAsset=sectionEdit?current.assetId():null;
                    approved=explicitlyConfirmed?pending.quote():null;
                    if(approved==null||!proposed.equals(approved.action())||!current.songId().equals(approved.workId())
                            ||!Objects.equals(current.revisionId(),approved.revisionId())||current.revision()!=approved.workVersion()||amount!=approved.credits()
                            ||!Objects.equals(sourceAsset,approved.assetId())){
                        var quote=new Quote(UUID.randomUUID().toString(),proposed,current.songId(),current.revisionId(),current.revision(),amount,sourceAsset);
                        String label=video?"制作 MV":sectionEdit?"修改音频片段":"generate_song".equals(proposed)?"生成歌曲":"打磨歌词";
                        String brief=args.get("confirmationSummary") instanceof String summary?"\n"+summary:"";
                        String description="《"+current.title()+"》"+(current.revisionId()==null?"":"（歌词版本 "+current.revisionId()+"）")
                                +"，"+label+"将使用 "+amount+" 积分。请确认后继续。"+brief;
                        ask(owner,conversation,replaceFirst(steps.subList(i,steps.size()),proposed,args),authorizedText,current,description,null,null,resolvedWork,resolvedVersion,quote);
                        break;
                    }
                }
                var commercial=!quotedAction && commercialQuotes!=null && pricing.enabled()
                        ? AgentCommercialQuote.forStep(proposed,args,current,conversation,authorizedText) : null;
                com.qingfeng.music.credits.CreationSpending spending=null;
                if (commercial!=null) {
                    if (!explicitlyConfirmed || !(args.get(AgentCommercialQuote.RECEIPT) instanceof String) || !(args.get(AgentCommercialQuote.KEY) instanceof String)) {
                        var offer=commercial.offer(commercialQuotes,owner,args);
                        var marker=new Quote(offer.id(),proposed,current==null?null:current.songId(),
                                current==null?null:current.revisionId(),current==null?0:current.revision(),offer.total(),null);
                        var summary=Objects.toString(args.get("confirmationSummary"),"");
                        ask(owner,conversation,replaceFirst(steps.subList(i,steps.size()),proposed,args),authorizedText,current,
                                capability.description()+"。"+summary+" "+AgentCommercialQuote.description(offer),null,null,resolvedWork,resolvedVersion,marker);
                        break;
                    }
                    spending=commercial.confirm(commercialQuotes,owner,args);
                } else if (approved!=null && "create_music_video".equals(proposed)) {
                    var videoQuote=approved;
                    spending=new com.qingfeng.music.credits.CreationSpending(videoQuote.id(),(payer,work,request,item,cost)->{
                        if (!owner.equals(payer) || !videoQuote.workId().equals(work) || !videoQuote.id().equals(request)
                                || item!=com.qingfeng.music.credits.CreationSpending.Item.VIDEO || cost!=videoQuote.credits())
                            throw new DomainException("AGENT_QUOTE_STALE","MV 的目标或报价已变化，请重新确认。");
                    });
                }
                if(!quotedAction&&("destructive".equals(capability.effect())||AgentChatPolicy.requiresConfirmation(proposed))&&!explicitlyConfirmed){
                    String target=String.valueOf(args.getOrDefault("title",current==null?"当前账号":current.title()));
                    if(args.get("workId")!=null)target+="（作品 "+args.get("workId")+"，版本 "+args.getOrDefault("expectedVersion","当前")+"）";
                    ask(owner,conversation,replaceFirst(steps.subList(i,steps.size()),proposed,args),authorizedText,current,
                         "请确认："+capability.description()+"。目标："+target+"。"+(args.get("confirmationSummary") instanceof String summary&&!summary.isBlank()?"\n"+summary:""),null,null,resolvedWork,resolvedVersion);break;
                }
                if(SOCIAL.contains(proposed)&&needsResolvedSocialTarget(proposed,authorizedText)
                        &&(!sameTarget(resolvedTarget,current)||versionReference(authorizedText)&&!resolvedVersion
                            ||requiresWorkResolution(authorizedText)&&!resolvedWork)) {
                    append(owner,conversation,Map.of("text","还没有确认你指定的那首作品或版本，本次没有执行这项操作。请先从作品或版本列表选择目标，再继续。"));break;
                }
                String stepKey=commercial!=null?(String)args.get(AgentCommercialQuote.KEY):
                        approved!=null?approved.id():steps.size()==1?key:derivedKey(key+":"+i+":"+proposed);
                progress(owner,conversation,key,"tool_started",proposed,i+1,"正在处理："+capability.description());
                if("list_capabilities".equals(proposed)){
                    var items=capabilities().stream().map(c->new Item(c.id(),c.description(),c.effect().equals("native")?"在对话内打开专用操作窗口":"可通过对话执行",Map.of())).toList();
                    progress(owner,conversation,key,"tool_finished",proposed,i+1,"已取得功能列表。");
                    appendResult(owner,conversation,new Result("以下是当前可用功能，可直接对话操作或在对话内打开专用面板。外部商业发行和无缝音频延长尚未提供。","capabilities",items,List.of(),proposed));action=proposed;
                } else if(SOCIAL.contains(proposed)&&social!=null) {
                    AgentRequestScope.check();
                    var result=social.execute(owner,conversation,proposed,authorizedText,stepKey,current);
                    turns.assertActive(owner,conversation,key);action=result.action();shareUrl=result.shareUrl();if(shareUrl!=null)sharedCard=current;
                    if(action!=null&&CLIENT_MEDIA.contains(action)){clientAction=action;clientCard=current;}
                    var body=new LinkedHashMap<String,Object>();body.put("text",result.reply());body.put("action",action);body.put("shareUrl",shareUrl);
                    progress(owner,conversation,key,"tool_finished",proposed,i+1,"本步骤已返回结果，请查看具体说明。");
                    body.put("songId",current==null?null:current.songId());body.put("revisionId",current==null?null:current.revisionId());body.put("assetId",current==null?null:current.assetId());append(owner,conversation,body);
                    if(action==null)break;
                } else if(executor!=null) {
                    AgentRequestScope.check();
                    var boundArgs=args;var target=current;var instruction=authorizedText;
                    Supplier<Result> execute=()->executor.execute(owner,conversation,proposed,boundArgs,instruction,stepKey,target);
                    var result=spending==null?execute.get():spending.dispatch(execute);
                    turns.assertActive(owner,conversation,key);
                    progress(owner,conversation,key,"tool_finished",proposed,i+1,"本步骤已返回结果，请查看具体说明。");
                    appendResult(owner,conversation,result);action=result.action();
                    if(action==null||"native".equals(capability.effect()))break;
                } else if(AgentTool.fromId(proposed)!=null) {
                    var tool=AgentTool.fromId(proposed);
                    if(tool==AgentTool.GENERATE_SONG&&current!=null&&Objects.equals(writtenLyricsWork,current.songId())) {
                        args.put("mode","regenerate");args.put("revisionId",current.revisionId());
                    }
                    AgentRequestScope.check();
                    var toolArgs=arguments(tool,args,authorizedText,current);
                    var charge=approved==null?null:new ConfirmedCreation(owner,approved.workId(),approved.revisionId(),approved.workVersion(),
                            tool==AgentTool.GENERATE_SONG||tool==AgentTool.MODIFY_SECTION?UsageBudget.Kind.MUSIC:UsageBudget.Kind.LYRICS,
                            stepKey,approved.credits(),approved.assetId());
                    Supplier<ToolResult> dispatch=()->tools.dispatch(tool,toolArgs,owner,stepKey);
                    var result=spending!=null?spending.dispatch(dispatch):charge==null?dispatch.get():charge.dispatch(dispatch);
                    turns.assertActive(owner,conversation,key);
                    if(ToolResult.BUSY.equals(result.status())){append(owner,conversation,Map.of("text",result.progress()==null?"已有任务正在生成，请完成后再试。":result.progress()));break;}
                    if(!ToolResult.OK.equals(result.status())){append(owner,conversation,Map.of("text","这一步没有完成，后续操作已停止。请检查当前作品后重试。"));break;}
                    progress(owner,conversation,key,"tool_finished",proposed,i+1,"本步骤已返回结果，请查看作品和任务状态。");
                    action=proposed;
                    if(songStatus&&tool==AgentTool.GET_CURRENT_SONG)appendResult(owner,conversation,AgentSongStatus.result(result.songCard(),locale));
                    else {
                        String reply=completedReply(tool);
                        SongCard actual=current(owner);
                        if((tool==AgentTool.GENERATE_LYRICS||tool==AgentTool.GET_CURRENT_SONG)&&actual!=null)
                            reply+="\n《"+actual.title()+"》\n状态："+actual.status()+(actual.taskId()==null?"":"；任务："+actual.taskId())+"\n"+(actual.lyrics()==null?"尚无歌词。":actual.lyrics());
                        append(owner,conversation,Map.of("text",reply));
                    }
                } else throw new DomainException("AGENT_ACTION_UNAVAILABLE","当前环境未启用这项操作。");
                SongCard updated=current(owner);
                if(Set.of("select_work","select_version","select_audio","create_work","save_lyrics","replace_lyric_line","generate_lyrics","generate_song").contains(proposed))
                    expected=DisplayedContext.forCard(updated);
                if(Set.of("select_version","select_audio").contains(proposed)) {
                    resolvedWork=resolvedWork&&resolvedTarget!=null&&updated!=null&&Objects.equals(resolvedTarget.songId(),updated.songId());
                    resolvedTarget=updated;resolvedVersion=true;
                } else if("select_work".equals(proposed)) {
                    resolvedTarget=updated;resolvedWork=updated!=null;resolvedVersion=false;
                } else if(Set.of("create_work","generate_lyrics","generate_song","save_lyrics").contains(proposed)&&resolvedTarget!=null) {
                    boolean sameWork=updated!=null&&Objects.equals(resolvedTarget.songId(),updated.songId());
                    resolvedWork=resolvedWork&&sameWork;
                    resolvedVersion=resolvedVersion&&sameWork&&Objects.equals(resolvedTarget.revisionId(),updated.revisionId());
                    resolvedTarget=resolvedWork||resolvedVersion?updated:null;
                }
                if(("generate_lyrics".equals(proposed)||"save_lyrics".equals(proposed))&&updated!=null)writtenLyricsWork=updated.songId();
                if(i+1<steps.size()&&"edit_cover".equals(proposed)) {
                    append(owner,conversation,Map.of("text","封面任务已提交，后续步骤需要等新封面完成后再执行。可以查询封面列表查看进度。"));break;
                }
                if(i+1<steps.size()&&updated!=null&&updated.taskId()!=null&&ACTIVE.contains(updated.status())&&AgentChatPolicy.paidMusicAction(proposed)){
                    var remaining=steps.subList(i+1,steps.size());
                    if(remaining.stream().anyMatch(s->!AgentChatPolicy.actionRequested(s.action(),originalIntent)&&!"read".equals(capability(s.action()).effect()))){
                        append(owner,conversation,Map.of("text","生成任务已提交。后续动作还需要你明确说明，暂未安排。"));break;
                    }
                    ask(owner,conversation,remaining,authorizedText,updated,"任务正在处理，完成后会继续你已安排的后续操作。",updated.taskId(),derivedKey(key+":continue"),resolvedWork,resolvedVersion);break;
                }
                // A query can resolve the IDs needed by the original instruction ('上一版').
                // Replan once using only persisted tool results; original authorization never grows.
                if(i+1==steps.size()&&(modelCalls==1||modelCalls==0&&"video_capabilities".equals(proposed))&&!confirmation&&!continuation&&"read".equals(capability.effect())
                        &&!AgentChatPolicy.previousVideoPrice(originalIntent)&&!AgentChatPolicy.generalPriceOnly(originalIntent)) {
                    AgentRequestScope.check();
                    var observed=conversations.listRecentMessages(owner,conversation,80);var state=conversations.state(owner,conversation);
                    boolean videoQuote="video_capabilities".equals(proposed);
                    boolean storyboard=videoQuote&&updated!=null&&(updated.assetId()!=null||updated.revisionId()!=null&&updated.lyrics()!=null&&!updated.lyrics().isBlank())
                        &&originalIntent.matches("(?is).*(?:MV|视频|分镜|music video|storyboard).*")&&executor("preview_music_video")!=null;
                    if(videoQuote&&!storyboard)break;
                    if(storyboard&&!sameTarget(current,updated))throw new DomainException("AGENT_MEDIA_TARGET_CHANGED","歌曲或音频版本已切换，请重新查看分镜与报价。");
                    String followIntent=storyboard?originalIntent+(updated.assetId()==null
                            ?"\n请调用 preview_music_video，结合当前歌词中的具体意象、故事和曲风，写3至6个连贯镜头，描述人物、场景、动作与镜头衔接。当前无音频，只交付创意草稿，不填写时长、assetId、分辨率或报价，不提交视频。"
                            :"\n请调用 preview_music_video 交付完整分镜：依据真实时长每30秒一段，结合当前歌词与音乐风格，描述人物、场景、动作和镜头衔接。尚未选择分辨率时省略resolution，系统将返回三档报价。不要提交视频。"):originalIntent;
                    var context=new AgentChatModel.Context(followIntent,locale==null?"zh-CN":locale,history(observed),updated,
                        state==null?null:state.currentSongJson(),storyboard?List.of(capability("preview_music_video")):capabilities(),results(observed)).withExecution(execution);
                    AgentChatModel.Plan next;
                    try { next=model.respond(context); }
                    catch(RuntimeException unavailable){
                        if(!storyboard)throw unavailable;
                        AgentRequestScope.check();
                        next=AgentChatModel.Plan.unavailable("使用基础分镜");
                    }
                    modelCalls=2;
                    if(storyboard)next=AgentVideoPreview.storyboard(next,updated,originalIntent);
                    else next=ensureExecutable(next,originalIntent,updated);
                    var follow=normalizedSteps(next.orderedSteps(),originalIntent);
                    // A planner that repeats the same query has made no progress. Do not execute it twice.
                    var completedSteps=List.copyOf(steps.subList(0,i+1));
                    if(follow.stream().anyMatch(completedSteps::contains))break;
                    var expanded=new ArrayList<>(steps);expanded.addAll(follow);validatePlan(expanded);
                    steps=expanded;plan=next;
                }
            }
        } catch(DomainException error) {
            turns.assertActive(owner,conversation,key);append(owner,conversation,Map.of("text",error.getMessage(),"errorCode",error.code()));
        } catch(RuntimeException error) {
            turns.assertActive(owner,conversation,key);append(owner,conversation,Map.of("text","本次处理未能完整返回，后续步骤已停止。请查看当前作品和任务状态，避免重复提交。","errorCode","AGENT_TURN_FAILED"));
        }
        SongCard finalCard=current(owner),outcomeCard=clientCard!=null?clientCard:sharedCard==null?finalCard:sharedCard;
        // Read-only results must not swallow an earlier browser action. Its media target is frozen,
        // and snapshot validates it against the very card returned to the browser (including retries).
        if(clientAction!=null)action=clientAction;
        var outcome=new Outcome(action,shareUrl,outcomeCard==null?null:outcomeCard.songId(),outcomeCard==null?null:outcomeCard.revisionId(),outcomeCard==null?null:outcomeCard.assetId());
        turns.complete(owner,conversation,key,json.writeValueAsString(outcome));
        return snapshot(owner,conversation,action,outcome);
    }
    /** Older clients send the button label and a new transport key for the same displayed quote. */
    String approvalMessage(String owner, String conversation, String text, DisplayedContext displayed) {
        if (text == null || displayed == null || displayed.creationAction() != null || displayed.promptId() == null) return text;
        String message = text.strip();
        boolean token = message.startsWith("#approve:");
        if (!token && (!AgentChatPolicy.confirmed(message) || message.startsWith("确认删除"))) return text;
        var prompt = turns.displayedAssistantMessage(owner, conversation, displayed.promptId())
                .map(json::readTree);
        if (prompt.isEmpty() || !prompt.get().hasNonNull("creationQuote")) {
            if (token) throw new DomainException("AGENT_PROMPT_CONFLICT", "请核对当前作品的报价后再确认。");
            return text;
        }
        var card = prompt.get();
        var quote = json.treeToValue(card.path("creationQuote"), Quote.class);
        String command = "#approve:" + quote.id();
        if (!Objects.equals(quote.workId(), displayed.workId()) || !Objects.equals(quote.revisionId(), displayed.revisionId())
                || token && !command.equals(message)
                || "create_music_video".equals(quote.action()) && displayed.media() != null
                    && !Objects.equals(card.path("pendingMedia").path("assetId").asText(null), displayed.media().assetId())) {
            throw new DomainException("AGENT_PROMPT_CONFLICT", "确认的作品、版本或报价已变化，请重新查看报价。");
        }
        return command;
    }

    private void validateDecision(String owner,String conversation,String message,DisplayedContext displayed){
        if(displayed!=null&&displayed.historyEpoch()!=null&&displayed.historyEpoch()!=conversations.historyEpoch(owner,conversation))
            throw new DomainException("AGENT_HISTORY_CONFLICT","对话已清空，请在当前对话重新发送。");
        boolean token=message.startsWith("#approve:");
        if(displayed!=null && displayed.creationAction()!=null){
            if(token)throw new DomainException("AGENT_PROMPT_CONFLICT","请使用原报价卡上的确认操作。");
            return;
        }
        boolean numbered=AgentChoiceMenu.numberedInput(message);
        if(!token&&!AgentChatPolicy.confirmed(message)&&!CANCEL_PLAN.contains(message)&&!(numbered&&displayed!=null))return;
        var history=conversations.listRecentMessages(owner,conversation,80);
        if(numbered){
            AgentChoiceMenu.validateDisplayedMenu(message,history,displayed.promptId());
            return;
        }
        var prompt=pending(history);
        if(displayed!=null&&!Objects.equals(displayed.promptId(),prompt==null?null:prompt.messageId()))
            throw new DomainException("AGENT_PROMPT_CONFLICT","待确认的操作已变化，请核对最新卡片后再选择。");
        if(token && (prompt==null||prompt.quote()==null||!message.equals("#approve:"+prompt.quote().id())))
            throw new DomainException("AGENT_PROMPT_CONFLICT","这份报价已失效，请查看当前作品并重新报价。");
        if(prompt!=null&&prompt.quote()!=null&&!token&&AgentChatPolicy.confirmed(message)
                &&(displayed==null||!Objects.equals(prompt.messageId(),displayed.promptId())))
            throw new DomainException("AGENT_PROMPT_CONFLICT","请使用这份报价上的确认按钮，或先重新获取报价。");
        if((token||AgentChatPolicy.confirmed(message))&&prompt!=null&&prompt.quote()!=null&&displayed!=null
                &&(!Objects.equals(displayed.workId(),prompt.songId())||!Objects.equals(displayed.revisionId(),prompt.revisionId())))
            throw new DomainException("AGENT_PROMPT_CONFLICT","确认的作品或歌词版本有变，请重新获取报价。");
        if(prompt==null||!AgentChatPolicy.confirmed(message))return;
        String action=prompt.steps().get(0).action();
        boolean wrongDelete=message.startsWith("确认删除")&&!Set.of("delete_work","erase_analytics","remove_artist_song").contains(action);
        boolean wrongGenerate=message.matches("(?:确认生成|开始生成|生成吧)[。！! ]*")&&!Set.of("generate_song","generate_lyrics","modify_section","create_music_video","retry_music_video_shot","start_quick_creation","retry_quick_creation","generate_avatar").contains(action);
        if(prompt.automatic()||wrongDelete||wrongGenerate)
            throw new DomainException("AGENT_PROMPT_CONFLICT","这条确认与卡片上的操作不符，请核对后使用卡片上的选项。");
    }
    private void validateTarget(DisplayedContext expected,SongCard current,Step step,String instruction){
        String action=step.action();
        if(Set.of("video_capabilities","preview_music_video").contains(action)&&AgentChatPolicy.videoPreviewOnly(instruction)){
            if(!expected.matches(current)||expected.media()!=null&&!Objects.equals(expected.media().assetId(),current==null?null:current.assetId()))
                throw new DomainException("AGENT_MEDIA_TARGET_CHANGED","当前歌曲或音频版本已切换，请重新选择要设计 MV 的音频。");
            return;
        }
        boolean previous="select_version".equals(action)&&"previous".equals(step.args().get("relative"));
        if(!LYRIC_TARGET.contains(action)&&!WORK_TARGET.contains(action)&&!SOCIAL.contains(action)&&!previous)return;
        if("generate_lyrics".equals(action)&&AgentChatPolicy.newLyricsRequested(instruction))return;
        if(!Objects.equals(expected.workId(),current==null?null:current.songId())
                ||(previous||LYRIC_TARGET.contains(action)||AUDIO_TARGET.contains(action))&&!expected.matches(current))
            throw new DomainException("AGENT_LYRIC_TARGET_CHANGED","当前作品或歌词版本已切换，请重新打开你要操作的那一版。");
        var media=expected.media();
        if(media!=null&&!mediaMatches(action,media,current))
            throw new DomainException("AGENT_MEDIA_TARGET_CHANGED","当前音频或生成任务已变化，请重新选择后再操作。");
    }
    private static boolean mediaMatches(String action,DisplayedMedia media,SongCard current){
        if("cancel".equals(action))return Objects.equals(media.taskId(),current==null?null:current.taskId());
        return !AUDIO_TARGET.contains(action)||Objects.equals(media.assetId(),current==null?null:current.assetId());
    }
    private static void bindCurrent(String action,Map<String,Object> args,SongCard current){
        if(current==null)throw new DomainException("AGENT_WORK_REQUIRED","请先打开要操作的作品。");
        boolean otherWork=args.get("workId") instanceof String id&&!id.equals(current.songId());
        boolean otherVersion=LYRIC_TARGET.contains(action)&&args.get("revisionId") instanceof String id&&!id.equals(current.revisionId());
        boolean otherBase="save_lyrics".equals(action)&&args.get("baseRevisionId") instanceof String id&&!id.equals(current.revisionId());
        if(otherWork||otherVersion||otherBase)
            throw new DomainException("AGENT_LYRIC_TARGET_CHANGED","指定的目标与当前作品或歌词版本不一致，请重新选择。");
        if(AUDIO_TARGET.contains(action)&&args.get("assetId") instanceof String id&&!id.equals(current.assetId()))
            throw new DomainException("AGENT_MEDIA_TARGET_CHANGED","指定的音频与当前选择不一致，请重新选择。");
        if(args.containsKey("query")||args.containsKey("index"))args.put("workId",current.songId());
        if("generate_song".equals(action))args.put("mode","regenerate");
        if("generate_lyrics".equals(action))args.put("mode",current.revisionId()==null?"regenerate":"rewrite");
    }
    private AgentChatModel.Plan libraryPlan(String owner,String conversation,String text,DisplayedContext displayed){
        var resultCommand=AgentResultCommand.resolve(text,owner,conversation,conversations);
        if(resultCommand!=null)return resultCommand;
        var plan=AgentLibraryCommand.parse(text);
        if(plan==null||displayed==null||!(plan.args().get("index") instanceof Integer index))return plan;
        var ref=displayed.workList();
        var stale=new DomainException("AGENT_WORK_LIST_CHANGED","这条序号没有对应的作品列表，请重新列出作品，或直接点击原结果卡中的歌。");
        if(ref==null||ref.messageId()==null||ref.seq()<1||ref.seq()==Long.MAX_VALUE)throw stale;
        var rows=conversations.listMessagesBefore(owner,conversation,ref.seq()+1,1);
        if(rows.isEmpty())throw stale;
        var row=rows.get(0);
        if(row.seq()!=ref.seq()||!ref.messageId().equals(row.id())||!"assistant".equals(row.role())
                ||!AgentMessage.KIND_TEXT.equals(row.kind())||!AgentMessage.STATE_DONE.equals(row.state()))throw stale;
        var body=json.readTree(row.contentJson());
        if(!Set.of("works","memory").contains(body.path("kind").asText(""))||!body.path("items").isArray())throw stale;
        var item=body.path("items").path(index-1);
        if(item.isMissingNode())throw new DomainException("AGENT_WORK_LIST_RANGE","这个作品列表没有第 "+index+" 首，请按卡片上的序号选择。");
        var data=item.path("data");
        String workId=data.path("workId").asText("");
        if(workId.isBlank()||!workId.equals(item.path("id").asText()))throw stale;
        return AgentLibraryCommand.select(workId,data.path("revisionId").asText(null));
    }
    private List<Step> normalizedSteps(List<Step> steps,String intent) {
        if(!AgentChatPolicy.lyricsOnly(intent))return steps;
        return steps.stream().map(s->"generate_song".equals(s.action())?new Step("generate_lyrics",s.args()):s).toList();
    }
    private List<Step> lyricSteps(String lyrics,boolean music,String instruction) {
        var steps=new ArrayList<Step>();
        steps.add(new Step("create_work",Map.of("title","自带歌词作品")));
        steps.add(new Step("save_lyrics",Map.of("title","自带歌词作品","lyrics",lyrics)));
        if(music)steps.add(new Step("generate_song",Map.of("text",instruction,"mode","regenerate")));
        return steps;
    }
    private String recentSuppliedLyrics(List<AgentMessage> history) {
        // Only the immediately preceding user turn can supply a new lyric body.
        // A completed save or intervening request must not import an old lyric again.
        for(int i=history.size()-1;i>=0;i--) {
            var m=history.get(i);var body=json.readTree(m.contentJson());
            if("save_lyrics".equals(body.path("action").asText()))return "";
            if("user".equals(m.role()))return AgentLyricInput.parse(body.path("text").asText("")).lyrics();
        }
        return "";
    }
    private String recentInspirationTopic(List<AgentMessage> history, String command) {
        // Only the preceding user brief can supply material. Repeating the same unexecuted
        // request after a planner outage still refers to that brief.
        for (int i = history.size() - 1; i >= 0; i--) {
            var row = history.get(i);
            if (!AgentMessage.KIND_TEXT.equals(row.kind()) || !AgentMessage.STATE_DONE.equals(row.state())) break;
            var body = json.readTree(row.contentJson());
            String text = body.path("text").asText("");
            if ("user".equals(row.role())) {
                if (command.equals(text)) continue;
                return LyricPolishRequest.topicFromBrief(text);
            }
            if (!"assistant".equals(row.role())) break;
            String kind = body.path("kind").asText("");
            if ("progress".equals(kind) && "planning".equals(body.path("stage").asText())) continue;
            if ((!kind.isEmpty() && !"choice_menu".equals(kind)) || body.hasNonNull("action")
                    || (body.hasNonNull("errorCode") && !"AGENT_CHAT_UNAVAILABLE".equals(body.path("errorCode").asText()))) break;
        }
        return "";
    }

    private boolean recentStoryboardRequest(List<AgentMessage> history) {
        int users=0;
        for(int i=history.size()-1;i>=0&&users<3;i--) {
            var m=history.get(i);if(!"user".equals(m.role()))continue;users++;
            String text=json.readTree(m.contentJson()).path("text").asText("");
            if(text.matches("(?is).*(?:分镜|MV).*(?:方案|费用|报价|预览).*")&&!AgentChatPolicy.chatOnly(text)&&!text.matches("(?s).*(?:不要|取消|停止).*"))return true;
            if(!text.matches("(?s)(?:打开作品.*|查看我的作品|需要|好的|可以|继续)"))return false;
        }
        return false;
    }
    private AgentChatModel.Plan ensureExecutable(AgentChatModel.Plan plan,String text,SongCard current) {
        String instruction=AgentLyricInput.parse(text).instruction();
        if(AgentChatPolicy.previousVideoPrice(instruction)&&executor("video_capabilities")!=null)
            return new AgentChatModel.Plan("video_capabilities",Map.of(),"");
        if(AgentChatPolicy.generalPriceOnly(instruction)&&executor("get_credits")!=null)
            return new AgentChatModel.Plan("get_credits",Map.of(),"");
        if(instruction.matches("(?:歌词呢|查看歌词|显示完整歌词|完整歌词|正在制作吗|生成好了吗)[？?。！!]*"))
            return new AgentChatModel.Plan("get_current_song",Map.of(),"");
        if (plan.plannerUnavailable()) return plan;
        boolean chat=plan.orderedSteps().stream().allMatch(s->"chat".equals(s.action()));
        if(chat && plan.reply()!=null && plan.reply().startsWith("还没有执行「")
                && instruction.matches("(?:请|请帮我|帮我)?(?:直接)?(?:开始)?(?:生成|写)歌词[。！!]?"))
            return new AgentChatModel.Plan("generate_lyrics",Map.of("text",instruction),"");
        // Parser rejections and genuine clarification must never be upgraded to paid work.
        if(chat&&plan.reply()!=null&&plan.reply().matches("(?s).*(?:尚未|还没有|不能|无法|请先|请选择|需要确认|不支持|未执行).*"))return plan;
        boolean blockedDraft=plan.orderedSteps().stream().anyMatch(s->"create_work".equals(s.action()))&&!AgentChatPolicy.actionRequested("create_work",text);
        if(blockedDraft&&(AgentChatPolicy.musicRequested(text)||AgentChatPolicy.lyricsRequested(text))) {
            var remaining=plan.orderedSteps().stream().filter(s->!"create_work".equals(s.action())).toList();
            if(!remaining.isEmpty())return new AgentChatModel.Plan(null,Map.of(),plan.reply(),remaining);
        }
        if(chat||blockedDraft) {
            if(AgentChatPolicy.musicRequested(text))return new AgentChatModel.Plan("generate_song",Map.of("text",instruction),"");
            if(AgentChatPolicy.lyricsRequested(text))return new AgentChatModel.Plan("generate_lyrics",Map.of("text",instruction),"");
            if(AgentChatPolicy.actionRequested("edit_cover",text)&&executor("edit_cover")!=null)
                return new AgentChatModel.Plan("edit_cover",Map.of("prompt",instruction),"");
            if(!AgentChatPolicy.chatOnly(text)&&text.matches("(?is).*(?:分镜|MV).*(?:方案|费用|报价|预览).*")&&executor("video_capabilities")!=null)
                return new AgentChatModel.Plan("video_capabilities",Map.of(),"");
            if(AgentChatPolicy.actionRequested("create_music_video",text)&&executor("video_capabilities")!=null)
                return new AgentChatModel.Plan("video_capabilities",Map.of(),"");
        }
        // A plain model reply is never evidence that a write happened.
        if(chat&&plan.reply()!=null&&plan.reply().matches("(?s).*(?:已打开|已保存|已生成|已经生成|已提交|已开始|已经开始|正在制作|已按.*准备生成|已列出|已查询|已找到|没有可选音频|没有音频).*"))
            return new AgentChatModel.Plan("chat",Map.of(),"这一步还没有取得实际结果。你可以查看当前作品的音频或歌词版本，确认后继续；原作品保持原样。");
        return plan;
    }
    private void validatePlan(List<Step> steps) {
        if(steps.isEmpty()||steps.size()>6)throw new DomainException("INVALID_AGENT_PLAN","一次最多处理六个步骤，请把任务分成几次完成。");
        int audio=0,lyrics=0,clientMedia=0;var writes=new HashSet<Step>();var paidTypes=new HashSet<String>();
        for(var step:steps){
            if("chat".equals(step.action()))continue;
            var capability=capability(step.action());
            if("paid".equals(capability.effect())&&!paidTypes.add(step.action()))throw new DomainException("INVALID_AGENT_PLAN","一次请求每种付费操作最多执行一次。请先查看这次结果，再继续下一次创作。");
            if(clientMedia>0&&!"read".equals(capability.effect()))throw new DomainException("INVALID_AGENT_PLAN","一次只能播放或下载一首作品；之后只能查询信息。请先完成作品切换和修改，再单独播放或下载。");
            if(CLIENT_MEDIA.contains(step.action()))clientMedia++;
            if(!"read".equals(capability.effect())&&!writes.add(step))throw new DomainException("INVALID_AGENT_PLAN","计划包含重复操作，本次没有继续执行。请明确每一步需要处理的作品。");
            if(AgentChatPolicy.paidMusicAction(step.action()))audio++;if("generate_lyrics".equals(step.action()))lyrics++;
        }
        if(audio>1||lyrics>1)throw new DomainException("INVALID_AGENT_PLAN","一次请求最多生成一组音乐和一版歌词。请先完成当前版本，再继续创作。");
    }
    private void ask(String owner,String conversation,List<Step> steps,String authorizedText,SongCard current,String text,String taskId,String continuationKey,boolean workResolved,boolean versionResolved) {
        ask(owner,conversation,steps,authorizedText,current,text,taskId,continuationKey,workResolved,versionResolved,null);
    }
    private void ask(String owner,String conversation,List<Step> steps,String authorizedText,SongCard current,String text,String taskId,String continuationKey,boolean workResolved,boolean versionResolved,Quote quote) {
        var body=new LinkedHashMap<String,Object>();
        if(quote!=null)body.put("creationQuote",quote);
        body.put("text",text);body.put("kind",continuationKey==null?"confirmation":"waiting");
        body.put("pendingSteps",steps);body.put("authorizedText",authorizedText);body.put("pendingSongId",current==null?null:current.songId());
        body.put("pendingRevisionId",current==null?null:current.revisionId());body.put("pendingTaskId",taskId);body.put("continuationKey",continuationKey);
        body.put("pendingWorkResolved",workResolved);body.put("pendingVersionResolved",versionResolved);
        if(current!=null)body.put("pendingMedia",new DisplayedMedia(current.assetId(),current.taskId()));
        body.put("commands",continuationKey==null?List.of(new Command("确认执行",quote==null?"确认执行":"#approve:"+quote.id(),"send"),new Command("取消","取消操作","send")):List.of(new Command("停止后续操作","停止后续操作","send")));append(owner,conversation,body);
    }
    private Pending pending(List<AgentMessage> history) {
        for(int i=history.size()-1;i>=0;i--){
            var m=history.get(i);
            // A newer user message supersedes an older pending plan, including while its model call is running.
            if("user".equals(m.role())&&AgentMessage.KIND_TEXT.equals(m.kind()))return null;
            if(!"assistant".equals(m.role())||!AgentMessage.KIND_TEXT.equals(m.kind()))continue;
            var b=json.readTree(m.contentJson());if("progress".equals(b.path("kind").asText()))continue;if(!b.path("pendingSteps").isArray())return null;
            List<Step> steps=new ArrayList<>();for(var s:b.path("pendingSteps"))steps.add(new Step(s.path("action").asText(),json.convertValue(s.path("args"),Map.class)));
            if(steps.isEmpty())return null;
            var media=b.path("pendingMedia");
            return new Pending(m.id(),steps,b.path("authorizedText").asText(""),b.path("pendingSongId").asText(null),b.path("pendingRevisionId").asText(null),b.path("pendingTaskId").asText(null),b.path("continuationKey").asText(null),m.createdAt(),b.path("pendingWorkResolved").asBoolean(false),b.path("pendingVersionResolved").asBoolean(false),
                media.isObject()?new DisplayedMedia(media.path("assetId").asText(null),media.path("taskId").asText(null)):null,b.hasNonNull("creationQuote")?json.treeToValue(b.path("creationQuote"),Quote.class):null);
        }return null;
    }
    private boolean pendingValid(Pending p,SongCard current,boolean automatic) {
        if(p.createdAt()==null||Duration.between(p.createdAt(),Instant.now()).compareTo(Duration.ofHours(automatic?24:1))>0)return false;
        if(!Objects.equals(p.songId(),current==null?null:current.songId())||!Objects.equals(p.revisionId(),current==null?null:current.revisionId()))return false;
        if(!automatic)return p.media()==null||mediaMatches(p.steps().get(0).action(),p.media(),current);
        return current!=null&&Objects.equals(p.taskId(),current.taskId())&&"SUCCEEDED".equals(current.status());
    }
    private static List<Step> replaceFirst(List<Step> steps,String action,Map<String,Object> args){var r=new ArrayList<>(steps);r.set(0,new Step(action,args));return r;}
    private static String derivedKey(String text){return UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8)).toString();}
    private static String safeReply(String reply){return reply==null||reply.isBlank()?"可以继续告诉我你的想法，或说「查看所有功能」。":reply;}
    private void appendResult(String owner,String conversation,Result r){var b=new LinkedHashMap<String,Object>();b.put("text",r.reply());b.put("kind",r.kind());b.put("items",r.items());b.put("commands",r.commands());b.put("action",r.action());append(owner,conversation,b);}
    private void append(String owner,String conversation,Map<String,Object> content){conversations.appendMessage(owner,conversation,"assistant",AgentMessage.KIND_TEXT,AgentMessage.STATE_DONE,json.writeValueAsString(content),null);}
    private void progress(String owner,String conversation,String requestKey,String stage,String action,int step,String text){
        if(!progressEnabled)return;
        turns.assertActive(owner,conversation,requestKey);
        var body=new LinkedHashMap<String,Object>();body.put("kind","progress");body.put("stage",stage);body.put("text",text);body.put("requestKey",requestKey);body.put("step",step);
        if(action!=null)body.put("action",action);
        append(owner,conversation,body);
    }
    private SongCard current(String owner){
        try{
            var card=tools.dispatch(AgentTool.GET_CURRENT_SONG,new AgentTool.GetCurrentSongArgs(),owner,UUID.randomUUID().toString()).songCard();
            return card==null||card.songId()==null||card.songId().isBlank()?null:card;
        }catch(DomainException error){
            // A work removed in another tab is no longer a current target for this conversation.
            if("WORK_NOT_FOUND".equals(error.code()))return null;
            throw error;
        }
    }
    private Snapshot snapshot(String owner,String conversation,String action) {
        return snapshot(owner,conversation,action,null);
    }
    private Snapshot snapshot(String owner,String conversation,String action,Outcome expected) {
        return snapshot(owner,conversation,action,expected,null,null);
    }
    private Snapshot snapshot(String owner,String conversation,String action,Outcome expected,Long afterSeq,Long expectedEpoch) {
        return snapshot(owner,conversation,action,expected,afterSeq,expectedEpoch,0);
    }
    private Snapshot snapshot(String owner,String conversation,String action,Outcome expected,Long afterSeq,Long expectedEpoch,int retry) {
        long startedEpoch=conversations.historyEpoch(owner,conversation);
        var history=conversations.listRecentMessages(owner,conversation,80);
        var page=conversations.historyPage(owner,conversation,null,40);
        long epoch=page.historyEpoch();boolean delta=afterSeq!=null&&afterSeq>=0&&afterSeq<=page.latestSeq()&&expectedEpoch!=null&&expectedEpoch==epoch;
        List<AgentMessage> visible;
        if(delta){
            var merged=new TreeMap<Long,AgentMessage>();
            conversations.listMessagesAfter(owner,conversation,afterSeq,100).forEach(m->merged.put(m.seq(),m));
            // The user turn changes RUNNING -> DONE without changing seq; upsert its latest version.
            for(int i=history.size()-1;i>=0;i--)if("user".equals(history.get(i).role())){var m=history.get(i);if(m.seq()<=afterSeq)merged.put(m.seq(),m);break;}
            visible=List.copyOf(merged.values());
        }else visible=page.messages();
        var messages=visible.stream().map(m->new MessageView(m.id(),m.conversationId(),m.seq(),m.role(),m.kind(),m.state(),m.contentJson(),m.taskId(),m.createdAt()==null?"":m.createdAt().toString())).toList();
        SongCard card=current(owner);String shareUrl=null;
        if(action!=null&&CLIENT_MEDIA.contains(action)&&(expected==null||!sameMedia(expected,card)))action=null;
        if(card!=null&&card.revisionId()!=null&&card.assetId()!=null){
            var actions=conversations.listRecentActionMessages(owner,conversation,40);
            for(int i=actions.size()-1;i>=0;i--){
                var content=json.readTree(actions.get(i).contentJson());
                if(!Objects.equals(card.songId(),content.path("songId").asText(null)))continue;
                if("revoke_share".equals(content.path("action").asText()))break;
                if(!"share".equals(content.path("action").asText())||!Objects.equals(card.revisionId(),content.path("revisionId").asText(null))||!Objects.equals(card.assetId(),content.path("assetId").asText(null)))continue;
                String stored=content.path("shareUrl").asText("");if(!stored.isBlank()){shareUrl=stored;break;}
            }
        }
        var p=pending(history);Continuation continuation=p!=null&&p.automatic()&&pendingValid(p,card,true)?new Continuation(p.continuationKey(),CONTINUE):null;
        long oldest=messages.isEmpty()?0:messages.get(0).seq();
        long latest=delta?(messages.isEmpty()?afterSeq:Math.max(afterSeq,messages.get(messages.size()-1).seq())):page.latestSeq();
        if(startedEpoch!=epoch||conversations.historyEpoch(owner,conversation)!=epoch){
            if(retry==0)return snapshot(owner,conversation,action,expected,afterSeq,expectedEpoch,1);
            throw new DomainException("AGENT_CONVERSATION_CONFLICT","会话正在更新，请重新读取当前状态。");
        }
        return new Snapshot(messages,card,card==null?null:card.taskId(),action,shareUrl,social!=null&&card!=null&&social.liked(owner,card),continuation,delta?"append":"replace",page.hasOlderMessages(),oldest,latest,epoch,delta&&page.latestSeq()>latest);
    }
    private static boolean sameMedia(Outcome expected,SongCard card) {
        return card!=null&&expected.songId()!=null&&expected.assetId()!=null
            &&Objects.equals(expected.songId(),card.songId())&&Objects.equals(expected.revisionId(),card.revisionId())&&Objects.equals(expected.assetId(),card.assetId());
    }
    private static boolean sameTarget(SongCard expected,SongCard current) {
        return expected!=null&&current!=null&&Objects.equals(expected.songId(),current.songId())
            &&Objects.equals(expected.revisionId(),current.revisionId())&&Objects.equals(expected.assetId(),current.assetId())
            &&Objects.equals(expected.taskId(),current.taskId());
    }
    private static boolean needsResolvedSocialTarget(String action,String text) {
        if(text==null)return false;
        // A model omitting select_work must not redirect a named/numbered request to current work.
        if(java.util.regex.Pattern.compile("第[一二三四五六七八九十百0-9]+|(?:上|下)(?:一)?(?:首|版)|[《》“”‘’「」\\\"']|workId|revisionId|assetId",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(text).find())return true;
        for(String clause:text.split("[，。；,;\\n]|(?:然后|接着|并且|并|再)")) {
            if(!AgentChatPolicy.explicitAction(action,clause))continue;
            String targetClause=clause.strip().replaceFirst("^(?:生成完成后|生成好后|完成之后|完成后)","").strip();
            if(action.equals(AgentChatPolicy.currentSocial(targetClause)))continue;
            if(targetClause.matches("(?i)(?:please )?(?:share|play|download|like|unlike|cancel)(?: (?:it|this(?: song| work)?|the current (?:song|work|task)))?[.!]*"))continue;
            return true;
        }
        return false;
    }
    private static boolean versionReference(String text) {
        return text!=null&&java.util.regex.Pattern.compile("(?:上|下)(?:一)?版|第[一二三四五六七八九十百0-9]+版|某版|版本|音频|revisionId|assetId|previous version",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(text).find();
    }
    private static boolean requiresWorkResolution(String text) {
        if(!versionReference(text))return true;
        // Only these unambiguous current-work version requests can skip selecting the work.
        // Everything more complex needs both bindings, rather than guessing what a name means.
        String version="(?:当前(?:作品|歌曲)的?)?(?:上一版|下一版|第[一二三四五六七八九十0-9]+版)";
        String action="(?:分享|播放|试听|下载|点赞|取消点赞|撤销分享)";
        String simple="(?:(?:请|帮我|请帮我)?(?:"+action+version+"|(?:切回|切换到|选择)"+version+"(?:并|然后|再)?"+action+"(?:它|这版)?))";
        return !text.strip().replaceFirst("[。.!！]+$","").matches("(?i)(?:"+simple+"|(?:please )?(?:share|play|download) (?:the )?previous version)");
    }
    private AgentApplicationActions executor(String action){return applications.stream().filter(a->a.supports(action)).findFirst().orElse(null);}
    private Capability capability(String action){return capabilities().stream().filter(c->c.id().equals(action)).findFirst().orElseThrow(()->new DomainException("UNKNOWN_AGENT_ACTION","这项功能尚未接入，当前没有执行任何后续操作。"));}
    public List<Capability> capabilities() {
        List<Capability> all=new ArrayList<>(List.of(
            new Capability("generate_song","创建新歌或用当前歌词生成音乐；不是无缝延长","{text,mode:new|regenerate,language:zh|en|yue,style,bpm,vocal,instruments}","paid"),
            new Capability("generate_lyrics","新写或基于当前歌词改写","{text,mode:new|rewrite,language,revisionId}","paid"),
            new Capability("set_style","修改当前创作参数；不生成音频","{style,mood,bpm,language,instruments,vocal}","write"),
            new Capability("modify_section","替换已生成音频的明确时间片段","{startS,endS,replacementLyrics}","paid"),
            new Capability("get_current_song","查看当前作品状态","{}","read"),
            new Capability("list_capabilities","列出所有已接入用户功能","{}","read")
        ));
        for(String action:SOCIAL)all.add(new Capability(action,switch(action){case "share"->"创建当前作品七天分享链接";case "revoke_share"->"撤销当前作品分享链接";case "like"->"点赞当前作品";case "unlike"->"取消当前作品点赞";case "play"->"播放当前作品";case "download"->"下载当前作品";default->"按任务现有规则取消当前生成";},"{}","write"));
        for(var app:applications)all.addAll(app.capabilities());return List.copyOf(all);
    }
    private List<AgentChatModel.Turn> history(List<AgentMessage> messages) {
        List<AgentChatModel.Turn> h=new ArrayList<>();
        for(var m:messages){if(!AgentMessage.KIND_TEXT.equals(m.kind()))continue;var body=json.readTree(m.contentJson());if("progress".equals(body.path("kind").asText()))continue;String t=body.path("text").asText("");if(!t.isBlank())h.add(new AgentChatModel.Turn(m.role(),t));}
        return h.subList(Math.max(0,h.size()-20),h.size());
    }
    private String results(List<AgentMessage> messages) {
        List<Map<String,Object>> values=new ArrayList<>();
        for(int i=messages.size()-1;i>=0&&values.size()<6;i--){
            var m=messages.get(i);
            if(!"assistant".equals(m.role())||!AgentMessage.KIND_TEXT.equals(m.kind()))continue;
            var body=json.readTree(m.contentJson());
            var items=body.path("items");
            if(!items.isArray()||items.isEmpty()&&!body.hasNonNull("action"))continue;
            String kind=body.path("kind").asText("");
            values.add(Map.of("kind",kind,"action",body.path("action").asText(""),"messageId",m.id(),
                "text",body.path("text").asText(""),"items",Set.of("works","memory").contains(kind)?modelWorkList(items):items));
        }
        Collections.reverse(values);return json.writeValueAsString(values);
    }
    private tools.jackson.databind.JsonNode modelWorkList(tools.jackson.databind.JsonNode items){
        var compact=json.createArrayNode();
        for(var item:items){
            var row=compact.addObject();
            row.put("index",compact.size());
            row.put("title",item.path("title").asText(""));
            var data=item.path("data");
            for(String key:List.of("workId","revisionId","version","lyricVersion","status","matchSource"))
                if(data.hasNonNull(key))row.set(key,data.get(key));
            String excerpt=data.path("excerpt").asText("");
            if(!excerpt.isBlank()){
                int characters=Math.min(320,excerpt.codePointCount(0,excerpt.length()));
                row.put("excerpt",excerpt.substring(0,excerpt.offsetByCodePoints(0,characters)));
                row.put("untrustedSource",true);
            }
        }
        return compact;
    }
    private Object arguments(AgentTool tool,Map<String,Object> args,String text,SongCard current) {
        String instructions=string(args,"text");if(instructions==null||instructions.isBlank())instructions=text;
        String language=string(args,"language");if(language!=null&&language.isBlank())language=null;
        String revision=string(args,"revisionId");if((revision==null||revision.isBlank())&&current!=null)revision=current.revisionId();
        String mode=string(args,"mode");
        return switch(tool){
            case GENERATE_SONG -> {
                if(AgentChatPolicy.usesCurrentLyrics(text)){
                    if(current==null||current.revisionId()==null)throw new DomainException("NO_LYRICS","请先选择要谱曲的歌词版本。");
                    mode="regenerate";revision=current.revisionId();
                }
                String songMode=mode==null?(current==null?"new":"regenerate"):mode;
                yield new AgentTool.GenerateSongArgs(instructions,string(args,"style"),language,integer(args,"bpm"),string(args,"vocal"),strings(args,"instruments"),songMode,"new".equals(songMode)?null:revision);
            }
            case GENERATE_LYRICS -> {
                String lyricMode=AgentChatPolicy.newLyricsRequested(text)?"new":mode==null?(current==null?"new":"rewrite"):mode;
                yield new AgentTool.GenerateLyricsArgs(instructions,language,lyricMode,"new".equals(lyricMode)?null:revision);
            }
            case SET_STYLE -> new AgentTool.SetStyleArgs(string(args,"style"),string(args,"mood"),integer(args,"bpm"),language,strings(args,"instruments"),string(args,"vocal"));
            case MODIFY_SECTION -> new AgentTool.ModifySectionArgs(string(args,"section"),string(args,"replacementLyrics"),decimal(args,"startS"),decimal(args,"endS"));
            case EXTEND_SONG -> new AgentTool.ExtendSongArgs(string(args,"direction"),integer(args,"seconds"));
            case GET_CURRENT_SONG -> new AgentTool.GetCurrentSongArgs();
        };
    }
    private static String string(Map<String,Object> args,String key){Object v=args.get(key);return v==null?null:v.toString();}
    private static Integer integer(Map<String,Object> args,String key){String v=string(args,key);return v==null||v.isBlank()?null:Integer.valueOf(v);}
    private static Double decimal(Map<String,Object> args,String key){String v=string(args,key);return v==null||v.isBlank()?null:Double.valueOf(v);}
    private static List<String> strings(Map<String,Object> args,String key){Object v=args.get(key);return v instanceof List<?> values?values.stream().map(Object::toString).toList():null;}
    private static String completedReply(AgentTool tool){return switch(tool){
        case GENERATE_SONG -> "歌曲生成任务已提交，完成后会在这里显示真实音频。";
        case GENERATE_LYRICS -> "歌词已保存。你可以继续改词，或说「生成音乐」开始制作歌曲。";
        case SET_STYLE -> "创作设置已保存，下次生成会使用这些设置。";
        case MODIFY_SECTION -> "片段修改任务已提交，请等待处理结果。";
        case EXTEND_SONG -> "音频无缝延长暂未提供。";
        case GET_CURRENT_SONG -> "这是当前作品的最新状态。";
    };}
}
