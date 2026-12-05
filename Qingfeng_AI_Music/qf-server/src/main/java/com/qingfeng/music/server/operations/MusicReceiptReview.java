package com.qingfeng.music.server.operations;

import com.qingfeng.music.events.WorkflowEvents;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** An operator may authorize one lookup of a retained receipt. Creating or rebinding a job is never an option. */
@RestController
@Profile({"mysql", "test"})
@ConditionalOnProperty(name="qingfeng.operations.enabled", havingValue="true")
@RequestMapping("/api/admin/music-receipts")
public class MusicReceiptReview {
    private static final String PARKED = "status='SUBMISSION_UNKNOWN' AND provider_task_id IS NOT NULL "
            + "AND next_attempt_at IS NULL AND last_error_code IN ('QUERY_REVIEW_REQUIRED','PROVIDER_DELAYED')";
    private final OpsStaff staff;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final WorkflowEvents events;

    MusicReceiptReview(OpsStaff staff, JdbcTemplate db, TransactionTemplate transactions, Optional<WorkflowEvents> events) {
        this.staff=staff; this.db=db; this.transactions=transactions; this.events=events.orElse(WorkflowEvents.NONE);
    }
    record Receipt(String taskId, String account, String providerTaskId, Instant updatedAt) {}
    record Request(@NotNull UUID requestId, @NotBlank @Size(max=255) String providerTaskId, @NotNull Instant updatedAt) {}
    record Acknowledgment(UUID requestId, String result) {}

    @GetMapping
    ResponseEntity<List<Receipt>> list(Authentication authentication, @RequestParam(required=false) UUID after) {
        administrator(authentication);
        var items=db.query("SELECT id,provider,provider_task_id,updated_at FROM generation_task WHERE "+PARKED
                        +" AND id>? ORDER BY id LIMIT 50", (r,n)->new Receipt(r.getString(1),r.getString(2),
                        r.getString(3),r.getTimestamp(4).toInstant()), after==null?"":after.toString());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(items);
    }

    @PostMapping("/{taskId}/query")
    ResponseEntity<Acknowledgment> request(Authentication authentication, @PathVariable UUID taskId, @Valid @RequestBody Request request) {
        var actor=administrator(authentication);
        String task=taskId.toString(), requestId=request.requestId().toString();
        var result=transactions.execute(tx -> {
            var original=db.query("SELECT provider_task_id FROM generation_task WHERE id=? FOR UPDATE",(r,n)->r.getString(1),task);
            if(original.size()!=1 || !request.providerTaskId().equals(original.get(0)))throw conflict();
            var prior=db.query("SELECT task_id,phase FROM generation_attempt WHERE id=?",(r,n)->List.of(r.getString(1),r.getString(2)),requestId);
            if(!prior.isEmpty()) {
                if(!prior.get(0).equals(List.of(task,"MANUAL_QUERY")))throw conflict();
                return "ALREADY_REQUESTED";
            }
            int changed=db.update("UPDATE generation_task SET last_error_code='MANUAL_QUERY_REQUESTED', "
                    +"next_attempt_at=CURRENT_TIMESTAMP(6),updated_at=CURRENT_TIMESTAMP(6) WHERE "+PARKED
                    +" AND id=? AND updated_at=? AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(6))",
                    task,Timestamp.from(request.updatedAt()));
            if(changed!=1)throw conflict();
            try {
                db.update("INSERT INTO generation_attempt (id,task_id,phase,outcome,started_at,ended_at) "
                        +"VALUES (?,?,'MANUAL_QUERY','REQUESTED',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",requestId,task);
            } catch(org.springframework.dao.DuplicateKeyException reusedForAnotherTask) {
                throw conflict();
            }
            db.update("INSERT INTO ops_access_audit (actor_id,actor_name,target_type,target_id,action,after_json) "
                    +"VALUES (?,?,'MUSIC_TASK',?,'REQUEST_QUERY',?)",actor.id(),actor.name(),task,"{\"requestId\":\""+requestId+"\"}");
            events.schedule(WorkflowEvents.Stage.QUERY,task,"manual-"+requestId,null);
            return "REQUESTED";
        });
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Acknowledgment(request.requestId(),result));
    }

    private OpsStaff.Profile administrator(Authentication authentication) {
        var actor=staff.require(authentication);
        if(!actor.rbacManaged() || !Boolean.TRUE.equals(db.queryForObject("SELECT COUNT(*)>0 FROM ops_access_employee_role WHERE staff_id=? AND role_id=?",
                Boolean.class, actor.id(),OpsRbac.ADMIN)))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor;
    }
    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"请刷新待复核工单，并核对原供应商编号与请求编号。");
    }
}
