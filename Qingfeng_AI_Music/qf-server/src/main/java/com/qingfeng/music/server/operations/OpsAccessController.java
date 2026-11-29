package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.operations.OpsRbac.Permission;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
@RequestMapping("/api/admin/access")
final class OpsAccessController {
    private final OpsStaff staff;
    private final OpsRbac rbac;

    OpsAccessController(OpsStaff staff, OpsRbac rbac) {
        this.staff = staff;
        this.rbac = rbac;
    }

    record EmployeeCreate(@NotBlank @Size(max=100) String name, @NotBlank @Size(max=500) String issuer,
                          @NotBlank @Size(max=255) String subject, @NotNull @Size(max=100) List<@NotBlank @Size(max=36) String> roles,
                          @NotNull @Size(max=16) List<@NotNull Permission> direct) {}
    record PasswordEmployeeCreate(@NotBlank @Size(max=100) String name, @NotBlank @Size(max=100) String username,
                                  String password, @NotNull @Size(max=100) List<@NotBlank @Size(max=36) String> roles,
                                  @NotNull @Size(max=16) List<@NotNull Permission> direct) {}
    record EmployeeEdit(@NotBlank @Size(max=100) String name, @NotNull Boolean active, @Min(0) Long revision,
                        @NotNull @Size(max=100) List<@NotBlank @Size(max=36) String> roles,
                        @NotNull @Size(max=16) List<@NotNull Permission> direct, String newPassword) {}
    record RoleEdit(@NotBlank @Size(max=100) String name, @Min(0) Long revision,
                    @NotNull @Size(max=16) List<@NotNull Permission> permissions) {}
    record Access(List<OpsRbac.Employee> employees, List<OpsRbac.Role> roles, Permission[] permissions, boolean passwordAccountsEnabled) {}

    @GetMapping
    Access access(Authentication auth) {
        manager(auth);
        return new Access(rbac.employees(), rbac.roles(), Permission.values(), rbac.passwordAccountsEnabled());
    }

    @PostMapping("/employees")
    OpsRbac.Employee create(Authentication auth, @Valid @RequestBody EmployeeCreate request) {
        return rbac.create(manager(auth), request.name().strip(), request.issuer().strip(), request.subject().strip(),
                request.roles(), request.direct());
    }

    @PostMapping("/employees/password")
    OpsRbac.Employee createPasswordAccount(Authentication auth, @Valid @RequestBody PasswordEmployeeCreate request) {
        return rbac.createPasswordAccount(manager(auth), request.name().strip(), request.username(), request.password(),
                request.roles(), request.direct());
    }

    @PutMapping("/employees/{id}")
    OpsRbac.Employee employee(Authentication auth, @PathVariable @Size(max=36) String id,
                              @Valid @RequestBody EmployeeEdit request) {
        return rbac.edit(manager(auth), id, request.revision(), request.name().strip(), request.active(), request.roles(), request.direct(), request.newPassword());
    }

    @PostMapping("/roles")
    OpsRbac.Role createRole(Authentication auth, @Valid @RequestBody RoleEdit request) {
        return rbac.saveRole(manager(auth), null, null, request.name().strip(), request.permissions());
    }

    @PutMapping("/roles/{id}")
    OpsRbac.Role editRole(Authentication auth, @PathVariable @Size(max=36) String id, @Valid @RequestBody RoleEdit request) {
        return rbac.saveRole(manager(auth), id, request.revision(), request.name().strip(), request.permissions());
    }

    @GetMapping("/audit")
    OpsRbac.AuditPage audit(Authentication auth, @RequestParam(defaultValue="0") @Min(0) @Max(10000) int page) {
        manager(auth);
        return rbac.audits(page);
    }

    private String manager(Authentication auth) {
        var actor = staff.require(auth);
        if (!actor.canManageStaff()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor.id();
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String,String>> failure(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message",
                error.getReason() == null ? "当前账号没有操作权限" : error.getReason()));
    }
}
