package com.qingfeng.music.server.operations;

import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfSystemProperty(named="qf.entitlements.mysql",matches="true")
class UserEntitlementOperationsMySqlTest extends UserEntitlementOperationsTest {
    @Override protected DataSource source() {
        String expected=System.getProperty("qf.entitlements.mysql-uuid","");
        if(expected.isBlank())throw new IllegalStateException("An explicit isolated MySQL UUID is required");
        String address="jdbc:mysql://127.0.0.1:57267/",options="?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        var admin=new JdbcTemplate(new DriverManagerDataSource(address+options,"root",""));
        if(!expected.equals(admin.queryForObject("SELECT @@server_uuid",String.class))||!"8.0.46".equals(admin.queryForObject("SELECT VERSION()",String.class)))
            throw new IllegalStateException("Only the disposable local MySQL 8.0.46 is permitted");
        String schema="ops_entitlements_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        return new DriverManagerDataSource(address+schema+options,"root","");
    }
}
