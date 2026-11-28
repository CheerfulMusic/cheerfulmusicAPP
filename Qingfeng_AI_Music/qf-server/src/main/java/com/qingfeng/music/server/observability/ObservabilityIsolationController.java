package com.qingfeng.music.server.observability;

import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.creation.QuickCreationRepository;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.*;
import io.opentelemetry.api.baggage.Baggage;

/** Synthetic probes exist only in a profile that verifies the isolated database name on startup. */
@RestController @Profile("observability-isolation")
@RequestMapping("/api/app/observability-isolation")
public class ObservabilityIsolationController {
    private final JdbcTemplate jdbc;private final DiagnosticAuthorizations grants;private final TransactionTemplate tx;private final StandardQuickObservation tasks;
    public ObservabilityIsolationController(JdbcTemplate jdbc,DiagnosticAuthorizations grants,PlatformTransactionManager manager,StandardQuickObservation tasks,Environment env){
        if(!env.getRequiredProperty("spring.datasource.url").contains("/qf_observability_isolation?"))throw new IllegalStateException("Probe profile requires its dedicated isolation database");
        this.jdbc=jdbc;this.grants=grants;this.tx=new TransactionTemplate(manager);this.tasks=tasks;
        jdbc.execute("CREATE TABLE IF NOT EXISTS diagnostic_probe_task(id VARCHAR(36) PRIMARY KEY,creator_id VARCHAR(36) NOT NULL,status VARCHAR(16) NOT NULL)");
    }
    @GetMapping("/sql") public Map<String,Object> sql(@RequestParam(defaultValue="probe") String marker,@RequestParam(defaultValue="false") boolean fail){
        try(var stage=DiagnosticScope.stage("probe.service");var label=Baggage.current().toBuilder().put("qf.sql.id","probe.selectOne").build().makeCurrent()){
            jdbc.queryForObject("SELECT ?",String.class,marker.length()>256?marker.substring(0,256):marker);
            if(fail)throw new IllegalStateException(marker);
            return Map.of("value",jdbc.queryForObject("SELECT 1",Integer.class));
        }
    }
    @PostMapping("/tasks") public Map<String,Object> create(@AuthenticationPrincipal CreatorPrincipal owner){
        String id=UUID.randomUUID().toString();tx.executeWithoutResult(s->{jdbc.update("INSERT INTO diagnostic_probe_task VALUES (?,?,'QUEUED')",id,owner.id());grants.saveTask(id);});return Map.of("id",id);
    }
    @PostMapping("/tasks/{id}/run") public Map<String,Object> run(@PathVariable String id,@AuthenticationPrincipal CreatorPrincipal owner)throws Exception{
        if(jdbc.queryForObject("SELECT COUNT(*) FROM diagnostic_probe_task WHERE id=? AND creator_id=?",Long.class,id,owner.id())!=1)throw new IllegalArgumentException("Unknown task");
        var entry=new QuickCreationRepository.Entry(id,owner.id(),"probe",0,"probe","en","QUEUED","probe","probe",null,null,null,null,java.time.Instant.now());
        try(var scope=tasks.begin(entry);var stage=DiagnosticScope.stage("probe.worker");var label=Baggage.current().toBuilder().put("qf.sql.id","probe.complete").build().makeCurrent()){
            jdbc.update("UPDATE diagnostic_probe_task SET status='SUCCEEDED' WHERE id=?",id);
        }
        return Map.of("status","SUCCEEDED");
    }
}
