package com.qingfeng.music.server.observability;

import jakarta.annotation.*;
import java.util.concurrent.*;

/** Repeats revoked-subject deletion so late buffered exports cannot regain visibility. */
public final class DiagnosticRetention {
    private final DiagnosticAuthorizations grants;private final ObservationSearch search;private ScheduledExecutorService worker;
    public DiagnosticRetention(DiagnosticAuthorizations grants,ObservationSearch search){this.grants=grants;this.search=search;}
    @PostConstruct void start(){worker=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"diagnostic-cleanup");t.setDaemon(true);return t;});worker.scheduleWithFixedDelay(()->{try{sweep();}catch(RuntimeException e){System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,"Diagnostic cleanup could not be confirmed");}},5,60,TimeUnit.SECONDS);}
    @PreDestroy void stop(){if(worker!=null)worker.shutdownNow();}
    public void sweep(){
        var jdbc=grants.jdbc();jdbc.update("UPDATE diagnostic_authorization SET revoked_at=CURRENT_TIMESTAMP(6),purge_after=TIMESTAMPADD(HOUR,25,CURRENT_TIMESTAMP(6)) WHERE revoked_at IS NULL AND expires_at<=CURRENT_TIMESTAMP(6)");
        var subjects=jdbc.queryForList("SELECT subject_id FROM diagnostic_authorization WHERE revoked_at IS NOT NULL ORDER BY COALESCE(purged_at,revoked_at) LIMIT 100",String.class);
        for(String subject:subjects){search.deleteSubject(subject);jdbc.update("UPDATE diagnostic_authorization SET purged_at=CURRENT_TIMESTAMP(6) WHERE subject_id=? AND revoked_at IS NOT NULL",subject);}
        search.expire();jdbc.update("DELETE FROM diagnostic_task_context WHERE expires_at<CURRENT_TIMESTAMP(6)");
        jdbc.update("DELETE FROM diagnostic_authorization WHERE revoked_at<TIMESTAMPADD(DAY,-30,CURRENT_TIMESTAMP(6)) AND purged_at IS NOT NULL");
    }
}
