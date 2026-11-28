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
    @Test void revocationDuringRemoteSearchCannotReturnTheFormerUsersRecords()throws Exception{
        var source=new DriverManagerDataSource("jdbc:h2:mem:race_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");var jdbc=new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");jdbc.update("INSERT INTO creator VALUES ('owner')");
        try(var connection=source.getConnection()){ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/observability/V1__diagnostic_control_metadata.sql"));}
        var grants=new DiagnosticAuthorizations(jdbc,new TransactionTemplate(new DataSourceTransactionManager(source)));var grant=grants.grant("owner");
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);var json=new tools.jackson.databind.ObjectMapper();
        server.createContext("/",exchange->{
            java.util.Map<String,Object> response;
            if(exchange.getRequestURI().getPath().endsWith("point_in_time"))response=java.util.Map.of("pit_id","race-pit");
            else{
                grants.revoke("owner");
                var document=java.util.Map.of("traceId","11111111111111111111111111111111","spanId","1111111111111111","startTime",java.time.Instant.now().toString(),ObservationSearch.SUBJECT,grant.subject());
                response=java.util.Map.of("hits",java.util.Map.of("total",java.util.Map.of("value",1),"hits",java.util.List.of(java.util.Map.of("_source",document,"sort",java.util.List.of(1,"span")))));
            }
            byte[] bytes=json.writeValueAsBytes(response);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();
        try{var backend=new ObservationBackend(grants,new ObservationSearch("http://127.0.0.1:"+server.getAddress().getPort(),"","",true));assertThrows(IllegalStateException.class,()->backend.list("owner","",null,0,null,null,20,""));}
        finally{server.stop(0);}
    }
    @Test void grantsAndTaskContextSurviveAnotherInstanceAndRollbackAtomically()throws Exception{
        var source=new DriverManagerDataSource("jdbc:h2:mem:diag_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);jdbc.execute("CREATE TABLE creator(id VARCHAR(36) PRIMARY KEY)");jdbc.update("INSERT INTO creator VALUES ('owner')");
        try(var connection=source.getConnection()){ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/observability/V1__diagnostic_control_metadata.sql"));}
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
