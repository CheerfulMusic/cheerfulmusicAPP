package com.qingfeng.music.server.payment;

import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** Repeats allocation and concurrency contracts against the identity-checked local MySQL cohort. */
@EnabledIfEnvironmentVariable(named="QF_QUICK_MYSQL_TEST_PORT", matches="57346")
class DistributionPaymentFinanceMySqlTest extends DistributionPaymentFinanceTest {
    @Override protected DataSource isolatedSource() {
        String url = "jdbc:mysql://127.0.0.1:57346/";
        String options = "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        var bootstrap = new JdbcTemplate(new DriverManagerDataSource(url + options, "root", ""));
        String uuid = System.getenv("QF_EXECUTION_MYSQL_TEST_UUID");
        assertNotNull(uuid);
        assertEquals(uuid, bootstrap.queryForObject("SELECT @@server_uuid", String.class));
        assertEquals("REPEATABLE-READ", bootstrap.queryForObject("SELECT @@transaction_isolation", String.class));
        String schema = "qf_refund_allocation_" + UUID.randomUUID().toString().replace("-", "");
        bootstrap.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4");
        return new DriverManagerDataSource(url + schema + options, "root", "");
    }
}
