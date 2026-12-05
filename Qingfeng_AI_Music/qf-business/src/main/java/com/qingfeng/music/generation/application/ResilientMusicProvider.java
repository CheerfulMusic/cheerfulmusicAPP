package com.qingfeng.music.generation.application;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.settings.MusicPromptLimits;
import java.time.*;
import java.util.logging.Logger;

/** 新建和查询分别遵守账号冷却，外部只读限流同时暂停新建。 */
public final class ResilientMusicProvider implements MusicProvider {
    private static final Logger LOG=Logger.getLogger(ResilientMusicProvider.class.getName());
    private final MusicProvider delegate;
    private final Clock clock;
    private Instant blockedUntil=Instant.EPOCH,lastFailure=Instant.EPOCH;
    private int failures;
    public ResilientMusicProvider(MusicProvider delegate,Clock clock){this.delegate=delegate;this.clock=clock;}
    private java.util.function.IntConsumer onCooldown = seconds -> {};
    public ResilientMusicProvider onCooldown(java.util.function.IntConsumer listener) {
        onCooldown=java.util.Objects.requireNonNull(listener);
        return this;
    }
    private java.util.function.BooleanSupplier sharedCooldown = () -> false;
    public ResilientMusicProvider withSharedCooldown(java.util.function.BooleanSupplier blocked, java.util.function.IntConsumer reporter) {
        sharedCooldown=java.util.Objects.requireNonNull(blocked);
        return onCooldown(reporter);
    }
    // A long instruction needs explicit operator release, never an early automatic retry.
    public static final int MANUAL_COOLDOWN = Integer.MAX_VALUE;
    public static int rateLimitSeconds(java.time.Duration advertised) {
        if(advertised==null||advertised.isNegative())return 60;
        if(advertised.compareTo(java.time.Duration.ofDays(30))>0)return MANUAL_COOLDOWN;
        return Math.max(60,(int)advertised.getSeconds()+(advertised.getNano()==0?0:1));
    }
    private java.util.function.Supplier<java.time.Duration> sharedReadCooldown=()->java.time.Duration.ZERO;
    private java.util.function.IntConsumer reportReadCooldown=ignored->{};
    private Instant readsBlockedUntil=Instant.EPOCH;
    public ResilientMusicProvider withSharedReadCooldown(java.util.function.Supplier<java.time.Duration> remaining,java.util.function.IntConsumer report) {
        sharedReadCooldown=java.util.Objects.requireNonNull(remaining);reportReadCooldown=java.util.Objects.requireNonNull(report);return this;
    }
    private MusicAccounts accounts;
    public ResilientMusicProvider withAccounts(MusicAccounts value) {
        accounts=java.util.Objects.requireNonNull(value);
        return this;
    }
    MusicAccounts accounts(){return accounts;}
    public String name(){return delegate.name();}
    public boolean isConfigured(){return delegate.isConfigured();}
    public MusicPromptLimits limits(){return delegate.limits();}
    public void validate(Request request){delegate.validate(request);}
    public Request prepare(Request request){return delegate.prepare(request);}
    public synchronized void checkAdmission(){
        if(clock.instant().isBefore(blockedUntil)||sharedCooldown.getAsBoolean())throw new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","音乐生成服务正在恢复，你的歌词和设置已保留，请稍后再试。尚未提交新的生成。");
        delegate.checkAdmission();
    }
    public Submission submit(Request request,String key){return send(()->delegate.submit(request,key));}
    public boolean supportsAudioReference(){return delegate.supportsAudioReference();}
    public Submission submitWithReference(Request request,String key,java.net.URI uploadUrl,double weight){
        return send(()->delegate.submitWithReference(request,key,uploadUrl,weight));
    }
    public Submission replace(Request request,Replacement edit,String key){return send(()->delegate.replace(request,edit,key));}
    private Submission send(java.util.function.Supplier<Submission> call){
        try{checkAdmission();}catch(DomainException e){throw new NotSubmitted("PROVIDER_COOLDOWN");}
        catch(RuntimeException unavailable){throw new NotSubmitted("PROVIDER_DISPATCH_UNAVAILABLE");}
        try{var accepted=call.get();succeeded();return accepted;}
        catch(Rejected e){failed(e.code(),e.retryAfter());throw e;}
        catch(NotSubmitted e){failed(e.code(),null);throw e;}
        catch(RuntimeException e){failed("SUBMISSION_UNKNOWN",null);throw e;}
    }
    private synchronized void succeeded(){
        // A request already in flight may succeed after a different request puts the account on cooldown.
        failures=0;
        if (!clock.instant().isBefore(blockedUntil)) blockedUntil=Instant.EPOCH;
    }
    private synchronized void failed(String code,java.time.Duration advertised){
        Instant now=clock.instant();if(lastFailure.plusSeconds(300).isBefore(now))failures=0;lastFailure=now;
        int wait=switch(code){case "PROVIDER_AUTH_FAILED","PROVIDER_BALANCE_LOW","PROVIDER_ENDPOINT_UNAVAILABLE"->600;case "PROVIDER_RATE_LIMITED"->rateLimitSeconds(advertised);case "PROVIDER_INPUT_REJECTED"->0;default->++failures>=3?60:0;};
        if(wait>0){
            Instant next = wait==MANUAL_COOLDOWN ? Instant.MAX : now.plusSeconds(wait);
            if (!next.isAfter(blockedUntil)) return;
            blockedUntil=next;
            try{onCooldown.accept(wait);}catch(RuntimeException unavailable){LOG.warning("music_account_cooldown_storage_unavailable");}
            LOG.warning("music_provider_cooldown provider="+name()+" code="+code+" seconds="+wait);}
    }
    public Result query(String id){return read(()->delegate.query(id));}
    private <T> T read(java.util.function.Supplier<T> request){
        synchronized(this) {
            var now=clock.instant();
            if(now.isBefore(readsBlockedUntil))throw new QueryRateLimited(java.time.Duration.between(now,readsBlockedUntil));
            var remaining=sharedReadCooldown.get();
            if(!remaining.isZero()&&!remaining.isNegative())throw new QueryRateLimited(remaining);
        }
        try {return request.get();}
        catch(QueryRateLimited limited) {
            int wait=rateLimitSeconds(limited.retryAfter());
            synchronized(this) {
                var until=wait==MANUAL_COOLDOWN?Instant.MAX:clock.instant().plusSeconds(wait);
                if(until.isAfter(readsBlockedUntil)) {
                    readsBlockedUntil=until;
                    try {reportReadCooldown.accept(wait);} catch(RuntimeException unavailable) {LOG.warning("music_query_cooldown_storage_unavailable");}
                }
                failed("PROVIDER_RATE_LIMITED",limited.retryAfter());
            }
            throw limited;
        }
    }
    public boolean supportsSectionEditing(){return delegate.supportsSectionEditing();}
    public AudioInfo sourceInfo(String id,String url){return read(()->delegate.sourceInfo(id,url));}
}
