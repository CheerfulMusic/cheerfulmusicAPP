package com.qingfeng.music.server.config;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@EnabledIfEnvironmentVariable(named="QF_EXECUTION_MYSQL_TEST_PORT",matches="57[0-9]{3}")
@SpringBootTest(properties={"spring.datasource.url=jdbc:mysql://127.0.0.1:${QF_EXECUTION_MYSQL_TEST_PORT}/qf_execution_concurrency_test?serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false",
        "spring.datasource.username=root","spring.datasource.password=","spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver"})
@ActiveProfiles("test")
class MusicAccountRateLimitMySqlTest extends MusicAccountRateLimitIntegrationTest {
    @org.springframework.beans.factory.annotation.Autowired com.qingfeng.music.infrastructure.persistence.generation.ExecutionMapper mapper;
    @org.springframework.beans.factory.annotation.Autowired org.springframework.transaction.support.TransactionTemplate transactions;

    @org.junit.jupiter.api.Test void databaseLeaseClockRemainsAnInstantAcrossDifferentSessionTimeZones() {
        transactions.executeWithoutResult(tx -> {
            String original=db.queryForObject("SELECT @@session.time_zone",String.class);
            try {
                for(String zone:java.util.List.of("-07:00","+00:00","+08:00")) {
                    db.update("SET SESSION time_zone=?",zone);
                    var before=java.time.Instant.now();
                    var measured=mapper.databaseNow();
                    var after=java.time.Instant.now();
                    org.junit.jupiter.api.Assertions.assertFalse(measured.isBefore(before.minusMillis(100)),zone);
                    org.junit.jupiter.api.Assertions.assertFalse(measured.isAfter(after.plusMillis(100)),zone);
                    org.junit.jupiter.api.Assertions.assertEquals(0,measured.getNano()%1000);
                }
            } finally {db.update("SET SESSION time_zone=?",original);}
        });
    }
}
