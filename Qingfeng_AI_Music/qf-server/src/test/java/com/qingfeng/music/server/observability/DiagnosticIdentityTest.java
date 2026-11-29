package com.qingfeng.music.server.observability;

import com.qingfeng.music.identity.application.IdentityService;
import com.qingfeng.music.infrastructure.persistence.identity.*;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticIdentityTest {
    @Test void sessionJoinCannotUseAnotherAccountsGrantOrARevokedGrant()throws Exception{
        var data=new DriverManagerDataSource("jdbc:h2:mem:identity_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(data);
        jdbc.execute("CREATE TABLE creator_session(token_hash VARCHAR(64) PRIMARY KEY,creator_id VARCHAR(36),expires_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE diagnostic_authorization(subject_id VARCHAR(36),token_hash VARCHAR(64),creator_id VARCHAR(36),expires_at TIMESTAMP,revoked_at TIMESTAMP)");
        String session="s".repeat(43),grant=UUID.randomUUID().toString()+UUID.randomUUID();
        jdbc.update("INSERT INTO creator_session VALUES(?,?,?)",DiagnosticAuthorizations.hash(session),"owner",Timestamp.from(Instant.now().plusSeconds(60)));
        jdbc.update("INSERT INTO diagnostic_authorization VALUES(?,?,?,?,NULL)","subject",DiagnosticAuthorizations.hash(grant),"other",Timestamp.from(Instant.now().plusSeconds(60)));
        var factory=new SqlSessionFactoryBean();factory.setDataSource(data);
        var configuration=new org.apache.ibatis.session.Configuration();configuration.setMapUnderscoreToCamelCase(true);configuration.addMapper(IdentityMapper.class);factory.setConfiguration(configuration);
        try(var sql=factory.getObject().openSession()){
            var service=new IdentityService(new MyBatisIdentityRepository(sql.getMapper(IdentityMapper.class)),null);
            var wrongOwner=service.resolveForDiagnostics(session,grant).orElseThrow();assertEquals("owner",wrongOwner.creatorId());assertNull(wrongOwner.subjectId());
            jdbc.update("UPDATE diagnostic_authorization SET creator_id='owner'");assertEquals("subject",service.resolveForDiagnostics(session,grant).orElseThrow().subjectId());
            jdbc.update("UPDATE diagnostic_authorization SET revoked_at=CURRENT_TIMESTAMP");assertNull(service.resolveForDiagnostics(session,grant).orElseThrow().subjectId());
            assertTrue(service.resolveForDiagnostics("invalid",grant).isEmpty());
        }
    }
}
