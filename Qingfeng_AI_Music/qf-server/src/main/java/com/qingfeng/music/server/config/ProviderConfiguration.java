package com.qingfeng.music.server.config;

import com.qingfeng.music.generation.application.port.MusicProvider;
import com.qingfeng.music.generation.application.MusicAccounts;
import com.qingfeng.music.generation.application.ResilientMusicProvider;
import com.qingfeng.music.infrastructure.provider.AceMusicProvider;
import com.qingfeng.music.infrastructure.provider.UnavailableMusicProvider;
import com.qingfeng.music.infrastructure.provider.KieSunoMusicProvider;
import com.qingfeng.music.infrastructure.provider.KieRequestLimiter;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import com.qingfeng.music.infrastructure.storage.ProviderAudioUrls;

@Configuration(proxyBeanMethods = false)
public class ProviderConfiguration {
    @Bean ProviderAudioUrls providerAudioUrls() {return new ProviderAudioUrls();}
    @Bean @org.springframework.context.annotation.Profile({"mysql","test"})
    KieRequestLimiter kieRequestLimiter(org.springframework.jdbc.core.JdbcTemplate jdbc,
            org.springframework.transaction.PlatformTransactionManager manager,Environment env,
            io.micrometer.core.instrument.MeterRegistry registry){
        return KieMusicAccounts.limiter(jdbc,manager,env,registry,env.getProperty("qingfeng.providers.kie.rate-limit.scope","primary"));
    }
    @Bean @org.springframework.context.annotation.Profile({"mysql","test"})
    KieMusicAccounts kieMusicAccounts(Environment env, KieRequestLimiter primary,
            org.springframework.jdbc.core.JdbcTemplate db, org.springframework.transaction.PlatformTransactionManager tx,
            io.micrometer.core.instrument.MeterRegistry metrics) {
        return new KieMusicAccounts(env,primary,db,tx,metrics);
    }

    @Bean MusicProvider musicProvider(Environment environment,ProviderAudioUrls audioUrls,
            org.springframework.beans.factory.ObjectProvider<KieMusicAccounts> configured) {
        String selected = environment.getProperty("qingfeng.generation.provider","unconfigured");
        boolean aceDefault = AceMusicProvider.NAME.equals(selected);
        if (!aceDefault && !"kie-suno".equals(selected)) return new UnavailableMusicProvider();
        var ace = new ResilientMusicProvider(
            new AceMusicProvider(environment.getProperty("ACE_API_KEY"), audioUrls), java.time.Clock.systemUTC());
        var registry = configured.getIfAvailable();
        if (registry == null) return aceDefault ? ace : new UnavailableMusicProvider();
        var accounts=registry.all();
        var suno=musicClient(accounts.get(0),environment,audioUrls).onCooldown(seconds->registry.cooldown("kie-suno",seconds));
        var primary = aceDefault ? ace : suno;
        var extra=new java.util.LinkedHashMap<String,MusicProvider>();
        var drainOnly=new java.util.HashSet<String>();
        if (aceDefault && suno.isConfigured()) extra.put(suno.name(),suno);
        if (!aceDefault && ace.isConfigured()) extra.put(ace.name(),ace);
        for (var account:accounts) {
            if (!account.acceptNew()) drainOnly.add(account.queue());
            if (!account.queue().equals(suno.name())) extra.put(account.queue(),musicClient(account,environment,audioUrls)
                .onCooldown(seconds->registry.cooldown(account.queue(),seconds)));
        }
        return primary.withAccounts(new MusicAccounts(primary,extra,drainOnly,registry::cooling));
    }

    private com.qingfeng.music.generation.application.ResilientMusicProvider musicClient(
            KieMusicAccounts.Account account,Environment environment,ProviderAudioUrls audioUrls) {
        var tuning=new KieSunoMusicProvider.Tuning(
            environment.getProperty("qingfeng.providers.kie.style-weight",Double.class,0.85),
            environment.getProperty("qingfeng.providers.kie.weirdness-constraint",Double.class,0.25),
            environment.getProperty("qingfeng.providers.kie.variety",Integer.class,0));
        var provider=new KieSunoMusicProvider(account.key(),environment.getProperty("qingfeng.providers.kie.model","V6"),tuning).sectionAudioWeight(environment.getProperty("qingfeng.providers.kie.section-audio-weight",Double.class,0.85)).approveAudioWith(audioUrls::approve)
            .withLimits(new com.qingfeng.music.settings.MusicPromptLimits(
                environment.getProperty("qingfeng.providers.kie.max-title-characters",Integer.class,80),
                environment.getProperty("qingfeng.providers.kie.max-lyrics-characters",Integer.class,5000),
                environment.getProperty("qingfeng.providers.kie.max-style-characters",Integer.class,1000),
                environment.getProperty("qingfeng.providers.kie.max-negative-characters",Integer.class,500)));
        var limiter=account.limiter();
        provider.withRequestLimits(limiter::beforeCreate,limiter::beforeRead);
        return new com.qingfeng.music.generation.application.ResilientMusicProvider(provider,java.time.Clock.systemUTC());
    }
}
