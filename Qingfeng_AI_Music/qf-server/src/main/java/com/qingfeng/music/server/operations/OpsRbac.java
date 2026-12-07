package com.qingfeng.music.server.operations;

import java.net.URI;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

final class OpsRbac {
    static final String ADMIN = "administrator";
    private static final int AUDIT_PAGE_SIZE = 40;
    enum Permission {
        CONTENT_VIEW, CONTENT_EDIT, CONTENT_PUBLISH, PAYMENTS_VIEW, DISTRIBUTION_REVIEW, CHANNEL_MANAGE,
        REFUND_REVIEW, IMAGE_REVIEW, SONG_METRICS_ADJUST, SUMMIT_REWARDS_REDEEM, STAFF_MANAGE,
        USER_ENTITLEMENTS_VIEW, USER_CREDITS_GRANT, USER_MEMBERSHIP_GRANT, USER_ENTITLEMENTS_AUDIT,
        SONGS_VIEW, SONGS_DOWNLOAD, SONGS_PROCESS, SONGS_EDIT
    }
    record Employee(String id, String name, boolean active, Long revision, List<String> roles, List<Permission> direct,
                    String username) {}
    record Role(String id, String name, long revision, List<Permission> permissions) {}
    record Audit(long id, String actor, String actorName, String targetType, String targetId, String action,
                 String before, String after, Instant at) {}
    record AuditPage(List<Audit> items, boolean hasMore) {}
    private record StaffRow(String id, String name, boolean active, boolean edit, boolean publish,
                            boolean payments, boolean distribution) {}

    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final String bootstrapId;
    private final StaffPasswords passwords;
    private volatile Boolean available;

    OpsRbac(JdbcTemplate db, TransactionTemplate transactions, ObjectMapper json, String bootstrapId, StaffPasswords passwords) {
        this.db = db;
        this.transactions = transactions;
        this.json = json;
        this.bootstrapId = bootstrapId;
        this.passwords = passwords;
    }

    boolean passwordAccountsEnabled() { return passwords != null; }

    boolean available() {
        if (available == null) {
            try {
                db.queryForObject("SELECT initialized FROM ops_access_state WHERE id=1", Boolean.class);
                available = true;
            } catch (BadSqlGrammarException missingMigration) {
                available = false;
            }
        }
        return available;
    }

    Set<Permission> effective(String employee) {
        if (!available() || revision(employee) == null) return null;
        var result = EnumSet.noneOf(Permission.class);
        db.queryForList("""
                SELECT permission FROM ops_access_employee_permission WHERE staff_id=?
                UNION SELECT p.permission FROM ops_access_employee_role e
                JOIN ops_access_role_permission p ON p.role_id=e.role_id WHERE e.staff_id=?
                """, String.class, employee, employee).forEach(value -> result.add(Permission.valueOf(value)));
        return result;
    }

    void bootstrap(String employee) {
        if (!employee.equals(bootstrapId) || !available()
                || Boolean.TRUE.equals(db.queryForObject("SELECT initialized FROM ops_access_state WHERE id=1", Boolean.class))) return;
        transactions.executeWithoutResult(tx -> {
            if (lock()) return;
            var row = requireRow(employee);
            if (!row.active()) throw forbidden();
            var before = employee(row);
            long next = before.revision() == null ? 0 : before.revision() + 1;
            setGrants(employee, before, next, List.of(ADMIN), before.direct());
            db.update("UPDATE ops_access_state SET initialized=TRUE WHERE id=1");
            audit(employee, "EMPLOYEE", employee, "BOOTSTRAP", before);
        });
    }

    List<Employee> employees() {
        return db.query("SELECT * FROM ops_staff ORDER BY display_name,id", OpsRbac::row).stream().map(this::employee).toList();
    }

    List<Role> roles() {
        return db.query("SELECT id,name,revision FROM ops_access_role ORDER BY name,id",
                (r, n) -> new Role(r.getString(1), r.getString(2), r.getLong(3), List.of()))
                .stream().map(role -> new Role(role.id(), role.name(), role.revision(), rolePermissions(role.id()))).toList();
    }

    AuditPage audits(int page) {
        var rows = db.query("""
                SELECT id,actor_id,actor_name,target_type,target_id,action,before_json,after_json,occurred_at
                FROM ops_access_audit ORDER BY id DESC LIMIT ? OFFSET ?
                """, (r, n) -> new Audit(r.getLong(1), r.getString(2), r.getString(3), r.getString(4),
                r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getTimestamp(9).toInstant()),
                AUDIT_PAGE_SIZE + 1, page * AUDIT_PAGE_SIZE);
        return new AuditPage(rows.stream().limit(AUDIT_PAGE_SIZE).toList(), rows.size() > AUDIT_PAGE_SIZE);
    }

    Employee create(String actor, String name, String issuer, String subject, List<String> roles, List<Permission> direct) {
        validateIssuer(issuer);
        return createAccount(actor, name, OpsStaff.identityKey(issuer, subject), null, null, roles, direct);
    }

    Employee createPasswordAccount(String actor, String name, String login, String password,
                                   List<String> roles, List<Permission> direct) {
        var service = requirePasswords();
        String username = StaffPasswords.username(login);
        if (!StaffPasswords.validUsername(username))
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "请输入 3 至 100 个字符的员工账号");
        return createAccount(actor, name, null, username, service.hashInitialPassword(password), roles, direct);
    }

    private Employee createAccount(String actor, String name, String externalIdentity, String username, String hash,
                                   List<String> roles, List<Permission> direct) {
        return mutate(actor, () -> {
            String id = UUID.randomUUID().toString();
            String identity = username == null ? externalIdentity : StaffPasswords.identity(id);
            try {
                db.update("INSERT INTO ops_staff (id,identity_key,display_name) VALUES (?,?,?)", id, identity, name);
                if (username != null)
                    db.update("INSERT INTO ops_staff_password (staff_id,username,password_hash) VALUES (?,?,?)", id, username, hash);
            } catch (DuplicateKeyException duplicate) {
                throw conflict("这个员工账号已经登记");
            }
            setGrants(id, null, 0, roles, direct);
            audit(actor, "EMPLOYEE", id, "CREATE_EMPLOYEE", null);
            return employee(requireRow(id));
        });
    }

    Employee edit(String actor, String id, Long revision, String name, boolean active,
                  List<String> roles, List<Permission> direct, String newPassword) {
        String hash = newPassword == null ? null : requirePasswords().hash(newPassword);
        return mutate(actor, () -> {
            var before = employee(requireRow(id));
            if (!java.util.Objects.equals(revision, before.revision())) throw conflict("员工授权已更新，请重新加载");
            db.update("UPDATE ops_staff SET display_name=?,active=? WHERE id=?", name, active, id);
            if (hash != null && before.username() == null) throw conflict("该员工使用其他方式登录，无法在这里重置密码");
            if (hash != null)
                db.update("UPDATE ops_staff_password SET password_hash=?,session_version=session_version+1 WHERE staff_id=?", hash, id);
            else if (before.username() != null && before.active() && !active)
                db.update("UPDATE ops_staff_password SET session_version=session_version+1 WHERE staff_id=?", id);
            setGrants(id, before, revision == null ? 0 : revision + 1, roles, direct);
            audit(actor, "EMPLOYEE", id, active == before.active() ? "SAVE_EMPLOYEE" : active ? "ENABLE" : "DISABLE", before);
            if (hash != null) audit(actor, "EMPLOYEE", id, "RESET_PASSWORD", before);
            return employee(requireRow(id));
        });
    }

    Role saveRole(String actor, String id, Long revision, String name, List<Permission> permissions) {
        return mutate(actor, () -> {
            boolean creating = id == null;
            String key = creating ? UUID.randomUUID().toString() : id;
            if (ADMIN.equals(key)) throw conflict("内置管理员角色的权限固定");
            var before = creating ? null : requireRole(key);
            if (before != null && !java.util.Objects.equals(revision, before.revision())) throw conflict("角色已更新，请重新加载");
            if (creating) db.update("INSERT INTO ops_access_role (id,name) VALUES (?,?)", key, name);
            else db.update("UPDATE ops_access_role SET name=?,revision=revision+1 WHERE id=?", name, key);
            db.update("DELETE FROM ops_access_role_permission WHERE role_id=?", key);
            permissions.stream().distinct().forEach(permission -> db.update(
                    "INSERT INTO ops_access_role_permission (role_id,permission) VALUES (?,?)", key, permission.name()));
            audit(actor, "ROLE", key, creating ? "CREATE_ROLE" : "SAVE_ROLE", before);
            return requireRole(key);
        });
    }

    private <T> T mutate(String actor, java.util.function.Supplier<T> action) {
        if (!available()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请先同步员工授权数据库");
        return transactions.execute(tx -> {
            lock();
            var grants = effective(actor);
            if (!requireRow(actor).active() || grants == null || !grants.contains(Permission.STAFF_MANAGE)) throw forbidden();
            // The singleton lock precedes every grant mutation and last-administrator check.
            T result = action.get();
            if (!anyActiveAdministrator()) throw conflict("至少保留一位可管理员工权限的在职员工");
            return result;
        });
    }

    private boolean lock() {
        return Boolean.TRUE.equals(db.queryForObject("SELECT initialized FROM ops_access_state WHERE id=1 FOR UPDATE", Boolean.class));
    }

    private boolean anyActiveAdministrator() {
        return !db.queryForList("""
                SELECT s.id FROM ops_staff s
                WHERE s.active=TRUE AND (
                    EXISTS (SELECT 1 FROM ops_access_employee_permission p WHERE p.staff_id=s.id AND p.permission='STAFF_MANAGE')
                    OR EXISTS (SELECT 1 FROM ops_access_employee_role e JOIN ops_access_role_permission p
                               ON p.role_id=e.role_id WHERE e.staff_id=s.id AND p.permission='STAFF_MANAGE'))
                """, String.class).isEmpty();
    }

    private void setGrants(String id, Employee before, long revision, List<String> roles, List<Permission> direct) {
        var assigned = roles.stream().distinct().toList();
        assigned.forEach(this::requireRole);
        if (before == null || before.revision() == null)
            db.update("INSERT INTO ops_access_employee (staff_id,revision) VALUES (?,?)", id, revision);
        else db.update("UPDATE ops_access_employee SET revision=? WHERE staff_id=?", revision, id);
        db.update("DELETE FROM ops_access_employee_role WHERE staff_id=?", id);
        db.update("DELETE FROM ops_access_employee_permission WHERE staff_id=?", id);
        assigned.forEach(role -> db.update("INSERT INTO ops_access_employee_role (staff_id,role_id) VALUES (?,?)", id, role));
        direct.stream().distinct().forEach(permission -> db.update(
                "INSERT INTO ops_access_employee_permission (staff_id,permission) VALUES (?,?)", id, permission.name()));
    }

    private void audit(String actor, String type, String id, String event, Object before) {
        Object after = "ROLE".equals(type) ? requireRole(id) : employee(requireRow(id));
        db.update("""
                INSERT INTO ops_access_audit (actor_id,actor_name,target_type,target_id,action,before_json,after_json)
                VALUES (?,?,?,?,?,?,?)
                """, actor, requireRow(actor).name(), type, id, event,
                before == null ? null : json.writeValueAsString(before), json.writeValueAsString(after));
    }

    private Employee employee(StaffRow row) {
        var revision = revision(row.id());
        String username = passwords == null ? null : db.queryForList("SELECT username FROM ops_staff_password WHERE staff_id=?",
                String.class, row.id()).stream().findFirst().orElse(null);
        if (revision == null) return new Employee(row.id(), row.name(), row.active(), null, List.of(), legacy(row), username);
        return new Employee(row.id(), row.name(), row.active(), revision, db.queryForList(
                "SELECT role_id FROM ops_access_employee_role WHERE staff_id=? ORDER BY role_id", String.class, row.id()),
                permissions("SELECT permission FROM ops_access_employee_permission WHERE staff_id=? ORDER BY permission", row.id()), username);
    }

    private Long revision(String employee) {
        return db.queryForList("SELECT revision FROM ops_access_employee WHERE staff_id=?", Long.class, employee)
                .stream().findFirst().orElse(null);
    }

    private List<Permission> legacy(StaffRow row) {
        var list = EnumSet.noneOf(Permission.class);
        list.add(Permission.CONTENT_VIEW);
        if (row.edit()) list.add(Permission.CONTENT_EDIT);
        if (row.edit() && row.publish()) {
            list.add(Permission.IMAGE_REVIEW);
            list.add(Permission.SONG_METRICS_ADJUST);
        }
        if (row.publish()) list.add(Permission.CONTENT_PUBLISH);
        if (row.payments()) list.add(Permission.PAYMENTS_VIEW);
        if (row.distribution()) list.add(Permission.DISTRIBUTION_REVIEW);
        if (legacyGrant("distribution_channel_staff", row.id())) list.add(Permission.CHANNEL_MANAGE);
        if (legacyGrant("distribution_refund_staff", row.id())) list.add(Permission.REFUND_REVIEW);
        return List.copyOf(list);
    }

    private boolean legacyGrant(String table, String id) {
        try {
            return !db.queryForList("SELECT staff_id FROM " + table + " WHERE staff_id=?", String.class, id).isEmpty();
        } catch (BadSqlGrammarException missingModule) {
            return false;
        }
    }

    private StaffRow requireRow(String id) {
        return db.query("SELECT * FROM ops_staff WHERE id=?", OpsRbac::row, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "员工不存在"));
    }

    private static StaffRow row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new StaffRow(r.getString("id"), r.getString("display_name"), r.getBoolean("active"),
                r.getBoolean("can_edit"), r.getBoolean("can_publish"), r.getBoolean("can_view_payments"),
                r.getBoolean("can_review_distribution"));
    }

    private Role requireRole(String id) {
        return db.query("SELECT id,name,revision FROM ops_access_role WHERE id=?",
                (r, n) -> new Role(r.getString(1), r.getString(2), r.getLong(3), List.of()), id)
                .stream().map(role -> new Role(role.id(), role.name(), role.revision(), rolePermissions(id))).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "角色不存在"));
    }

    private List<Permission> rolePermissions(String id) {
        return permissions("SELECT permission FROM ops_access_role_permission WHERE role_id=? ORDER BY permission", id);
    }

    private List<Permission> permissions(String query, String id) {
        return db.queryForList(query, String.class, id).stream().map(Permission::valueOf).toList();
    }

    private static void validateIssuer(String issuer) {
        try {
            var uri = URI.create(issuer);
            if (uri.getUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null && uri.getHost() != null
                    && ("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())))) return;
        } catch (IllegalArgumentException malformed) {
            // Reject malformed identity issuers without making a network request.
        }
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "请输入身份提供方的完整 Issuer 地址");
    }


    private StaffPasswords requirePasswords() {
        if (passwords == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "当前环境尚未启用员工密码登录");
        return passwords;
    }

    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static ResponseStatusException forbidden() { return new ResponseStatusException(HttpStatus.FORBIDDEN); }
}
