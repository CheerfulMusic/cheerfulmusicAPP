package com.qingfeng.music.server.web.app;

import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.tracing.TraceStore;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

/** Dedicated, fail-closed access to sensitive diagnostics. */
@RestController
@RequestMapping("/api/app/analytics")
public class TraceQueryController {
    private static final Logger AUDIT = LoggerFactory.getLogger(TraceQueryController.class);
    private final TraceStore store;
    private final Environment env;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.qingfeng.music.server.observability.ObservationBackend standard;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.qingfeng.music.server.observability.ObservationMetrics standardMetrics;

    public TraceQueryController(TraceStore store, Environment env) { this.store = store; this.env = env; }

    private static String principal() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated() || !(authentication.getPrincipal() instanceof CreatorPrincipal p)) return null;
        return p.id() == null || p.id().isBlank() ? null : p.id();
    }
    private boolean allowed(String id) {
        if (id == null || !env.getProperty("qingfeng.tracing.viewer-enabled", Boolean.class, false)) return false;
        var ids = env.getProperty("qingfeng.tracing.viewer-creator-ids", "");
        for (var candidate : ids.split(",")) if (!candidate.isBlank() && candidate.trim().equals(id)) return true;
        return false;
    }
    private ResponseEntity<Map<String,Object>> denied() {
        AUDIT.warn("trace access denied");
        return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).body(Map.of("allowed", false));
    }
    private static Instant boundary(String value, boolean end) {
        if (value == null || value.isBlank()) return null;
        try { return Instant.parse(value); }
        catch (java.time.DateTimeException ignored) {
            var day = LocalDate.parse(value);
            return (end ? day.plusDays(1) : day).atStartOfDay(ZoneOffset.UTC).toInstant();
        }
    }
    public ResponseEntity<Map<String,Object>> list(int page,int size,String userId,String route,Integer status,long minDurationMs,String from,String to){return list(page,size,userId,route,status,minDurationMs,from,to,"");}
    @GetMapping("/traces")
    public ResponseEntity<Map<String,Object>> list(@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int size, @RequestParam(defaultValue="") String userId,
            @RequestParam(defaultValue="") String route, @RequestParam(required=false) Integer status,
            @RequestParam(defaultValue="0") long minDurationMs, @RequestParam(required=false) String from,
            @RequestParam(required=false) String to, @RequestParam(defaultValue="") String cursor) {
        var actor = principal();
        if (!allowed(actor)) return denied();
        if(standard!=null){
            try{AUDIT.info("standard trace list viewed by creator {}",actor);return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(standard.list(userId,route,status,minDurationMs,from,to,size,cursor));}
            catch(IllegalArgumentException e){return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error","INVALID_FILTER"));}
            catch(RuntimeException e){return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(Map.of("error","DIAGNOSTICS_UNAVAILABLE"));}
        }
        if (page < 1 || size < 1 || size > 100 || userId.length() > 128 || route.length() > 256 || minDurationMs < 0 || (status != null && (status < 100 || status > 599)))
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error", "INVALID_FILTER"));
        Instant start, end;
        try { start = boundary(from, false); end = boundary(to, true); }
        catch (java.time.DateTimeException e) { return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error", "INVALID_DATE")); }
        if (start != null && end != null && !start.isBefore(end)) return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error", "INVALID_DATE"));
        var matches = store.snapshot().stream().filter(t -> !"ASYNC".equals(t.method())).filter(t -> (userId.isBlank() || Objects.equals(t.userId(), userId))
                && (route.isBlank() || t.route().toLowerCase(Locale.ROOT).contains(route.toLowerCase(Locale.ROOT)))
                && (status == null || t.status() == status) && t.durationMs() >= minDurationMs
                && (start == null || !t.startedAt().isBefore(start)) && (end == null || t.startedAt().isBefore(end)))
                .sorted(Comparator.comparing(com.qingfeng.music.server.tracing.TraceRecord::startedAt).reversed()).toList();
        long offset = (long)(page - 1) * size;
        var items = matches.stream().skip(offset).limit(size).map(t -> {
            Map<String,Object> item = new LinkedHashMap<>();
            item.put("traceId", t.traceId()); item.put("userId", t.userId()); item.put("method", t.method());
            item.put("route", t.route()); item.put("status", t.status()); item.put("startedAt", t.startedAt()); item.put("durationMs", t.durationMs());
            return item;
        }).toList();
        AUDIT.info("trace list viewed by creator {}", actor);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("allowed",true,"enabled",store.enabled(),"dropped",store.dropped(),"total",matches.size(),"page",page,"size",size,"traces",items,"metrics",store.metrics()));
    }
    public ResponseEntity<Map<String,Object>> detail(String traceId){return detail(traceId,"");}
    public ResponseEntity<Map<String,Object>> detail(String traceId,String spanCursor){return detail(traceId,spanCursor,"");}
    @GetMapping("/traces/{traceId}")
    public ResponseEntity<Map<String,Object>> detail(@PathVariable String traceId,@RequestParam(defaultValue="") String spanCursor,@RequestParam(defaultValue="") String requestSpanId) {
        var actor = principal();
        if (!allowed(actor)) return denied();
        if(standard!=null){try{var result=standard.detail(traceId,spanCursor,requestSpanId);AUDIT.info("standard trace detail viewed by creator {}",actor);return ResponseEntity.status(result.containsKey("error")?404:200).cacheControl(CacheControl.noStore()).body(result);}catch(IllegalArgumentException e){return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error","INVALID_ID"));}catch(RuntimeException e){return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(Map.of("error","DIAGNOSTICS_UNAVAILABLE"));}}
        if (!traceId.matches("[A-Za-z0-9-]{1,128}")) return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error", "INVALID_ID"));
        var snapshot = store.snapshot();
        var trace = snapshot.stream().filter(t -> t.traceId().equals(traceId)).findFirst();
        var children = snapshot.stream().filter(t -> traceId.equals(t.parentTraceId())).sorted(Comparator.comparing(com.qingfeng.music.server.tracing.TraceRecord::startedAt)).toList();
        AUDIT.info("trace detail viewed by creator {}", actor);
        return trace.<ResponseEntity<Map<String,Object>>>map(t -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("allowed",true,"trace",t,"children",children)))
                .orElseGet(() -> ResponseEntity.status(404).cacheControl(CacheControl.noStore()).body(Map.of("allowed", true, "error", "NOT_FOUND")));
    }
    @GetMapping("/trace-consent")
    public ResponseEntity<Map<String,Object>> consent(@RequestHeader(value="X-QF-Diagnostic-Consent", required=false) String token) {
        var id = principal();
        if (id == null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).body(Map.of("authorized",false));
        if(standard!=null)return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("authorized",standard.grants().authorize(id,token).isPresent(),"cleanupStatus",standard.grants().cleanupStatus(id)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("authorized", token != null && store.authorized(id, token)));
    }
    @PostMapping("/trace-consent")
    public ResponseEntity<Map<String,Object>> grant() {
        var id = principal();
        if (id == null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).body(Map.of("enabled",false));
        if(standard!=null){var grant=standard.grants().grant(id);return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("enabled",true,"token",grant.token()));}
        var token = store.grantUser(id);
        if (token == null) return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(Map.of("enabled",false));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("enabled",true,"token",token));
    }
    @DeleteMapping("/trace-consent")
    public ResponseEntity<Map<String,Object>> withdraw() {
        var id = principal();
        if (id == null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).body(Map.of("deleted",false));
        if(standard!=null){standard.grants().revoke(id);return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("revoked",true,"deleted",false,"cleanupStatus","PENDING"));}
        store.deleteUser(id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("deleted",true));
    }
    @GetMapping("/trace-metrics")
    public ResponseEntity<Map<String,Object>> metrics(@RequestParam(defaultValue="900") int windowSeconds,
            @RequestParam(defaultValue="") String version,@RequestParam(defaultValue="") String instanceId){
        if(!allowed(principal()))return denied();
        if(standardMetrics==null)return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(Map.of("error","METRICS_UNAVAILABLE"));
        try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("allowed",true,"metrics",standardMetrics.snapshot(windowSeconds,version,instanceId)));}
        catch(IllegalArgumentException e){return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error","INVALID_WINDOW"));}
        catch(RuntimeException e){return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(Map.of("error","METRICS_UNAVAILABLE"));}
    }
}
