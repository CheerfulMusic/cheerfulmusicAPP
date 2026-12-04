package com.qingfeng.music.server.config;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@EnabledIfEnvironmentVariable(named="QF_EXECUTION_MYSQL_TEST_PORT",matches="57[0-9]{3}")
@SpringBootTest(properties={"spring.datasource.url=jdbc:mysql://127.0.0.1:${QF_EXECUTION_MYSQL_TEST_PORT}/qf_execution_concurrency_test?serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false",
        "spring.datasource.username=root","spring.datasource.password=","spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver"})
@ActiveProfiles("test")
class MusicAccountRateLimitMySqlTest extends MusicAccountRateLimitIntegrationTest {}
