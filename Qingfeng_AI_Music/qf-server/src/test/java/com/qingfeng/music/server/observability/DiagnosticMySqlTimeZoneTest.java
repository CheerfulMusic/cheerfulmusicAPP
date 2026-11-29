package com.qingfeng.music.server.observability;

import com.qingfeng.music.identity.application.IdentityService;
import com.qingfeng.music.infrastructure.persistence.identity.*;
import java.sql.*;
import java.util.UUID;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="QF_OBSERVABILITY_MYSQL_URL",matches="jdbc:mysql://127\\.0\\.0\\.1:13361/qf_observability_isolation\\?.*")
class DiagnosticMySqlTimeZoneTest {
    @ParameterizedTest @ValueSource(strings={"+00:00","+08:00","-07:00"})
    void grantExpiryAndRevocationUseTheSameDatabaseClockAsTheSessionJoin(String zone) throws Exception {
        String address=System.getenv("QF_OBSERVABILITY_MYSQL_URL");
        try(var connection=DriverManager.getConnection(address,"qf_isolation",System.getenv("QF_OBSERVABILITY_MYSQL_PASSWORD"))) {
            assertEquals("qf_observability_isolation",connection.getCatalog());
            var source=new SingleConnectionDataSource(connection,true);var jdbc=new JdbcTemplate(source);
            jdbc.execute("SET SESSION time_zone='"+zone+"'");
            String owner=UUID.randomUUID().toString(),session=UUID.randomUUID().toString().replace("-","")+"s".repeat(11);
            var grants=new DiagnosticAuthorizations(jdbc,new TransactionTemplate(new DataSourceTransactionManager(source)));
            try {
                jdbc.update("INSERT INTO creator(id,created_at) VALUES (?,CURRENT_TIMESTAMP)",owner);
                jdbc.update("INSERT INTO creator_session(token_hash,creator_id,expires_at) VALUES (?,?,TIMESTAMPADD(DAY,1,CURRENT_TIMESTAMP))",DiagnosticAuthorizations.hash(session),owner);
                var grant=grants.grant(owner);
                long lifetime=jdbc.queryForObject("SELECT TIMESTAMPDIFF(SECOND,CURRENT_TIMESTAMP(6),expires_at) FROM diagnostic_authorization WHERE subject_id=?",Long.class,grant.subject());
                assertTrue(lifetime>=86395&&lifetime<=86400,"Grant must expire in 24 real hours");
                var factory=new SqlSessionFactoryBean();factory.setDataSource(source);
                var config=new org.apache.ibatis.session.Configuration();config.setMapUnderscoreToCamelCase(true);config.addMapper(IdentityMapper.class);factory.setConfiguration(config);
                try(var sql=factory.getObject().openSession(true)) {
                    var identity=new IdentityService(new MyBatisIdentityRepository(sql.getMapper(IdentityMapper.class)),null);
                    assertEquals(grant.subject(),identity.resolveForDiagnostics(session,grant.token()).orElseThrow().subjectId());
                    jdbc.update("UPDATE diagnostic_authorization SET expires_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE subject_id=?",grant.subject());
                    assertTrue(grants.authorize(owner,grant.token()).isEmpty());
                    assertNull(identity.resolveForDiagnostics(session,grant.token()).orElseThrow().subjectId());
                }
                grants.revoke(owner);
                long purge=jdbc.queryForObject("SELECT TIMESTAMPDIFF(SECOND,CURRENT_TIMESTAMP(6),purge_after) FROM diagnostic_authorization WHERE subject_id=?",Long.class,grant.subject());
                assertTrue(purge>=89995&&purge<=90000,"Purge confirmation must wait 25 real hours");
            } finally {
                jdbc.update("DELETE FROM diagnostic_task_context WHERE subject_id IN (SELECT subject_id FROM diagnostic_authorization WHERE creator_id=?)",owner);
                jdbc.update("DELETE FROM diagnostic_authorization WHERE creator_id=?",owner);
                jdbc.update("DELETE FROM creator_session WHERE creator_id=?",owner);
                jdbc.update("DELETE FROM creator WHERE id=?",owner);
            }
        }
    }
}
