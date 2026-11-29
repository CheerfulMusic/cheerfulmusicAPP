package com.qingfeng.music.server.observability;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticRetentionTest {
    @org.junit.jupiter.api.Test void oldTombstonesWaitForAPurgeAfterTheDeadlineEvenBeyondTheCurrentBatch() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:old_retention_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);
        try(var connection=source.getConnection()){ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/observability/V1__diagnostic_control_metadata.sql"));}
        for(int index=0;index<101;index++){
            String subject=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO diagnostic_authorization(subject_id,creator_id,token_hash,expires_at,revoked_at,purge_after,purged_at) VALUES(?,?,?,CURRENT_TIMESTAMP(6),TIMESTAMPADD(DAY,-31,CURRENT_TIMESTAMP(6)),TIMESTAMPADD(DAY,-29,CURRENT_TIMESTAMP(6)),TIMESTAMPADD(DAY,-31,CURRENT_TIMESTAMP(6)))",subject,"owner",DiagnosticAuthorizations.hash(subject));
        }
        String fresh=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO diagnostic_authorization(subject_id,creator_id,token_hash,expires_at,revoked_at,purge_after) VALUES(?,?,?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),TIMESTAMPADD(HOUR,25,CURRENT_TIMESTAMP(6)))",fresh,"fresh",DiagnosticAuthorizations.hash(fresh));
        var grants=new DiagnosticAuthorizations(jdbc,new TransactionTemplate(new DataSourceTransactionManager(source)));
        var cleanup=new DiagnosticRetention(grants,org.mockito.Mockito.mock(ObservationSearch.class));
        cleanup.sweep();
        assertNotNull(jdbc.queryForObject("SELECT purged_at FROM diagnostic_authorization WHERE subject_id=?",java.sql.Timestamp.class,fresh),"New revocations must not wait behind already purged tombstones");
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM diagnostic_authorization WHERE creator_id='owner'",Integer.class));
        assertEquals("PENDING",grants.cleanupStatus("owner"));
        cleanup.sweep();
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM diagnostic_authorization WHERE creator_id='owner'",Integer.class));
        assertEquals("COMPLETE",grants.cleanupStatus("owner"));
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void revokedSubjectsArePurgedTogetherAndConfirmedOnlyAfterACompleteResponse(boolean fail) throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:retention_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);
        try(var connection=source.getConnection()){ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/observability/V1__diagnostic_control_metadata.sql"));}
        var subjects=new ArrayList<String>();
        for(int index=0;index<100;index++){
            String subject=UUID.randomUUID().toString();subjects.add(subject);
            jdbc.update("INSERT INTO diagnostic_authorization(subject_id,creator_id,token_hash,expires_at,revoked_at,purge_after) VALUES(?,?,?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),TIMESTAMPADD(HOUR,25,CURRENT_TIMESTAMP(6)))",subject,"owner",DiagnosticAuthorizations.hash(subject));
        }
        var requests=new ArrayList<String>();var refreshes=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            requests.add(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            if(exchange.getRequestURI().toString().contains("refresh=true"))refreshes.incrementAndGet();
            byte[] body=(fail?"{\"version_conflicts\":1}":"{\"version_conflicts\":0,\"failures\":[]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();
        });server.start();
        try{
            var grants=new DiagnosticAuthorizations(jdbc,new TransactionTemplate(new DataSourceTransactionManager(source)));
            var cleanup=new DiagnosticRetention(grants,new ObservationSearch("http://127.0.0.1:"+server.getAddress().getPort(),"","",true));
            if(fail)assertThrows(IllegalStateException.class,cleanup::sweep);else cleanup.sweep();
            assertEquals(1,refreshes.get(),"A cleanup batch must refresh once, not once per account");
            assertTrue(requests.get(0).contains("\"terms\""));assertTrue(subjects.stream().allMatch(requests.get(0)::contains));
            assertEquals(fail?0:100,jdbc.queryForObject("SELECT COUNT(*) FROM diagnostic_authorization WHERE purged_at IS NOT NULL",Integer.class));
            assertEquals("PENDING",grants.cleanupStatus("owner"),"A successful early purge still needs confirmation after 25 hours");
        }finally{server.stop(0);}
    }
}
