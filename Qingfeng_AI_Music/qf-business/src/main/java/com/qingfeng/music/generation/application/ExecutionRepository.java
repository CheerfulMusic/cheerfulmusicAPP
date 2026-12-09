package com.qingfeng.music.generation.application;

import com.qingfeng.music.generation.api.GenerationApi.Task;
import com.qingfeng.music.generation.domain.GenerationStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/** 原子条件更新与租约由仓储实现；网络调用不能处于数据库事务中。 */
public interface ExecutionRepository {
    int CHECKING_GRACE_SECONDS = 180;
    enum Phase { ANY, SUBMIT, QUERY, ARCHIVE }
    record Execution(Task task, String providerTaskId, String audioUrl, int submitAttempts,
                     int archiveAttempts, int queryFailures, String leaseToken) {}
    boolean lockProvider(String provider, String token, Instant now, Instant until);
    void unlockProvider(String provider, String token);
    default Optional<Execution> claim(String provider, String token, Instant now, Instant until) {
        return claim(provider, token, now, until, Phase.ANY, 3);
    }
    /** 领取排队任务时占用在途名额。归档租约与尝试记录一同创建，结束归档时一同结算。 */
    Optional<Execution> claim(String provider, String token, Instant now, Instant until,
                              Phase phase, int maxInFlight);
    /** Binds a never-dispatched task and acquires its lease in one transaction. */
    default Optional<Execution> claimUnassigned(Set<String> eligible, String token, Instant now, Instant until) {
        return Optional.empty();
    }
    void release(String task, String token);
    boolean renew(String provider,String task,String token,Instant now,Instant until);
    boolean startSubmission(String task, String token, Instant now);
    default boolean deferUnaccepted(String task,String token,String code,Instant now,Instant next){return false;}
    /** A proven unaccepted KIE attempt may requeue with its failed account excluded; accepted or uncertain tasks stay bound. */
    default boolean fallbackUnaccepted(String task,String token,String attempt,Instant now){return false;}
    void accepted(String task, String externalId, Instant now, Instant next);
    void unknown(String task, String token, String code, Instant now);
    void running(String task, String token, int failures, String code, Instant now, Instant next);
    record QueryAttempt(String id, Instant deadline) {}
    QueryAttempt beginQuery(Execution execution, Instant now, java.time.Duration reviewAfter, int maximumAttempts);
    void holdQuery(String task,String token,String code,Instant now);
    void saving(String task, String token, String url, Instant now);
    void refreshAudioUrl(String task,String token,String url);
    void archiveFailed(String task, String token, int attempts, boolean terminal, Instant now, Instant next);
    void succeeded(String task, String token, String asset, Instant now);
    void failed(String task, String token, String code, Instant now);
    default boolean repairArchive(String work,String task,Instant now){return false;}
    boolean retryArchive(String work, String task, Instant now);
    default boolean closeChecking(String work,String task,Instant now){return false;}
    String attempt(String task, String phase, Instant now);
    void finishAttempt(String id, String outcome, String code, Instant now);
}
