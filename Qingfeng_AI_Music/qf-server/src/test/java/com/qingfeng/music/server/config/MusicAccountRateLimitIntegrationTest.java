package com.qingfeng.music.server.config;

import com.qingfeng.music.generation.application.ResilientMusicProvider;
import com.qingfeng.music.generation.application.port.MusicProvider;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest @ActiveProfiles("test")
class MusicAccountRateLimitIntegrationTest {
    @Autowired JdbcTemplate db;
    @Test void primaryAndBothExtraAccountsAcceptThirtyEightAndKeepIndependentBudgets() {
        var tx=new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource());
        var metrics=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        String scope="t"+UUID.randomUUID().toString().replace("-", "");
        var env=new MockEnvironment().withProperty("qingfeng.providers.kie.api-key","fixture-primary")
            .withProperty("qingfeng.providers.kie.rate-limit.scope",scope)
            .withProperty("qingfeng.providers.kie.rate-limit.creates-per-ten-seconds","38")
            .withProperty("qingfeng.providers.kie.music.extra-accounts","b,c")
            .withProperty("qingfeng.providers.kie.music.accounts.b.api-key","fixture-b")
            .withProperty("qingfeng.providers.kie.music.accounts.c.api-key","fixture-c");
        var primary=KieMusicAccounts.limiter(db,tx,env,metrics,scope);
        var accounts=new KieMusicAccounts(env,primary,db,tx,metrics).all();
        assertEquals(java.util.List.of("kie-suno","kie-suno:b","kie-suno:c"),accounts.stream().map(KieMusicAccounts.Account::queue).toList());
        for(var account:accounts)assertDoesNotThrow(account.limiter()::beforeCreate);
        for(String id:java.util.List.of(scope,"music-b","music-c"))
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM generation_worker_lock WHERE provider=? AND lease_until IS NOT NULL",Integer.class,"kie-rate:"+id+":CREATE"));
    }
    private ResilientMusicProvider worker(String queue,MusicProvider delegate) {
        var registry=new KieMusicAccounts(new MockEnvironment(),null,db,null,null);
        return new ResilientMusicProvider(delegate,Clock.systemUTC()).withSharedCooldown(()->registry.isCooling(queue),seconds->registry.cooldown(queue,seconds))
                .withSharedReadCooldown(()->registry.remainingReadCooldown(queue),seconds->registry.cooldown("reads:"+queue,seconds));
    }
    @Test void aRateLimitReceivedWhileWaitingForTheLocalSlotFencesTheSend() {
        var registry=new KieMusicAccounts(new MockEnvironment(),null,db,null,null);
        String queue="kie-suno:fixture-"+UUID.randomUUID().toString().substring(0,8);
        var limiter=mock(com.qingfeng.music.infrastructure.provider.KieRequestLimiter.class);
        var account=new KieMusicAccounts.Account(queue,"local",limiter,true);
        doAnswer(call->{registry.cooldown(queue,181);return null;}).when(limiter).beforeCreate();
        assertFalse(registry.isCooling(queue));
        assertEquals("PROVIDER_COOLDOWN",assertThrows(MusicProvider.NotSubmitted.class,()->registry.beforeCreate(account)).code());
        doAnswer(call->{registry.cooldown("reads:"+queue,241);return null;}).when(limiter).beforeRead();
        assertTrue(registry.remainingReadCooldown(queue).isZero());
        assertTrue(assertThrows(MusicProvider.QueryRateLimited.class,()->registry.beforeRead(account)).retryAfter().toSeconds()>=239);
        db.update("DELETE FROM generation_worker_lock WHERE provider=?","kie-health:"+queue);
        assertTrue(registry.isCooling(queue));
        assertTrue(registry.cooling().contains(queue));
    }

    @Test void restartedWorkersHonorTheSameAccountBoundaryAndCanDrainAcceptedReceipts() {
        String queue="test-"+UUID.randomUUID();var delegate=mock(MusicProvider.class);var input=new MusicProvider.Request("song","lyric","pop","AUTO");
        when(delegate.submit(input,"first")).thenThrow(new MusicProvider.Rejected("PROVIDER_RATE_LIMITED",Duration.ofSeconds(181)));
        assertThrows(MusicProvider.Rejected.class,()->worker(queue,delegate).submit(input,"first"));
        var restarted=worker(queue,delegate);assertThrows(MusicProvider.NotSubmitted.class,()->restarted.submit(input,"early"));verify(delegate,never()).submit(input,"early");
        restarted.query("existing");verify(delegate).query("existing");
        var registry=new KieMusicAccounts(new MockEnvironment(),null,db,null,null);registry.cooldown(queue,60);
        assertTrue(db.queryForObject("SELECT TIMESTAMPDIFF(SECOND,CURRENT_TIMESTAMP,lease_until) FROM generation_worker_lock WHERE provider=?",Long.class,"kie-health:"+queue)>=179);
        when(delegate.query("throttled")).thenThrow(new MusicProvider.QueryRateLimited(Duration.ofSeconds(241)));
        assertThrows(MusicProvider.QueryRateLimited.class,()->restarted.query("throttled"));
        var fresh=worker(queue,delegate);assertThrows(MusicProvider.QueryRateLimited.class,()->fresh.query("other-existing"));verify(delegate,never()).query("other-existing");
        assertThrows(MusicProvider.NotSubmitted.class,()->fresh.submit(input,"still-early"));
        assertTrue(registry.remainingReadCooldown(queue).toSeconds()>=239);
        db.update("UPDATE generation_worker_lock SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE provider IN (?,?)","kie-health:"+queue,"kie-health:reads:"+queue);
        var resumed=worker(queue,delegate);resumed.submit(input,"after");resumed.query("after");verify(delegate).submit(input,"after");verify(delegate).query("after");
        registry.cooldown(queue,ResilientMusicProvider.MANUAL_COOLDOWN);registry.cooldown(queue,60);
        assertTrue(registry.cooling().contains(queue));assertThrows(MusicProvider.NotSubmitted.class,()->worker(queue,delegate).submit(input,"manual"));
    }
}
