package com.qingfeng.music.server.invite;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(InviteGateSettings.class)
public class InviteGateConfiguration {
    @Bean InviteGateService inviteGateService(InviteGateSettings settings) { return new InviteGateService(settings); }
}
