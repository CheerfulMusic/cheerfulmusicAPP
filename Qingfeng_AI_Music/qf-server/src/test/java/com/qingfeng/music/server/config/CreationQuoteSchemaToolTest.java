package com.qingfeng.music.server.config;

import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="QF_QUICK_MYSQL_TEST_PORT",matches="57346")
class CreationQuoteSchemaToolTest {
    @Test void verifiesReadOnlyThenMigratesAndRepeatsWithoutRewritingTheExistingHistory() throws Exception {
        fixture((config,name,uuid)->{
            assertEquals(false,CreationQuoteSchemaTool.execute(config,name,uuid,57346,false).get("applied"));
            try(var connection=connect(config);var statement=connection.createStatement();var row=statement.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='creation_quote'")) {row.next();assertEquals(0,row.getInt(1));}
            assertEquals(1,CreationQuoteSchemaTool.execute(config,name,uuid,57346,true).get("migrationsExecuted"));
            assertEquals(0,CreationQuoteSchemaTool.execute(config,name,uuid,57346,true).get("migrationsExecuted"));
            try(var connection=connect(config);var statement=connection.createStatement()) {
                statement.executeQuery("SELECT c.id FROM creation_quote c JOIN quick_creation q ON q.quote_id=c.id AND q.work_id=c.work_id AND c.quick_flow=q.id JOIN creation_quote_use u ON u.quote_id=c.id LIMIT 1").close();
            }
        });
    }
    @Test void wrongServerIdentityBlocksBeforeAnyQuoteTableIsCreated() throws Exception {
        fixture((config,name,uuid)->{
            assertThrows(IllegalStateException.class,()->CreationQuoteSchemaTool.execute(config,name,UUID.randomUUID().toString(),57346,true));
            assertThrows(IllegalStateException.class,()->CreationQuoteSchemaTool.execute(config,name,uuid,3306,true));
            try(var connection=connect(config);var statement=connection.createStatement();var row=statement.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='creation_quote'")) {row.next();assertEquals(0,row.getInt(1));}
        });
    }
    private interface Check {void run(Properties config,String name,String uuid) throws Exception;}
    private static Connection connect(Properties config) throws SQLException {return DriverManager.getConnection(config.getProperty("spring.datasource.url"),"root","");}
    private static void fixture(Check check) throws Exception {
        String name="qf_quote_release_"+UUID.randomUUID().toString().replace("-","");
        String address="jdbc:mysql://127.0.0.1:57346/";
        try(var admin=DriverManager.getConnection(address+"mysql?useSSL=false&allowPublicKeyRetrieval=true","root","");var statement=admin.createStatement()) {
            try(var row=statement.executeQuery("SELECT @@port,@@bind_address")){assertTrue(row.next());assertEquals(57346,row.getInt(1));assertEquals("127.0.0.1",row.getString(2));}
            statement.execute("CREATE DATABASE `"+name+"` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            try {
                var config=new Properties();config.setProperty("spring.datasource.url",address+name+"?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC");config.setProperty("spring.datasource.username","root");
                Flyway.configure().dataSource(config.getProperty("spring.datasource.url"),"root","").target("62").cleanDisabled(true).load().migrate();
                statement.execute("ALTER DATABASE `"+name+"` COLLATE utf8mb4_0900_ai_ci");
                String uuid;try(var row=statement.executeQuery("SELECT @@server_uuid")){row.next();uuid=row.getString(1);}
                check.run(config,name,uuid);
            } finally {statement.execute("DROP DATABASE `"+name+"`");}
        }
    }
}
