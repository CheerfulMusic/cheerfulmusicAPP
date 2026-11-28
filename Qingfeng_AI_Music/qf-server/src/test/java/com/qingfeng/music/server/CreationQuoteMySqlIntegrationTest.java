package com.qingfeng.music.server;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** A new schema on the disposable Quick MySQL fixture. */
@EnabledIfEnvironmentVariable(named="QF_QUICK_MYSQL_TEST_PORT",matches="57[0-9]{3}")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:mysql://127.0.0.1:${QF_QUICK_MYSQL_TEST_PORT}/qf_creation_quote_test?serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false&createDatabaseIfNotExist=true",
    "spring.datasource.username=root","spring.datasource.password=","spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
    "spring.flyway.target=62","spring.sql.init.mode=always",
    "spring.sql.init.schema-locations=classpath:db/test/audio_version_annotations.sql,classpath:db/test/music_capacity_activate_empty_ledger.sql",
    "qingfeng.credits.writer-fence.enabled=true","qingfeng.credits.writer-fence.expected-database=qf_creation_quote_test",
    "qingfeng.credits.writer-fence.expected-port=${QF_QUICK_MYSQL_TEST_PORT}","qingfeng.credits.enabled=true","qingfeng.credits.music-cost=5",
    "qingfeng.generation.enabled=true","qingfeng.lyrics.enabled=true","qingfeng.quick.accept-enabled=true",
    "qingfeng.quick.scheduler-enabled=false","qingfeng.invite.enabled=false"})
@ActiveProfiles("test")
class CreationQuoteMySqlIntegrationTest extends CreationQuoteIntegrationTest {
    @org.springframework.test.context.DynamicPropertySource
    static void checkFixture(org.springframework.test.context.DynamicPropertyRegistry properties) {
        String port=System.getenv("QF_QUICK_MYSQL_TEST_PORT");
        if (port==null || !port.matches("57[0-9]{3}")) throw new IllegalStateException("Dedicated test port required");
        var url="jdbc:mysql://127.0.0.1:"+port+"/qf_creation_quote_test?serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false&createDatabaseIfNotExist=true";
        var jdbc=new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(url,"root",""));
        org.junit.jupiter.api.Assertions.assertEquals("qf_creation_quote_test",jdbc.queryForObject("SELECT DATABASE()",String.class));
        org.junit.jupiter.api.Assertions.assertEquals("127.0.0.1",jdbc.queryForObject("SELECT @@bind_address",String.class));
        org.junit.jupiter.api.Assertions.assertEquals(Integer.valueOf(port),jdbc.queryForObject("SELECT @@port",Integer.class));
        org.junit.jupiter.api.Assertions.assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()",Integer.class));
    }
}
