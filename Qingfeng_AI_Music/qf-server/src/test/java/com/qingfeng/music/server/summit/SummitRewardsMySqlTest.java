package com.qingfeng.music.server.summit;

import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

@EnabledIfSystemProperty(named="qf.summit.rewards.mysql", matches="true")
class SummitRewardsMySqlTest extends SummitRewardsTest {
    @Override
    protected DataSource source() {
        String expected = System.getProperty("qf.summit.rewards.mysql-uuid", "");
        if (expected.isBlank()) throw new IllegalStateException("An isolated MySQL UUID is required");
        String address = "jdbc:mysql://127.0.0.1:57266/";
        String options = "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        var admin = new JdbcTemplate(new DriverManagerDataSource(address + options, "root", ""));
        if (!expected.equals(admin.queryForObject("SELECT @@server_uuid", String.class)))
            throw new IllegalStateException("MySQL does not match the isolated acceptance instance");
        String schema = "summit_rewards_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        return new DriverManagerDataSource(address + schema + options, "root", "");
    }

    @Override
    protected void initializeSchema(DataSource source) {
        Flyway.configure().dataSource(source).locations("classpath:db/migration").target("44").load().migrate();
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V62__summit_check_in.sql"),
                new ClassPathResource("db/migration/V66__summit_panda_rewards.sql"),
                new ClassPathResource("db/operations/V1__editorial.sql"),
                new ClassPathResource("db/operations/V7__employee_rbac.sql"),
                new ClassPathResource("db/operations/V8__employee_passwords.sql"),
                new ClassPathResource("db/operations/V9__summit_reward_permission.sql")).execute(source);
    }
}
