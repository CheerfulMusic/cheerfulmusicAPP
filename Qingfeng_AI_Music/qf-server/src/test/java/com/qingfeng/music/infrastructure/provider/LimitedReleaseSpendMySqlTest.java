package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.server.config.LimitedSupplierBudget;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="qf.ai.isolated-mysql-uuid", matches="[a-fA-F0-9-]{36}")
class LimitedReleaseSpendMySqlTest {
    private static final URI OPENAI = URI.create("https://api.openai.com/v1/responses");
    private static final String TEXT = """
        {"model":"gpt-6.1-sol","input":[{"role":"user","content":"test"}],"max_output_tokens":8000}
        """;
    private static final String SONG = """
        {"model":"ai-music-api/generate","input":{"model":"V6"}}
        """;

    static DriverManagerDataSource source(String schema) {
        String port = System.getenv("QF_EXECUTION_MYSQL_TEST_PORT");
        if (port == null || !port.matches("57[0-9]{3}") || !schema.matches("(?:mysql|qf_ai_capacity_[0-9]+)"))
            throw new IllegalArgumentException("Fresh loopback fixture required");
        return new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/"+schema+
                "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&useSSL=false&allowPublicKeyRetrieval=true", "root", "");
    }

    static void identity(JdbcTemplate db) {
        assertEquals(System.getProperty("qf.ai.isolated-mysql-uuid"),db.queryForObject("SELECT @@server_uuid",String.class));
    }

    @Configuration(proxyBeanMethods=false)
    @Import(LimitedSupplierBudget.class)
    public static class ProcessConfig {
        @Bean DriverManagerDataSource dataSource(Environment env) { return source(env.getRequiredProperty("schema")); }
        @Bean JdbcTemplate jdbcTemplate(DriverManagerDataSource source) {
            var db = new JdbcTemplate(source); identity(db); return db;
        }
        @Bean DataSourceTransactionManager transactions(DriverManagerDataSource source) { return new DataSourceTransactionManager(source); }
    }

    // Each child exits completely. All application roles start the packaged Boot environment processor.
    public static void main(String... args) {
        var app = new SpringApplication(ProcessConfig.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        try (var context=app.run(args)) {
            var env=context.getEnvironment();
            assertEquals("20",env.getProperty("qingfeng.usage.music.daily-global"));
            assertEquals("false",env.getProperty("qingfeng.paypal.accepting-new-orders"));
            assertEquals("false",env.getProperty("qingfeng.stripe.accepting-new-orders"));
            assertEquals("",env.getProperty("qingfeng.paypal.canary-owner-ids"));
            assertEquals("false",env.getProperty("qingfeng.distribution.accepting-new-payments"));
            assertEquals("true",env.getProperty("qingfeng.paypal.enabled"));
            boolean music=env.getRequiredProperty("music",Boolean.class);
            String wire=LimitedSupplierSpend.wireText(OPENAI,TEXT);
            assertEquals("default",new tools.jackson.databind.ObjectMapper().readTree(wire).path("service_tier").asText());
            assertEquals(LimitedSupplierSpend.CLOSED,assertThrows(DomainException.class,()->LimitedSupplierSpend.wireText(
                    OPENAI,TEXT.replace("8000","8000,\"service_tier\":\"priority\""))).code());
            for (int i=0;i<10;i++) {
                try {
                    if (music) LimitedSupplierSpend.music("V6",SONG);
                    else LimitedSupplierSpend.text(OPENAI,wire);
                } catch (DomainException e) { assertEquals(LimitedSupplierSpend.LIMIT,e.code()); }
            }
            assertEquals(LimitedSupplierSpend.CLOSED,assertThrows(DomainException.class,LimitedSupplierSpend::unlisted).code());
            assertEquals(LimitedSupplierSpend.CLOSED,assertThrows(DomainException.class,
                    () -> LimitedSupplierSpend.text(OPENAI,TEXT.replace("gpt-6.1-sol","gpt-6.2-sol"))).code());
        }
    }

    Process process(String schema, String role, boolean music) throws Exception {
        var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Xmx140m","-Dqf.ai.isolated-mysql-uuid="+System.getProperty("qf.ai.isolated-mysql-uuid"),
                "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),getClass().getName(),
                "--schema="+schema,"--music="+music,"--spring.profiles.active=mysql,"+role,
                "--qingfeng.usage.music.daily-global=-1","--qingfeng.paypal.enabled=true",
                "--qingfeng.paypal.accepting-new-orders=true","--qingfeng.stripe.accepting-new-orders=true",
                "--qingfeng.paypal.canary-owner-ids=synthetic-old-canary");
        builder.environment().put("QF_SINGER_LIMITED","true");
        return builder.redirectErrorStream(true).start();
    }

    private void successful(Process process) throws Exception {
        assertTrue(process.waitFor(45,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),()->{
            try { return new String(process.getInputStream().readAllBytes()); }
            catch (Exception e) { return e.toString(); }
        });
    }

    @Test void twoRolesCompeteThenRestartAgainstTheSameUtcDailyBalance() throws Exception {
        var system=new JdbcTemplate(source("mysql")); identity(system);
        String schema="qf_ai_capacity_"+System.currentTimeMillis();
        system.execute("CREATE DATABASE "+schema);
        var db=new JdbcTemplate(source(schema)); identity(db);
        String v59=new String(new org.springframework.core.io.ClassPathResource(
                "db/migration/V59__ai_capacity_queue.sql").getInputStream().readAllBytes());
        db.execute(v59.substring(v59.indexOf("CREATE TABLE ai_capacity_model_usage")).strip().replaceFirst(";$",""));
        var first=process(schema,"api",false);
        var second=process(schema,"worker",false);
        try { successful(first); successful(second); }
        finally { first.destroyForcibly(); second.destroyForcibly(); }
        String balances="SELECT requests,tokens FROM ai_capacity_model_usage WHERE period_kind='USCENT'";
        assertEquals(List.of(16L,480L),db.queryForObject(balances,(r,i)->List.of(r.getLong(1),r.getLong(2))));
        successful(process(schema,"worker",true));
        successful(process(schema,"api",true));
        assertEquals(List.of(19L,498L),db.queryForObject(balances,(r,i)->List.of(r.getLong(1),r.getLong(2))));
        System.out.println("limited shared spend: initial 16/20 lyric wires reserved USD 4.80; two new role JVMs admitted 3/20 KIE wires; final 19 wires USD 4.98 <= USD 5.00");
    }
}
