package com.qingfeng.music.server.observability;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.support.TransactionTemplate;
import io.opentelemetry.api.trace.*;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticAuthorizationsTest {
    @Test void grantsAndTaskContextSurviveAnotherInstanceAndRollbackAtomically()throws Exception{
        var source=new DriverManagerDataSource("jdbc:h2:mem:diag_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);jdbc.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");jdbc.update("INSERT INTO creator VALUES ('owner')");
        try(var connection=source.getConnection()){ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V61__diagnostic_control_metadata.sql"));}
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        var first=new DiagnosticAuthorizations(jdbc,tx);var other=new DiagnosticAuthorizations(jdbc,tx);
        var grant=first.grant("owner");assertEquals(grant.subject(),other.authorize("owner",grant.token()).orElseThrow());
        var span=Span.wrap(SpanContext.create("11111111111111111111111111111111","2222222222222222",TraceFlags.getSampled(),TraceState.getDefault()));
        try(var parent=span.makeCurrent();var scope=DiagnosticScope.authorized(grant.subject())){
            tx.executeWithoutResult(status->{first.saveTask("rolled-back");status.setRollbackOnly();});
            assertTrue(other.task("rolled-back").isEmpty());
            tx.executeWithoutResult(status->first.saveTask("committed"));
            assertEquals("00-11111111111111111111111111111111-2222222222222222-01",other.task("committed").orElseThrow().traceparent());
            other.revoke("owner");
            tx.executeWithoutResult(status->first.saveTask("late"));
        }
        assertTrue(first.task("committed").isEmpty());assertTrue(first.task("late").isEmpty());assertTrue(first.authorize("owner",grant.token()).isEmpty());
        assertFalse(first.visible(grant.subject()));assertTrue(first.visibleSubjects().isEmpty());
    }
}
