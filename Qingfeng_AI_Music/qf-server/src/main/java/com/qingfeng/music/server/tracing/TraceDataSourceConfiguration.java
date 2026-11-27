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
@ConditionalOnProperty(name = "qingfeng.tracing.enabled", havingValue = "true")
class TraceDataSourceConfiguration {
    private static final byte[] FINGERPRINT_KEY = new byte[32];
    static { new SecureRandom().nextBytes(FINGERPRINT_KEY); }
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
                    if (context == null) return invoke(statement, m, a);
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
    private static String fingerprint(String sql) {
        try {
            String normalized = sql.replaceAll("(?s)/\\*.*?\\*/|--[^\\r\\n]*", " ")
                    .replaceAll("'(?:''|[^'])*'", "?")
                    .replaceAll("\\b[0-9]+(?:\\.[0-9]+)?\\b", "?")
                    .replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(FINGERPRINT_KEY, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 16);
        } catch (Exception ignored) { return "unavailable"; }
    }
    private static String source() {
        return StackWalker.getInstance().walk(frames -> frames
                .filter(frame -> frame.getClassName().startsWith("com.qingfeng.music.") && !frame.getClassName().startsWith("com.qingfeng.music.server.tracing."))
                .findFirst().map(frame -> frame.getClassName() + "." + frame.getMethodName()).orElse("unknown"));
    }
}
