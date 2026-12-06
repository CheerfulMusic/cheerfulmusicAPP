package com.qingfeng.music.server.web.app;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.analytics.AnalyticsDetailService;
import com.qingfeng.music.server.security.CreatorPrincipal;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 站内数据看板（内部工具）。
 * 鉴权完全在服务端：只有已登录、且满足以下任一条件才能拿到任何统计值：
 * ① Google / OIDC 已验证邮箱命中私有白名单 qingfeng.analytics.viewer-emails；
 * ② creator_id 命中私有白名单 qingfeng.analytics.viewer-creator-ids
 *    （用于纯手机号登录、没有任何已验证邮箱的账号）。
 * 两种白名单都为空 / 未登录 / 邮箱不匹配一律 fail-closed。
 * 前端是否渲染入口不构成权限，绕过前端直接调接口同样拿不到数据。
 */
@RestController
@RequestMapping("/api/app/analytics")
@Profile({"mysql", "test"})
public class AnalyticsViewController {
    private static final String VIEWER_KEY = "qingfeng.analytics.viewer-emails";
    private static final String VIEWER_IDS_KEY = "qingfeng.analytics.viewer-creator-ids";
    /**
     * 匿名化哨兵值行（visitor_id/session_id = 'ANONYMIZED'）必须排除在 UV / sessions / 页面 PV 之外，
     * 否则 COUNT(DISTINCT) 会把全部匿名化行误算成 1 个额外真实访客。正常数据无此哨兵值，行集合不变，口径零偏差。
     * 各聚合统一引用此常量，避免散落硬编码导致后续遗漏（见隐私治理方案 §2.B.6 / §15.1）。
     */
    private static final String REAL_VISITOR_PREDICATE = AnalyticsDetailService.REAL_VISITOR_PREDICATE;

    // Only verified accounts are portable across devices. Guest IDs are scoped to a browser.
    // A browser linked to multiple accounts in the window cannot safely attribute its guest events.
    private static final String UV_EVENTS = """
            WITH visitor_events AS (
                SELECT s.visitor_id, s.session_id, s.created_at, s.event, s.duration_ms,
                       CASE WHEN g.creator_id IS NOT NULL OR o.creator_id IS NOT NULL OR a.creator_id IS NOT NULL
                            THEN s.creator_id END account_id
                FROM site_event s
                LEFT JOIN creator_google_identity g ON g.creator_id=s.creator_id
                LEFT JOIN creator_oidc_identity o ON o.creator_id=s.creator_id
                LEFT JOIN creator_authing_identity a ON a.creator_id=s.creator_id
                WHERE s.created_at >= ? AND %s
            ),
            browser_accounts AS (
                SELECT visitor_id, MIN(account_id) account_id
                FROM visitor_events
                WHERE visitor_id <> '' AND account_id IS NOT NULL
                GROUP BY visitor_id HAVING COUNT(DISTINCT account_id)=1
            ),
            unique_visitor_events AS (
                SELECT e.session_id, e.created_at, e.event, e.duration_ms,
                       CASE WHEN COALESCE(e.account_id, b.account_id) IS NOT NULL
                            THEN CONCAT('account:', COALESCE(e.account_id, b.account_id))
                            WHEN e.visitor_id <> '' THEN CONCAT('browser:', e.visitor_id)
                       END visitor_key
                FROM visitor_events e LEFT JOIN browser_accounts b ON b.visitor_id=e.visitor_id
            )
            """.formatted(REAL_VISITOR_PREDICATE);

    private final IdentityApi identity;
    private final ObjectProvider<JdbcTemplate> jdbc;
    private final Environment environment;
    private final AnalyticsDetailService detail;

    public AnalyticsViewController(IdentityApi identity, ObjectProvider<JdbcTemplate> jdbc, Environment environment,
                                   AnalyticsDetailService detail) {
        this.identity = identity;
        this.jdbc = jdbc;
        this.environment = environment;
        this.detail = detail;
    }

    private Set<String> viewers() {
        var result = new HashSet<String>();
        var raw = environment.getProperty(VIEWER_KEY, "");
        for (var item : raw.split(",")) {
            var value = item.trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) result.add(value);
        }
        return result;
    }

    /** 纯手机号登录（无已验证邮箱）账号的显式授权白名单；未配置时为空，保持 fail-closed。 */
    private Set<String> viewerCreatorIds() {
        var result = new HashSet<String>();
        var raw = environment.getProperty(VIEWER_IDS_KEY, "");
        if (raw == null) return result; // 未配置 / mock 环境，不放松任何权限
        for (var item : raw.split(",")) {
            var value = item.trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) result.add(value);
        }
        return result;
    }

    private String currentCreatorId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof CreatorPrincipal principal ? principal.id() : null;
    }

    /**
     * 账号来源：Google 与 OIDC/Logto 两种已验证身份。
     * 两张身份表都只在「提供方已验证」后才会落库，因此库里存在的邮箱即已验证邮箱；
     * 空白邮箱等价于「该来源无已验证邮箱」，不参与白名单匹配。
     * 白名单匹配采用「任一已验证邮箱命中即授权」的并集口径，避免用户同时绑了
     * Google 与 OIDC、但白名单只写了其中一个邮箱时被误拒。
     */
    private Optional<String> googleEmail(String creatorId) {
        // 外部身份服务异常直接向上抛，allowed() 统一 fail-closed 拒绝。
        return identity.googleIdentity(creatorId)
                .map(IdentityApi.GoogleIdentity::email)
                .filter(value -> value != null && !value.isBlank());
    }

    /** 已验证的 OIDC/Logto 邮箱（空白视为无）。查询异常不阻断整体，仅视为无此来源。 */
    private Optional<String> oidcEmail(String creatorId) {
        var template = jdbc.getIfAvailable();
        if (template == null) return Optional.empty();
        try {
            return Optional.ofNullable(template.query(
                    "SELECT email FROM creator_oidc_identity WHERE creator_id=?",
                    rs -> rs.next() ? rs.getString(1) : null, creatorId))
                    .filter(value -> value != null && !value.isBlank());
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** 审批人展示用账号标识：优先 Google 已验证邮箱，回退 OIDC，最后用掩码手机号（绝不返回完整号码）。 */
    private Optional<String> account(String creatorId) {
        try {
            var google = googleEmail(creatorId);
            if (google.isPresent()) return google;
            var oidc = oidcEmail(creatorId);
            if (oidc.isPresent()) return oidc;
            return oidcPhone(creatorId);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** 无邮箱时从 OIDC 身份表取已掩码手机号作为展示标识；查询失败不影响权限判定。 */
    private Optional<String> oidcPhone(String creatorId) {
        var template = jdbc.getIfAvailable();
        if (template == null) return Optional.empty();
        try {
            return Optional.ofNullable(template.query(
                    "SELECT phone_masked FROM creator_oidc_identity WHERE creator_id=?",
                    rs -> rs.next() ? rs.getString(1) : null, creatorId))
                    .filter(value -> value != null && !value.isBlank());
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** 包可见便于测试；任一身份源异常、邮箱为空、白名单为空一律 fail-closed。 */
    boolean allowed(String creatorId) {
        var allowed = viewers();
        var allowedIds = viewerCreatorIds();
        if ((allowed.isEmpty() && allowedIds.isEmpty()) || creatorId == null || creatorId.isBlank()) return false;
        // 显式 creator_id 授权优先：纯手机号账号没有已验证邮箱，无需依赖身份服务即可放行。
        if (allowedIds.contains(creatorId.trim().toLowerCase(Locale.ROOT))) return true;
        try {
            var candidates = new HashSet<String>();
            googleEmail(creatorId).ifPresent(candidates::add);
            oidcEmail(creatorId).ifPresent(candidates::add);
            return candidates.stream()
                    .map(value -> value.trim().toLowerCase(Locale.ROOT))
                    .anyMatch(allowed::contains);
        } catch (RuntimeException e) {
            return false;
        }
    }

    @GetMapping("/access")
    public ResponseEntity<Map<String, Object>> access() {
        var creator = currentCreatorId();
        var ok = allowed(creator);
        var body = new LinkedHashMap<String, Object>();
        body.put("allowed", ok);
        if (ok) body.put("viewer", account(creator).orElse(""));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    /** Existing in-process callers keep the default activity ordering. */
    public ResponseEntity<Map<String, Object>> summary(int days) {
        return summary(days, "active");
    }

    public ResponseEntity<Map<String, Object>> summary(int days, String userSort) {
        return summary(days, userSort, false);
    }

    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary(@RequestParam(defaultValue = "30") int days,
                                                       @RequestParam(defaultValue = "active") String userSort,
                                                       @RequestParam(defaultValue = "false") boolean fullLists) {
        var body = new LinkedHashMap<String, Object>();
        body.put("allowed", false);
        if (!allowed(currentCreatorId())) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        }
        // Only fixed SQL fragments are selected; request input is never inserted into SQL.
        final String userOrder;
        if ("active".equals(userSort)) userOrder = "pageviews DESC, last_seen DESC, t.creator_id ASC";
        else if ("latest".equals(userSort)) userOrder = "last_seen DESC, pageviews DESC, t.creator_id ASC";
        else return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        var template = jdbc.getIfAvailable();
        if (template == null) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        }
        int window = Math.max(1, Math.min(days, 90));
        var since = Timestamp.from(Instant.now().minus(window, ChronoUnit.DAYS));
        body.put("allowed", true);
        body.put("days", window);
        var listLimit = fullLists ? "" : " LIMIT 50";
        try {
            body.put("totals", template.query(
                    UV_EVENTS + "SELECT COUNT(*) pv, COUNT(CASE WHEN event='pageview' THEN 1 END) pageviews, "
                            + "COUNT(DISTINCT visitor_key) uv, COUNT(DISTINCT session_id) sessions, "
                            + "COALESCE(AVG(CASE WHEN event='page_leave' THEN duration_ms END),0) avg_duration_ms, "
                            + "COALESCE(SUM(CASE WHEN event='page_leave' THEN duration_ms END),0) total_duration_ms "
                            + "FROM unique_visitor_events",
                    (rs, n) -> map(rs.getLong("pv"), rs.getLong("pageviews"), rs.getLong("uv"), rs.getLong("sessions"),
                            rs.getLong("avg_duration_ms"), rs.getLong("total_duration_ms")), since).stream().findFirst().orElseGet(LinkedHashMap::new));
            body.put("daily", template.query(
                    UV_EVENTS + "SELECT CAST(created_at AS DATE) d, COUNT(*) pv, COUNT(CASE WHEN event='pageview' THEN 1 END) pageviews, "
                            + "COUNT(DISTINCT visitor_key) uv, "
                            + "COALESCE(AVG(CASE WHEN event='page_leave' THEN duration_ms END),0) avg_duration_ms "
                            + "FROM unique_visitor_events GROUP BY CAST(created_at AS DATE) ORDER BY d",
                    (rs, n) -> {
                        var row = new LinkedHashMap<String, Object>();
                        row.put("d", String.valueOf(rs.getDate("d")));
                        row.put("pv", rs.getLong("pv"));
                        row.put("pageviews", rs.getLong("pageviews"));
                        row.put("uv", rs.getLong("uv"));
                        row.put("avgDurationMs", rs.getLong("avg_duration_ms"));
                        return row;
                    }, since));
            // 停留时长只存在于 page_leave 事件上；pageview 行没有时长，
            // 直接对 pageview 取平均会永远是 0，所以按页面分别聚合后再拼回来。
            body.put("pages", template.query(
                    "SELECT p.page_path, p.pv, COALESCE(l.avg_ms,0) avg_duration_ms, COALESCE(l.samples,0) samples FROM ("
                            + "SELECT page_path, COUNT(*) pv FROM site_event WHERE event='pageview' AND created_at >= ? AND " + REAL_VISITOR_PREDICATE + " "
                            + "GROUP BY page_path ORDER BY pv DESC LIMIT 20) p LEFT JOIN ("
                            + "SELECT page_path, AVG(duration_ms) avg_ms, COUNT(*) samples FROM site_event "
                            + "WHERE event='page_leave' AND duration_ms IS NOT NULL AND duration_ms >= 0 AND created_at >= ? AND " + REAL_VISITOR_PREDICATE + " "
                            + "GROUP BY page_path) l ON l.page_path = p.page_path ORDER BY p.pv DESC",
                    (rs, n) -> {
                        var row = new LinkedHashMap<String, Object>();
                        row.put("pagePath", rs.getString("page_path"));
                        row.put("pv", rs.getLong("pv"));
                        row.put("avgDurationMs", Math.round(rs.getDouble("avg_duration_ms")));
                        row.put("samples", rs.getLong("samples"));
                        return row;
                    }, since, since));
            // 身份来自三张互斥的身份表；都没有绑定的就是游客会话（游客也带 creator_id，不能被当成登录用户）。
            List<Map<String, Object>> users = template.query(
                    "SELECT t.creator_id, t.account_type, t.name, t.email, t.phone_masked, COUNT(*) pv, "
                            + "COALESCE(w.works,0) works, "
                            + "COUNT(CASE WHEN t.event='pageview' THEN 1 END) pageviews, "
                            + "COALESCE(AVG(CASE WHEN t.event='page_leave' THEN t.duration_ms END),0) avg_duration_ms, "
                            + "SUM(CASE WHEN t.event='page_leave' AND t.duration_ms IS NOT NULL THEN 1 ELSE 0 END) samples, "
                            + "MIN(t.created_at) first_seen, MAX(t.created_at) last_seen FROM ("
                            + "SELECT s.creator_id, s.event, s.duration_ms, s.created_at, "
                            + "COALESCE(g.email, o.email) email, "
                            + "COALESCE(g.display_name, o.display_name, a.display_name) name, o.phone_masked, "
                            + "CASE WHEN g.creator_id IS NOT NULL THEN 'GOOGLE' "
                            + "WHEN o.email IS NOT NULL AND o.email <> '' THEN 'OIDC_EMAIL' "
                            + "WHEN o.creator_id IS NOT NULL THEN 'OIDC_PHONE' "
                            + "WHEN a.creator_id IS NOT NULL THEN 'AUTHING' ELSE 'GUEST' END account_type "
                            + "FROM site_event s LEFT JOIN creator_google_identity g ON g.creator_id=s.creator_id "
                            + "LEFT JOIN creator_oidc_identity o ON o.creator_id=s.creator_id "
                            + "LEFT JOIN creator_authing_identity a ON a.creator_id=s.creator_id "
                            + "WHERE s.creator_id IS NOT NULL AND s.creator_id <> '' AND s.created_at >= ?"
                            + ") t LEFT JOIN (SELECT owner_id, COUNT(*) works FROM music_work GROUP BY owner_id) w ON w.owner_id = t.creator_id "
                            + "GROUP BY t.creator_id, t.account_type, t.name, t.email, t.phone_masked "
                            + "ORDER BY " + userOrder + listLimit,
                    (rs, n) -> {
                        var row = new LinkedHashMap<String, Object>();
                        row.put("creatorId", rs.getString("creator_id"));
                        row.put("accountType", rs.getString("account_type"));
                        row.put("name", rs.getString("name"));
                        row.put("email", rs.getString("email"));
                        row.put("phoneMasked", rs.getString("phone_masked"));
                        row.put("works", rs.getLong("works"));
                        row.put("pv", rs.getLong("pv"));
                        row.put("pageviews", rs.getLong("pageviews"));
                        row.put("avgDurationMs", rs.getLong("avg_duration_ms"));
                        row.put("samples", rs.getLong("samples"));
                        row.put("firstSeen", rs.getTimestamp("first_seen") == null ? "" : rs.getTimestamp("first_seen").toInstant().toString());
                        row.put("lastSeen", rs.getTimestamp("last_seen") == null ? "" : rs.getTimestamp("last_seen").toInstant().toString());
                        return row;
                    }, since);
            if (fullLists) {
                var activeIds = new HashSet<String>();
                for (var row : users) activeIds.add((String) row.get("creatorId"));
                var allUsers = new ArrayList<>(users);
                allUsers.addAll(detail.recentRegisteredUsers(since, activeIds));
                users = allUsers;
            }
            body.put("users", users);
            // 创作次数：music_work 按创建时间统计周期内新增作品。
            body.put("creations", template.query(
                    "SELECT COUNT(*) c FROM music_work WHERE created_at >= ?",
                    (rs, n) -> rs.getLong("c"), since).stream().findFirst().orElse(0L));
            String rechargeSource = AnalyticsRechargeQueries.source(template);
            var recharge = new LinkedHashMap<String, Object>();
            var amountsByCurrency = new LinkedHashMap<String, BigDecimal>();
            long paidOrders = 0;
            long purchasedCredits = 0;
            BigDecimal legacyTotal = BigDecimal.ZERO;
            for (var currency : template.query(
                    "SELECT currency, COUNT(*) orders, COALESCE(SUM(amount),0) amount, COALESCE(SUM(credits),0) credits "
                            + "FROM " + rechargeSource + " r WHERE status='PAID' AND created_at >= ? GROUP BY currency",
                    (rs, n) -> {
                        var row = new LinkedHashMap<String, Object>();
                        row.put("currency", rs.getString("currency"));
                        row.put("orders", rs.getLong("orders"));
                        row.put("amount", rs.getBigDecimal("amount"));
                        row.put("credits", rs.getLong("credits"));
                        return row;
                    }, since)) {
                BigDecimal amount = (BigDecimal) currency.get("amount");
                amountsByCurrency.put((String) currency.get("currency"), amount);
                paidOrders += (long) currency.get("orders");
                purchasedCredits += (long) currency.get("credits");
                legacyTotal = legacyTotal.add(amount);
            }
            recharge.put("orders", paidOrders);
            recharge.put("credits", purchasedCredits);
            recharge.put("amount", legacyTotal.doubleValue());
            recharge.put("amountsByCurrency", amountsByCurrency);
            body.put("recharge", recharge);
            // 充值明细：周期内全部订单（含未支付/失败），关联身份表给出账号信息，按时间倒序。
            body.put("recharges", template.query(
                    "SELECT " + (fullLists ? "p.id, " : "") + "p.creator_id, p.package_id, p.amount, p.currency, p.credits, p.status, p.created_at,p.source, "
                            + "(SELECT s.country FROM site_event s WHERE s.creator_id=p.creator_id AND s.created_at<=p.created_at "
                            + "AND s.country IS NOT NULL AND s.country<>'' ORDER BY s.created_at DESC, s.id DESC LIMIT 1) visit_country, "
                            + "COALESCE(g.email, o.email) email, COALESCE(g.display_name, o.display_name, a.display_name) name, o.phone_masked, "
                            + "CASE WHEN g.creator_id IS NOT NULL THEN 'GOOGLE' WHEN o.email IS NOT NULL AND o.email <> '' THEN 'OIDC_EMAIL' "
                            + "WHEN o.creator_id IS NOT NULL THEN 'OIDC_PHONE' WHEN a.creator_id IS NOT NULL THEN 'AUTHING' ELSE 'GUEST' END account_type "
                            + "FROM " + rechargeSource + " p LEFT JOIN creator_google_identity g ON g.creator_id=p.creator_id "
                            + "LEFT JOIN creator_oidc_identity o ON o.creator_id=p.creator_id "
                            + "LEFT JOIN creator_authing_identity a ON a.creator_id=p.creator_id "
                            + "WHERE p.created_at >= ? ORDER BY p.created_at DESC" + (fullLists ? ", p.id DESC" : "") + listLimit,
                    (rs, n) -> {
                        var row = new LinkedHashMap<String, Object>();
                        row.put("creatorId", rs.getString("creator_id"));
                        row.put("accountType", rs.getString("account_type"));
                        row.put("name", rs.getString("name"));
                        row.put("email", rs.getString("email"));
                        row.put("phoneMasked", rs.getString("phone_masked"));
                        var visitCountry = rs.getString("visit_country");
                        row.put("country", visitCountry);
                        row.put("countryCode", visitCountry == null ? "" : AnalyticsDetailService.countryCode(visitCountry));
                        if (fullLists) row.put("orderId", rs.getString("id"));
                        row.put("packageId", rs.getString("package_id"));
                        row.put("source", rs.getString("source"));
                        row.put("amount", rs.getDouble("amount"));
                        row.put("currency", rs.getString("currency"));
                        row.put("credits", rs.getLong("credits"));
                        row.put("status", rs.getString("status"));
                        row.put("createdAt", rs.getTimestamp("created_at") == null ? "" : rs.getTimestamp("created_at").toInstant().toString());
                        return row;
                    }, since));
            // 国家分布：按埋点落库的派生国家聚合；排除匿名化哨兵值与未解析出国家的行。
            // country 仅存国家名（服务端离线 GeoIP 派生，不存原始 IP）。
            body.put("countries", template.query(
                    "SELECT country, COUNT(DISTINCT visitor_id) visitors, COUNT(*) hits "
                            + "FROM site_event WHERE created_at >= ? AND country IS NOT NULL AND " + REAL_VISITOR_PREDICATE
                            + " GROUP BY country ORDER BY visitors DESC, country ASC" + listLimit,
                    (rs, n) -> {
                        var row = new LinkedHashMap<String, Object>();
                        var country = rs.getString("country");
                        row.put("country", country);
                        if (fullLists) row.put("countryCode", AnalyticsDetailService.countryCode(country));
                        row.put("visitors", rs.getLong("visitors"));
                        row.put("hits", rs.getLong("hits"));
                        return row;
                    }, since));
        } catch (RuntimeException e) {
            // 查询异常时清掉已写入的半份指标：error 与数据互斥，前端才能正确显示「数据不可用」。
            body.keySet().removeIf(key -> !Set.of("allowed", "days").contains(key));
            body.put("error", "QUERY_FAILED");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    /**
     * 页面下钻：某个页面上每个登录用户的停留明细。
     * 权限判定与 summary 完全一致；非白名单账号即使直接调接口也只拿到 allowed=false。
     */
    @GetMapping("/page-users")
    public ResponseEntity<Map<String, Object>> pageUsers(@RequestParam String pagePath,
                                                         @RequestParam(defaultValue = "30") int days) {
        var body = new LinkedHashMap<String, Object>();
        body.put("allowed", false);
        if (!allowed(currentCreatorId())) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        }
        var clean = pagePath == null ? "" : pagePath.trim();
        if (clean.isEmpty() || clean.length() > 512 || !clean.startsWith("/")) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        int window = Math.max(1, Math.min(days, 90));
        body.put("allowed", true);
        body.put("days", window);
        body.put("pagePath", clean);
        try {
            body.put("users", detail.pageDwell(clean, Instant.now().minus(window, ChronoUnit.DAYS)));
        } catch (RuntimeException e) {
            body.put("users", List.of());
            body.put("error", "QUERY_FAILED");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    /** 已验证账号查询独立于访问埋点，只向看板白名单开放，并且只返回掩码。 */
    @GetMapping("/phone-users")
    public ResponseEntity<Map<String, Object>> phoneUsers(@RequestParam String suffix) {
        if (!allowed(currentCreatorId())) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("allowed", false));
        }
        if (suffix == null || !suffix.matches("[0-9]{4}")) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                    "allowed", true, "users", detail.phoneUsers(suffix)));
        } catch (RuntimeException e) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                    "allowed", true, "error", "QUERY_FAILED"));
        }
    }

    @GetMapping("/country-users")
    public ResponseEntity<Map<String, Object>> countryUsers(@RequestParam String country,
                                                            @RequestParam(defaultValue = "30") int days) {
        if (!allowed(currentCreatorId())) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("allowed", false));
        }
        if (country == null || country.isBlank() || country.length() > 128) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        int window = Math.max(1, Math.min(days, 90));
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                    "allowed", true, "users", detail.countryUsers(country, Instant.now().minus(window, ChronoUnit.DAYS))));
        } catch (RuntimeException e) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                    "allowed", true, "error", "QUERY_FAILED"));
        }
    }

    /** 用户下钻：某个用户在各页面的停留；权限与其它看板接口一致。 */
    @GetMapping("/user-pages")
    public ResponseEntity<Map<String, Object>> userPages(@RequestParam String creatorId,
                                                         @RequestParam(defaultValue = "30") int days) {
        var body = new LinkedHashMap<String, Object>();
        body.put("allowed", false);
        if (!allowed(currentCreatorId())) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        }
        var clean = creatorId == null ? "" : creatorId.trim();
        if (!clean.matches("[A-Za-z0-9-]{8,36}")) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        int window = Math.max(1, Math.min(days, 90));
        body.put("allowed", true);
        body.put("days", window);
        body.put("creatorId", clean);
        try {
            body.put("pages", detail.userPages(clean, Instant.now().minus(window, ChronoUnit.DAYS)));
        } catch (RuntimeException e) {
            body.put("pages", List.of());
            body.put("error", "QUERY_FAILED");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static Map<String, Object> map(long pv, long pageviews, long uv, long sessions, long avg, long total) {
        var row = new LinkedHashMap<String, Object>();
        row.put("pv", pv);
        row.put("pageviews", pageviews);
        row.put("uv", uv);
        row.put("sessions", sessions);
        row.put("avgDurationMs", avg);
        row.put("totalDurationMs", total);
        return row;
    }
}
