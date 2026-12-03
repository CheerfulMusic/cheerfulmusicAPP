package com.qingfeng.music.server.operations;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController @Profile({"mysql","test"})
@ConditionalOnProperty(name="qingfeng.operations.enabled",havingValue="true")
@RequestMapping("/api/admin/user-entitlements")
class UserEntitlementController {
    private final OpsStaff staff;
    private final UserEntitlementOperations operations;
    UserEntitlementController(OpsStaff staff,UserEntitlementOperations operations){this.staff=staff;this.operations=operations;}
    record Grant(@NotNull UUID requestId,@NotNull UserEntitlementOperations.Input input,@NotBlank @Size(max=64) String stateKey) {}

    @GetMapping("/users") ResponseEntity<?> search(Authentication auth,@RequestParam(defaultValue="") String q,@RequestParam(defaultValue="0") int page) {
        viewer(auth);return response(operations.search(q,page));
    }
    @GetMapping("/users/{owner}") ResponseEntity<?> detail(Authentication auth,@PathVariable String owner) {
        viewer(auth);return response(operations.detail(owner));
    }
    @PostMapping("/users/{owner}/preview") ResponseEntity<?> preview(Authentication auth,@PathVariable String owner,
            @RequestBody UserEntitlementOperations.Input input) {
        grantor(auth,input==null?null:input.kind());return response(operations.preview(owner,input));
    }
    @PostMapping("/users/{owner}/grant") ResponseEntity<?> grant(Authentication auth,@PathVariable String owner,@Valid @RequestBody Grant input) {
        var actor=grantor(auth,input.input().kind());
        return response(operations.grant(actor.id(),actor.name(),owner,input.requestId().toString(),input.input(),input.stateKey()));
    }
    @GetMapping("/users/{owner}/operations/{requestId}") ResponseEntity<?> receipt(Authentication auth,@PathVariable String owner,@PathVariable UUID requestId) {
        var actor=viewer(auth);var receipt=operations.receipt(requestId.toString());
        if(!owner.equals(receipt.ownerId()))throw new ResponseStatusException(HttpStatus.NOT_FOUND,"没有找到该用户的操作记录");
        if(!actor.canViewEntitlementAudit()&&(!actor.id().equals(receipt.actorId())||!canGrant(actor,receipt.kind())))throw denied();
        return response(receipt);
    }
    @GetMapping("/history") ResponseEntity<?> history(Authentication auth,@RequestParam(required=false) String owner,@RequestParam(defaultValue="0") int page) {
        if(!viewer(auth).canViewEntitlementAudit())throw denied();return response(operations.history(owner,page));
    }
    private OpsStaff.Profile viewer(Authentication auth) {
        var actor=staff.require(auth);if(!actor.canViewUserEntitlements())throw denied();return actor;
    }
    private OpsStaff.Profile grantor(Authentication auth,UserEntitlementOperations.Kind kind) {
        var actor=viewer(auth);if(kind==null||!canGrant(actor,kind))throw denied();return actor;
    }
    private static boolean canGrant(OpsStaff.Profile actor,UserEntitlementOperations.Kind kind) {
        return kind==UserEntitlementOperations.Kind.CREDITS?actor.canGrantUserCredits():actor.canGrantUserMembership();
    }
    private static ResponseStatusException denied(){return new ResponseStatusException(HttpStatus.FORBIDDEN,"当前账号没有该项用户权益管理权限");}
    private static <T> ResponseEntity<T> response(T body){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);}
    @ExceptionHandler(ResponseStatusException.class) ResponseEntity<?> failure(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
                .body(Map.of("message",error.getReason()==null?"操作失败，请刷新后重试":error.getReason()));
    }
}
