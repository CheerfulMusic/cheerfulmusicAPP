package com.qingfeng.music.server.tracing;

import java.lang.reflect.*;
import java.sql.*;
import java.util.Locale;
import java.util.HexFormat;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DelegatingDataSource;

@Configuration(proxyBeanMethods = false)
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("${qingfeng.tracing.enabled:false} && !${qingfeng.observability.enabled:false}")
class TraceDataSourceConfiguration {
    private static final byte[] FINGERPRINT_KEY = new byte[32];
    static { new SecureRandom().nextBytes(FINGERPRINT_KEY); }
    private static final java.util.regex.Pattern COMMENTS = java.util.regex.Pattern.compile("(?s)/\\*.*?\\*/|--[^\\r\\n]*");
    private static final java.util.regex.Pattern STRINGS = java.util.regex.Pattern.compile("'(?:''|[^'])*'");
    private static final java.util.regex.Pattern NUMBERS = java.util.regex.Pattern.compile("\\b[0-9]+(?:\\.[0-9]+)?\\b");
    private static final java.util.regex.Pattern SPACES = java.util.regex.Pattern.compile("\\s+");
    private static final StackWalker WALKER = StackWalker.getInstance();
    // Cache keys are keyed hashes, never raw SQL. Bounded globally; eviction changes no results.
    private static final int CACHE_LIMIT = 1024;
    private static final java.util.concurrent.ConcurrentMap<String, String> FINGERPRINTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final ThreadLocal<Mac> MAC = ThreadLocal.withInitial(() -> {
        try { var mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(FINGERPRINT_KEY, "HmacSHA256")); return mac; }
        catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    });
    @Bean static BeanPostProcessor tracingDataSourcePostProcessor() {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean, String name) throws BeansException {
                if (!(bean instanceof DataSource source)) return bean;
                return new DelegatingDataSource(source) {
                    @Override public Connection getConnection() throws SQLException { return wrap(super.getConnection()); }
                    @Override public Connection getConnection(String username, String password) throws SQLException { return wrap(super.getConnection(username, password)); }
                };
            }
        };
    }
    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); } catch (InvocationTargetException e) { throw e.getCause(); }
    }
    static Connection wrap(Connection connection) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            Object result = invoke(connection, method, args);
            if (result instanceof Statement statement && (method.getName().equals("prepareStatement") || method.getName().equals("prepareCall") || method.getName().equals("createStatement"))) {
                String template = args != null && args.length > 0 && args[0] instanceof String sql ? sql : null;
                Class<?> type = statement instanceof CallableStatement ? CallableStatement.class : statement instanceof PreparedStatement ? PreparedStatement.class : Statement.class;
                return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, a) -> {
                    if (!m.getName().startsWith("execute")) return invoke(statement, m, a);
                    TraceContext context = TraceContext.CURRENT.get();
                    if (context == null || context.saturated()) return invoke(statement, m, a);
                    String sql = template != null ? template : a != null && a.length > 0 && a[0] instanceof String s ? s : "";
                    String label;
                    try { label = operation(sql) + " #" + fingerprint(sql) + " " + source(); }
                    catch (RuntimeException ignored) { label = "SQL #unavailable unknown"; }
                    long start = System.nanoTime(); boolean success = false;
                    try { Object value = invoke(statement, m, a); success = true; return value; }
                    finally { try { context.sql(label, start, success); } catch (RuntimeException ignored) { } }
                });
            }
            return result;
        });
    }
    private static String operation(String sql) {
        String cleaned = sql.stripLeading().toUpperCase(Locale.ROOT);
        for (String verb : new String[]{"SELECT", "INSERT", "UPDATE", "DELETE", "CALL", "MERGE"})
            if (cleaned.startsWith(verb + " ") || cleaned.startsWith(verb + "\n")) return verb;
        return "SQL";
    }
    static String fingerprint(String sql) {
        try {
            Mac mac = MAC.get();
            String key = HexFormat.of().formatHex(mac.doFinal(sql.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            String cached = FINGERPRINTS.get(key);
            if (cached != null) return cached;
            String normalized = SPACES.matcher(NUMBERS.matcher(STRINGS.matcher(COMMENTS.matcher(sql).replaceAll(" ")).replaceAll("?")).replaceAll("?")).replaceAll(" ").trim().toUpperCase(Locale.ROOT);
            String value = HexFormat.of().formatHex(mac.doFinal(normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 16);
            if (FINGERPRINTS.size() < CACHE_LIMIT) synchronized (FINGERPRINTS) {
                if (FINGERPRINTS.size() < CACHE_LIMIT) FINGERPRINTS.putIfAbsent(key, value);
            }
            return value;
        } catch (RuntimeException ignored) { return "unavailable"; }
    }
    private static String source() {
        return WALKER.walk(frames -> frames
                .filter(frame -> frame.getClassName().startsWith("com.qingfeng.music.") && !frame.getClassName().startsWith("com.qingfeng.music.server.tracing."))
                .findFirst().map(frame -> frame.getClassName() + "." + frame.getMethodName()).orElse("unknown"));
    }
}
