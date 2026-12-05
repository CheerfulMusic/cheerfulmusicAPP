package com.qingfeng.music.server.invite;

import com.qingfeng.music.server.security.RedisLoginAdmission;
import com.qingfeng.music.server.summit.SummitGateAccess;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

/** 正式开放后保留旧客户端所需的邀请码状态接口。 */
@Configuration(proxyBeanMethods = false)
public class InviteGateConfiguration {

    @Bean
    InviteGateSettings inviteGateSettings() {
        return new InviteGateSettings(false, List.of(), "", Duration.ofDays(7), 10, false);
    }

    @Bean
    InviteGateService inviteGateService(InviteGateSettings settings, ObjectProvider<RedisLoginAdmission> shared,
            ObjectProvider<SummitGateAccess> summitAccess) {
        return new InviteGateService(settings, Clock.systemUTC(), shared.getIfAvailable(), summitAccess::getIfAvailable);
    }

    @Bean
    InviteGateFilter inviteGateFilter(InviteGateService service) {
        return new InviteGateFilter(service);
    }

    @Bean
    FilterRegistrationBean<InviteGateFilter> inviteGateFilterRegistration(InviteGateFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
