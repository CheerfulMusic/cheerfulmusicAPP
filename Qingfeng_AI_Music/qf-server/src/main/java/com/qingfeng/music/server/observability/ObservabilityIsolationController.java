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
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="qingfeng.observability.enabled",havingValue="true")
@RequestMapping("/api/app/observability-isolation")
public class ObservabilityIsolationController {
    private final JdbcTemplate jdbc;private final DiagnosticAuthorizations grants;private final TransactionTemplate tx;private final StandardQuickObservation tasks;
    private final int port;private final java.net.http.HttpClient client=java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(1)).build();
    public ObservabilityIsolationController(JdbcTemplate jdbc,DiagnosticAuthorizations grants,PlatformTransactionManager manager,StandardQuickObservation tasks,Environment env){
        if(!env.getRequiredProperty("spring.datasource.url").contains("/qf_observability_isolation?"))throw new IllegalStateException("Probe profile requires its dedicated isolation database");
        this.jdbc=jdbc;this.grants=grants;this.tx=new TransactionTemplate(manager);this.tasks=tasks;
        this.port=env.getRequiredProperty("server.port",Integer.class);if(port!=18081&&port!=18082)throw new IllegalStateException("Isolation probe port required");
        jdbc.execute("CREATE TABLE IF NOT EXISTS diagnostic_probe_task(id VARCHAR(36) PRIMARY KEY,creator_id VARCHAR(36) NOT NULL,status VARCHAR(16) NOT NULL)");
    }
    @GetMapping("/sql") public Map<String,Object> sql(@RequestParam(defaultValue="probe") String marker,@RequestParam(defaultValue="false") boolean fail,@RequestParam(defaultValue="1") int count){
        if(count<1||count>256)throw new IllegalArgumentException("Probe query limit exceeded");
        try(var stage=DiagnosticScope.stage("probe.service");var label=Baggage.current().toBuilder().put("qf.sql.id","probe.selectOne").build().makeCurrent()){
            for(int i=0;i<count;i++)jdbc.queryForObject("SELECT ?",String.class,marker.length()>256?marker.substring(0,256):marker);
            if(fail)throw new IllegalStateException(marker);
            return Map.of("value",jdbc.queryForObject("SELECT 1",Integer.class));
        }
    }
    @GetMapping("/external") public Map<String,Object> external(@RequestParam(defaultValue="probe")String marker)throws Exception{
        try(var stage=DiagnosticScope.stage("probe.provider")){
            var uri=java.net.URI.create("http://127.0.0.1:"+port+"/actuator/health?private="+java.net.URLEncoder.encode(marker,java.nio.charset.StandardCharsets.UTF_8));
            var response=client.send(java.net.http.HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(2)).header("Authorization","Bearer "+marker.replaceAll("[^A-Za-z0-9_-]","")).GET().build(),java.net.http.HttpResponse.BodyHandlers.discarding());
            return Map.of("status",response.statusCode());
        }
    }
    @GetMapping("/async") public org.springframework.web.context.request.async.DeferredResult<Map<String,Object>> async(@RequestParam(defaultValue="false")boolean fail){
        var result=new org.springframework.web.context.request.async.DeferredResult<Map<String,Object>>(5000L);
        java.util.concurrent.CompletableFuture.runAsync(()->{
            try(var stage=DiagnosticScope.stage("probe.async")){
                try{Thread.sleep(25);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                jdbc.queryForObject("SELECT ?",String.class,"async-probe");
                if(fail){stage.failed();result.setErrorResult(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));}
                else result.setResult(Map.of("status","complete"));
            }catch(RuntimeException failure){result.setErrorResult(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR));}
        });
        return result;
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
