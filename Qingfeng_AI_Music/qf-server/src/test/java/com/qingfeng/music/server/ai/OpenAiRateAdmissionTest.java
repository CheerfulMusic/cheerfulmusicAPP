package com.qingfeng.music.server.ai;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue.*;
import com.qingfeng.music.lyrics.application.*;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class OpenAiRateAdmissionTest {
    @Test void providerEnforcementIsExplicitAndRestrictedToTheOfficialOpenAiEndpoint() throws Exception {
        String body="{\"model\":\"gpt-6.2-sol\",\"max_output_tokens\":8000,\"input\":\""+"故事".repeat(5000)+"\"}";
        for(int variant=0;variant<5;variant++) {
            boolean enabled=variant!=0;
            String provider=variant==3?"byteplus":"openai";
            var uri=URI.create(variant==2?"https://proxy.example/v1/responses":"https://api.openai.com/v1/responses");
            var env=new MockEnvironment().withProperty("qingfeng.ai.capacity.text.openai.provider-enforced-tpm",Boolean.toString(enabled));
            var db=mock(JdbcTemplate.class);var manager=mock(PlatformTransactionManager.class);
            var quota=new AiTextQuota(db,new TransactionTemplate(manager),env);
            var route=new SummitLyrics.Route(provider,"gpt-6.2-sol",uri,mock(LyricsWriter.class),48000,20000);
            var outer=new SummitLyrics(db,manager,quota,route,null,0,3,true);
            var job=new Job("job",Lane.LYRICS,"work","request","owner","hash",null,State.RUNNING,Stage.START,null,"lease",Instant.now().plusSeconds(120));
            var session=spy(outer.new Session(job,route,null));
            var dispatch=new SummitLyrics.Dispatch("attempt",null,null,null,null,100,"scope");
            doReturn(dispatch).when(session).reserveCall(anyInt(),anyString(),anyLong(),anyLong());
            if(variant==4) {
                String missingCap=body.replace("\"max_output_tokens\":8000,","");
                var error=assertThrows(DomainException.class,()->session.exchange(uri,missingCap,()->{throw new AssertionError("Unbudgeted request sent");}));
                assertEquals("LYRICS_PROVIDER_REJECTED",error.code());
                verify(session,never()).reserveCall(anyInt(),anyString(),anyLong(),anyLong());
                continue;
            }
            assertThrows(LyricsDispatchSignal.class,()->session.exchange(uri,body,()->{throw new IOException();}));
            var daily=org.mockito.ArgumentCaptor.forClass(Long.class);var rate=org.mockito.ArgumentCaptor.forClass(Long.class);
            verify(session).reserveCall(eq(0),anyString(),daily.capture(),rate.capture());
            assertTrue(daily.getValue()>8000);
            if(variant==1) assertEquals(8000,rate.getValue());
            else if(variant==3) assertEquals(daily.getValue(),rate.getValue());
            else assertTrue(rate.getValue()>8000);
        }
    }
}
