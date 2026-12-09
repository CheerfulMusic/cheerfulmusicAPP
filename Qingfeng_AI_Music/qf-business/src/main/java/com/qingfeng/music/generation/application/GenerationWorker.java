package com.qingfeng.music.generation.application;

import com.qingfeng.music.generation.application.port.*;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.media.application.MediaRepository;
import java.io.*;
import java.time.*;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** 持久化每一步后再调用外部服务。中断的提交转待核对，只有查询和归档可自动重试。 */
public final class GenerationWorker implements AutoCloseable {
    private static final java.util.logging.Logger LOG=java.util.logging.Logger.getLogger(GenerationWorker.class.getName());
    private static final int MAX_SUBMISSION_ATTEMPTS = 3;
    private static final int MAX_AUTOMATIC_QUERIES = 180;
    private final ExecutionRepository repository;
    private final MusicAccounts accounts;
    private final java.util.concurrent.atomic.AtomicIntegerArray cursors =
        new java.util.concurrent.atomic.AtomicIntegerArray(2 * ExecutionRepository.Phase.values().length);
    private final AtomicInteger dispatchTurns = new AtomicInteger();
    private final ScheduledThreadPoolExecutor heartbeats = new ScheduledThreadPoolExecutor(4, runnable -> {
        var thread = new Thread(runnable,"generation-lease-heartbeat");
        thread.setDaemon(true);
        return thread;
    });
    private final AudioDownloader downloader;
    private final GeneratedAudioArchive archive;
    private final Clock clock;
    private final Duration lease;
    private final int maxArchiveAttempts;
    private SectionEditRepository edits;
    private AudioReferenceClips references=AudioReferenceClips.NONE;
    public GenerationWorker withAudioReferences(AudioReferenceClips clips){references=java.util.Objects.requireNonNull(clips);return this;}
    private AudioCandidates candidates;
    private ArchiveReadAhead archiveReadAhead;
    public GenerationWorker withArchiveReadAhead(ArchiveReadAhead value) { archiveReadAhead=value; return this; }
    private Duration pollInterval=Duration.ofSeconds(10);
    public GenerationWorker withPollingInterval(Duration interval) {
        if(interval.compareTo(Duration.ofSeconds(1))<0 || interval.compareTo(Duration.ofMinutes(5))>0)
            throw new IllegalArgumentException("音乐查询间隔须在1至300秒之间");
        pollInterval=interval;
        return this;
    }
    private Duration queryReviewAfter=Duration.ofMinutes(30);
    private int maxQueryFailures=6;
    private int maxInFlight=3;
    private int aceMaxInFlight = -1;
    /** 0 仅暂停新提交，已受理任务仍可查询和归档。 */
    public GenerationWorker withConcurrencyLimit(int value){if(value<0)throw new IllegalArgumentException("音乐在途并发上限不能为负数");maxInFlight=value;return this;}
    /** -1 uses the existing split. Zero pauses new ACE submissions. */
    public GenerationWorker withAceConcurrencyLimit(int value) {
        if (value < -1) throw new IllegalArgumentException("ACE 在途并发上限须为 -1 或非负整数");
        aceMaxInFlight = value;
        return this;
    }

    public GenerationWorker withRecoveryPolicy(Duration reviewAfter,int failures){if(reviewAfter.isNegative()||reviewAfter.isZero()||failures<1)throw new IllegalArgumentException("恢复策略无效");queryReviewAfter=reviewAfter;maxQueryFailures=failures;return this;}
    public GenerationWorker withCandidates(AudioCandidates value){candidates=value;return this;}
    private com.qingfeng.music.settings.MusicSettings settings;
    public GenerationWorker withSettings(com.qingfeng.music.settings.MusicSettings value){settings=value;return this;}
    public GenerationWorker withSectionEdits(SectionEditRepository edits){this.edits=edits;return this;}

    public GenerationWorker(ExecutionRepository repository, MusicProvider provider,
                            AudioDownloader downloader, GeneratedAudioArchive archive,
                            Clock clock, Duration lease, int maxArchiveAttempts) {
        this.repository=repository; this.downloader=downloader;
        this.archive=archive; this.clock=clock; this.lease=lease; this.maxArchiveAttempts=maxArchiveAttempts;
        this.accounts=MusicAccounts.of(provider);
        heartbeats.setRemoveOnCancelPolicy(true);
        heartbeats.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    private Instant now() { return clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS); }
    public boolean runOnce() {
        return runOnce(ExecutionRepository.Phase.ANY);
    }
    public boolean runOnce(ExecutionRepository.Phase phase) {
        return runPhase(phase,false);
    }
    public boolean runVocalAdjustment(ExecutionRepository.Phase phase){
        return runPhase(phase,true);
    }

    private boolean runPhase(ExecutionRepository.Phase phase, boolean vocal) {
        var routes = accounts.queues().stream()
            .filter(queue -> !vocal || !MusicAccounts.ACE.equals(queue))
            .filter(queue -> accounts.provider(queue).isConfigured()).toList();
        if (routes.isEmpty()) return false;
        boolean submitting = phase==ExecutionRepository.Phase.SUBMIT || phase==ExecutionRepository.Phase.ANY;
        var cooling = submitting ? accounts.coolingQueues() : Set.<String>of();
        var firstDispatch = accounts.firstDispatch();
        boolean claimUnassigned = !vocal && submitting && maxInFlight > 0 && firstDispatch != null;
        int lane = phase.ordinal() + (vocal ? ExecutionRepository.Phase.values().length : 0);
        boolean pendingFirst = claimUnassigned && (dispatchTurns.getAndIncrement() & 1) == 0;
        if (pendingFirst && runUnassigned(cooling)) return true;
        int start = Math.floorMod(cursors.getAndIncrement(lane), routes.size());
        for (int offset=0; offset<routes.size(); offset++) {
            int index = (start + offset) % routes.size();
            String musicQueue = routes.get(index);
            if (phase==ExecutionRepository.Phase.SUBMIT && cooling.contains(musicQueue)) continue;
            String queue = vocal ? MusicAccounts.vocalQueue(musicQueue) : musicQueue;
            int limit = maxInFlight / routes.size() + (index < maxInFlight % routes.size() ? 1 : 0);
            if (maxInFlight > 0 && firstDispatch != null) {
                limit = firstDispatch.limitFor(queue,limit);
            } else if (maxInFlight > 0 && aceMaxInFlight >= 0 && MusicAccounts.ACE.equals(queue)) {
                limit = aceMaxInFlight;
            }
            if (cooling.contains(musicQueue)) limit=0;
            var now = now();
            if (runClaimed(repository.claim(queue,UUID.randomUUID().toString(),now,now.plus(lease),phase,limit),musicQueue))
                return true;
        }
        return claimUnassigned && !pendingFirst && runUnassigned(cooling);
    }

    private boolean runUnassigned(Set<String> cooling) {
        var eligible = accounts.eligibleForFirstDispatch(cooling);
        var now = now();
        return runClaimed(repository.claimUnassigned(eligible,UUID.randomUUID().toString(),now,now.plus(lease)),null);
    }

    private boolean runClaimed(Optional<ExecutionRepository.Execution> found,String previousAccount) {
        if (found.isEmpty()) return false;
        var execution = found.get();
        String taskId = execution.task().id();
        String queue = execution.task().provider();
        String token = execution.leaseToken();
        ScheduledFuture<?> heartbeat = null;
        try {
            var bound = accounts.provider(previousAccount == null ? queue : previousAccount);
            heartbeat = heartbeats.scheduleAtFixedRate(() -> {
                var now = now();
                try {
                    repository.renew(queue,taskId,token,now,now.plus(lease));
                } catch (RuntimeException ignored) {
                    // 下次状态更新仍须通过原租约令牌校验。
                }
            },20,20,TimeUnit.SECONDS);
            switch(execution.task().status()) {
                case QUEUED -> submit(execution,bound);
                case SUBMITTING -> repository.unknown(taskId,token,"WORKER_INTERRUPTED",now());
                case RUNNING, SUBMISSION_UNKNOWN -> query(execution,bound);
                case SAVING -> save(execution,bound);
                default -> { }
            }
            return true;
        } finally {
            if(heartbeat!=null)heartbeat.cancel(false);
            repository.release(taskId,token);
        }
    }

    @Override public void close() {
        heartbeats.shutdownNow();
        if (archiveReadAhead != null) archiveReadAhead.close();
    }

    private void submit(ExecutionRepository.Execution execution,MusicProvider bound) {
        var task=execution.task(); String token=execution.leaseToken();
        // A deferred task holds a fresh queue lease. Only confirmed unaccepted attempts can return here.
        if (task.errorCode() != null && execution.submitAttempts() >= MAX_SUBMISSION_ATTEMPTS) {
            repository.failed(task.id(), token, task.errorCode(), now());
            return;
        }
        String attempt=repository.attempt(task.id(),"PREPARE",now());
        boolean invoking=false;boolean canReroute=false;String externalId=null;
        try {
            var direction=settings==null?null:settings.frozen(task.workId(),task.id()).orElse(null);
            var request=direction==null||direction.style()==null?new MusicProvider.Request(task.title(),task.lyrics(),task.style(),task.vocalGender()):new MusicProvider.Request(task.title(),task.lyrics(),direction.style(),task.vocalGender(),direction.negativeTags(),true);
            var edit=edits==null?java.util.Optional.<SectionEditRepository.Edit>empty():edits.edit(task.id());
            var adjustment=direction==null?null:direction.vocalAdjustment();
            if(!java.util.Objects.equals(MusicAccounts.musicQueue(task.provider()),task.provider())&&(edit.isEmpty()||adjustment==null)){
                throw new IllegalStateException("调整唱法任务缺少片段或唱法快照");
            }
            bound.validate(request);
            var clip=references.frozen(task.id()).orElse(null);
            var referenceUrl=clip==null?null:references.sign(clip);
            var dispatch=accounts.firstDispatch();
            canReroute=clip==null && edit.isEmpty() && adjustment==null
                && MusicAccounts.isSuno(task.provider())
                && java.util.Objects.equals(MusicAccounts.musicQueue(task.provider()),task.provider())
                && dispatch!=null && dispatch.aceLimit()>0;
            repository.finishAttempt(attempt,"COMPLETED",null,now());
            if (!repository.startSubmission(task.id(),token,now())) return;
            attempt=repository.attempt(task.id(),"SUBMIT",now());
            invoking=true;
            var accepted=edit.isPresent()?bound.replace(request,edit.get().replacement(adjustment),task.id())
                : clip==null?bound.submit(request,task.id()):bound.submitWithReference(request,task.id(),referenceUrl,clip.weight());
            if (accepted==null || accepted.providerTaskId()==null || accepted.providerTaskId().isBlank()
                || accepted.providerTaskId().length()>255) throw new IllegalStateException("缺少供应商任务标识");
            externalId=accepted.providerTaskId();
            // 已知成功的迟到响应也可恢复待核对任务；不能因此再次提交。
            repository.accepted(task.id(),accepted.providerTaskId(),now(),now().plus(pollInterval));
            repository.finishAttempt(attempt,"ACCEPTED",null,now());
        } catch (MusicProvider.Rejected rejected) {
            repository.finishAttempt(attempt,"REJECTED",rejected.code(),now());
            boolean available=Set.of("PROVIDER_AUTH_FAILED","PROVIDER_BALANCE_LOW",
                "PROVIDER_ENDPOINT_UNAVAILABLE","PROVIDER_RATE_LIMITED").contains(rejected.code());
            if (!invoking || !canReroute || !available
                    || !repository.fallbackUnaccepted(task.id(),token,attempt,now()))
                finishUnaccepted(task.id(),token,rejected.code(),rejected.retryAfter());
            log(task.id(),"SUBMIT",rejected.code(),rejected);
        } catch (MusicProvider.NotSubmitted notSent) {
            repository.finishAttempt(attempt,"NOT_SENT",notSent.code(),now());
            boolean fallback=invoking && canReroute
                && Set.of("PROVIDER_CONNECT_FAILED","PROVIDER_COOLDOWN").contains(notSent.code());
            if(!fallback || !repository.fallbackUnaccepted(task.id(),token,attempt,now()))
                finishUnaccepted(task.id(),token,notSent.code(),null);
            log(task.id(),"SUBMIT",notSent.code(),notSent);
        } catch (RuntimeException unknown) {
            if(!invoking){
                repository.failed(task.id(),token,"LOCAL_PREPARATION_FAILED",now());
                repository.finishAttempt(attempt,"NOT_SENT","LOCAL_PREPARATION_FAILED",now());
                log(task.id(),"PREPARE","LOCAL_PREPARATION_FAILED",unknown);
            }else if(externalId!=null){
                // 只补写已取得的任务编号，绝不重新调用生成；日志不包含歌词、密钥或供应商响应。
                LOG.warning("music_acceptance_persist_retry task="+task.id()+" external="+externalId);
                repository.accepted(task.id(),externalId,now(),now().plus(pollInterval));
                repository.finishAttempt(attempt,"ACCEPTED",null,now());
            }else{
                repository.unknown(task.id(),token,"SUBMISSION_UNKNOWN",now());
                repository.finishAttempt(attempt,"UNKNOWN","SUBMISSION_UNKNOWN",now());
                log(task.id(),"SUBMIT","SUBMISSION_UNKNOWN",unknown);
            }
        }
    }

    private void finishUnaccepted(String task,String token,String code,Duration advertised) {
        int delay=switch(code) {
            case "PROVIDER_AUTH_FAILED","PROVIDER_BALANCE_LOW","PROVIDER_ENDPOINT_UNAVAILABLE" -> 600;
            case "PROVIDER_RATE_LIMITED" -> ResilientMusicProvider.rateLimitSeconds(advertised);
            case "PROVIDER_COOLDOWN" -> 60;
            case "PROVIDER_DISPATCH_UNAVAILABLE","PROVIDER_CONNECT_FAILED" -> 15;
            default -> 0;
        };
        Instant now=now();
        if (accounts.pooled() && delay>0 && delay!=ResilientMusicProvider.MANUAL_COOLDOWN) {
            // A lost lease may already have moved the operation to UNKNOWN. Leave its settlement to the owner.
            repository.deferUnaccepted(task,token,code,now,now.plusSeconds(delay));
            return;
        }
        repository.failed(task,token,code,now);
    }

    private void query(ExecutionRepository.Execution execution,MusicProvider bound) {
        var task=execution.task(); String token=execution.leaseToken();
        if (execution.providerTaskId()==null) { repository.unknown(task.id(),token,"MISSING_PROVIDER_TASK",now()); return; }
        boolean manual="MANUAL_QUERY_REQUESTED".equals(task.errorCode());
        var lookup=repository.beginQuery(execution,now(),queryReviewAfter,MAX_AUTOMATIC_QUERIES);
        if(lookup==null)return;
        String attempt=lookup.id();
        Instant deadline=lookup.deadline();
        try {
            var result=bound.query(execution.providerTaskId());
            if (result==null || !execution.providerTaskId().equals(result.providerTaskId())) throw new IllegalStateException("供应商查询响应不匹配");
            if (result.status()==GenerationStatus.FAILED) repository.failed(task.id(),token,"PROVIDER_FAILED",now());
            else if (result.status()==GenerationStatus.SAVING || result.status()==GenerationStatus.SUCCEEDED) {
                if (result.temporaryAudioUrl()==null || result.temporaryAudioUrl().length()>4096) throw new IllegalStateException("缺少音频地址");
                if(edits!=null&&result.audioInfo()!=null)edits.recordAudio(task.id(),result.audioInfo());
                if(candidates!=null&&(edits==null||edits.edit(task.id()).isEmpty()))candidates.remember(task.id(),result.candidates());
                repository.saving(task.id(),token,result.temporaryAudioUrl(),now());
            } else if(manual||!now().isBefore(deadline))repository.holdQuery(task.id(),token,"PROVIDER_DELAYED",now());
            else repository.running(task.id(),token,0,null,now(),now().plus(pollInterval));
            repository.finishAttempt(attempt,"COMPLETED",null,now());
        } catch (RuntimeException error) {
            int failures=execution.queryFailures()+1;
            long delay=Math.min(300,10L<<Math.min(5,failures));
            if(error instanceof MusicProvider.QueryRateLimited limited)delay=Math.max(delay,ResilientMusicProvider.rateLimitSeconds(limited.retryAfter()));
            boolean review=manual||failures>=maxQueryFailures||!now().plusSeconds(delay).isBefore(deadline);
            if(review)repository.holdQuery(task.id(),token,"QUERY_REVIEW_REQUIRED",now());
            else repository.running(task.id(),token,failures,"QUERY_RETRY",now(),now().plusSeconds(delay));
            repository.finishAttempt(attempt,"RETRY",review?"QUERY_REVIEW_REQUIRED":"QUERY_RETRY",now());
            log(task.id(),"QUERY",review?"QUERY_REVIEW_REQUIRED":"QUERY_RETRY",error);
        }
    }

    private void save(ExecutionRepository.Execution execution,MusicProvider bound) {
        var task=execution.task(); String token=execution.leaseToken();
        String candidate="primary";
        boolean retry = execution.archiveAttempts() > 0;
        var prefetched = new AtomicReference<ArchiveReadAhead.Pending>();
        try {
            String asset=null;
            var tracks=candidates==null?java.util.List.<AudioCandidates.Candidate>of():candidates.get(task.id());
            if(tracks.isEmpty()){
                asset=archive.existingCandidate(task.id(),candidate).orElse(null);
                if(asset==null)try(var input=download(task.id(),candidate,execution.audioUrl(),retry)){
                    asset=archive.store(task.id(),task.workId(),input);
                }
            }else for(int index=0; index<tracks.size(); index++){
                var track=tracks.get(index);
                candidate=track.key();
                String saved=archive.existingCandidate(task.id(),candidate).orElse(null);
                if(saved==null){
                    ArchiveReadAhead.Source source=() -> download(task.id(),track.key(),track.audio().audioUrl(),retry);
                    if (index==0 && candidate.equals("primary") && tracks.size()>1 && archiveReadAhead!=null
                            && execution.archiveAttempts()==0) {
                        var next=tracks.get(1);
                        source=() -> download(task.id(),track.key(),track.audio().audioUrl(),false, () ->
                            prefetched.set(archiveReadAhead.tryStart(() -> download(task.id(),next.key(),next.audio().audioUrl(),false))));
                    }
                    var pending=prefetched.get();
                    try(var input=index==1 && pending!=null ? pending.open(source) : source.open()){
                        saved=archive.storeCandidate(task.id(),task.workId(),candidate,track.audio(),input);
                    }
                }
                if(candidate.equals("primary"))asset=saved;
            }
            if(asset==null)throw new IllegalStateException("主候选音频未保存");
            repository.succeeded(task.id(),token,asset,now());
        } catch (Exception error) {
            var downloadFailure=findCause(error,AudioDownloader.DownloadFailure.class);
            var uploadFailure=findCause(error,MediaFileStore.UploadFailure.class);
            boolean refresh=downloadFailure!=null&&(downloadFailure.problem()==AudioDownloader.Problem.LINK_EXPIRED
                ||downloadFailure.problem()==AudioDownloader.Problem.URL_NOT_REGISTERED);
            if(refresh&&execution.providerTaskId()!=null)refreshArchiveLinks(execution,bound);
            int attempts=execution.archiveAttempts()+1;
            repository.archiveFailed(task.id(),token,attempts,attempts>=maxArchiveAttempts,now(),now().plusSeconds(Math.min(300,15L<<Math.min(4,attempts))));
            String reason=downloadFailure!=null?"DOWNLOAD_"+downloadFailure.problem()
                :uploadFailure!=null?"OSS_UPLOAD"
                :error instanceof MediaRepository.RegistrationFailure?"REGISTER"
                :error instanceof DomainException domain?domain.code()
                :"ARCHIVE_INTERNAL";
            LOG.warning("music_task task="+task.id()+" phase=ARCHIVE code=AUDIO_ARCHIVE_FAILED exception="
                +error.getClass().getSimpleName()+" candidate="+candidate+" reason="+reason
                +" causes="+AudioDownloadRecovery.causeClasses(error));
        } finally {
            var pending=prefetched.get();
            if (pending!=null) pending.close();
        }
    }
    private void refreshArchiveLinks(ExecutionRepository.Execution execution,MusicProvider bound){
        try{
            var latest=bound.query(execution.providerTaskId());
            if(latest==null||!execution.providerTaskId().equals(latest.providerTaskId())
                ||latest.temporaryAudioUrl()==null||latest.temporaryAudioUrl().isBlank()||latest.temporaryAudioUrl().length()>4096
                ||(latest.status()!=GenerationStatus.SAVING&&latest.status()!=GenerationStatus.SUCCEEDED))return;
            String task=execution.task().id();
            if(edits!=null&&latest.audioInfo()!=null)edits.recordAudio(task,latest.audioInfo());
            if(candidates!=null&&!candidates.get(task).isEmpty())candidates.remember(task,latest.candidates());
            repository.refreshAudioUrl(task,execution.leaseToken(),latest.temporaryAudioUrl());
        }catch(RuntimeException error){
            log(execution.task().id(),"ARCHIVE_URL","ARCHIVE_URL_REFRESH_FAILED",error);
        }
    }
    private static <T extends Throwable> T findCause(Throwable error,Class<T> type){
        for(Throwable cause=error;cause!=null;cause=cause.getCause()){
            if(type.isInstance(cause))return type.cast(cause);
        }
        return null;
    }
    private InputStream download(String task,String candidate,String url,boolean retry)throws IOException{
        return download(task,candidate,url,retry,null);
    }

    private InputStream download(String task,String candidate,String url,boolean retry,Runnable onComplete)throws IOException{
        long started=System.nanoTime();
        InputStream input;
        try{
            input=AudioDownloadRecovery.open(()->{
                downloader.restoreApproval(task,candidate,url);
                return retry ? downloader.openForRetry(url) : downloader.open(url);
            },(attempt,delay,failure)->LOG.warning("music_download_retry task="+task+" candidate="+candidate
                    +" stage=OPEN_OR_FIRST_BYTE host="+downloadHost(url)+" attempt="+attempt+" delayMs="+delay
                    +" causes="+AudioDownloadRecovery.causeClasses(failure)));
        }
        catch(IOException|RuntimeException failure){
            logDownloadFailure(task,candidate,url,"OPEN_OR_FIRST_BYTE",failure);
            logDownload(task,candidate,System.nanoTime()-started);throw failure;
        }
        return new FilterInputStream(input){
            private long nanos=System.nanoTime()-started;
            private boolean closed;
            private boolean eof;
            @Override public int read()throws IOException{
                long readStarted=System.nanoTime();
                int result;
                try{result=super.read();}
                catch(IOException failure){logDownloadFailure(task,candidate,url,"READ_BODY",failure);throw failure;}
                finally{nanos+=System.nanoTime()-readStarted;}
                return readResult(result);
            }
            @Override public int read(byte[] bytes,int offset,int length)throws IOException{
                long readStarted=System.nanoTime();
                int result;
                try{result=super.read(bytes,offset,length);}
                catch(IOException failure){logDownloadFailure(task,candidate,url,"READ_BODY",failure);throw failure;}
                finally{nanos+=System.nanoTime()-readStarted;}
                return readResult(result);
            }
            private int readResult(int result){
                if(result==-1 && !eof){
                    eof=true;
                    if(onComplete!=null)onComplete.run();
                }
                return result;
            }
            @Override public void close()throws IOException{
                if(closed)return;
                closed=true;
                try{super.close();}
                finally{logDownload(task,candidate,nanos);}
            }
        };
    }
    private void logDownload(String task,String candidate,long nanos){
        LOG.info("music_archive_step task="+task+" candidate="+candidate+" stage=DOWNLOAD elapsedMs="+TimeUnit.NANOSECONDS.toMillis(nanos));
    }
    private static String downloadHost(String url){
        try{var host=java.net.URI.create(url).getHost();return host==null?"invalid":host;}
        catch(RuntimeException invalid){return "invalid";}
    }
    private static void logDownloadFailure(String task,String candidate,String url,String stage,Throwable failure){
        LOG.warning("music_download_failed task="+task+" candidate="+candidate+" stage="+stage
                +" host="+downloadHost(url)+" causes="+AudioDownloadRecovery.causeClasses(failure));
    }
    private void log(String task,String phase,String code,Throwable error){LOG.warning("music_task task="+task+" phase="+phase+" code="+code+" exception="+error.getClass().getSimpleName());}
}
