package com.qingfeng.music.server.invite;

import java.time.Duration;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Keeps legacy admission coverage isolated from the public application. */
@TestConfiguration(proxyBeanMethods = false)
public class LegacyInviteGateTestConfiguration {
    @Bean
    @Primary
    InviteGateSettings legacyInviteGateSettings(
            @Value("${qingfeng.invite-gate.codes}") String codes,
            @Value("${qingfeng.invite-gate.signing-key}") String signingKey,
            @Value("${qingfeng.invite-gate.attempts-per-minute:10}") int attempts,
            @Value("${qingfeng.invite-gate.ip-attempts-per-minute:${qingfeng.invite-gate.attempts-per-minute:10}}") int ipAttempts) {
        return new InviteGateSettings(true, Arrays.asList(codes.split(",")), signingKey,
                Duration.ofDays(7), attempts, false, ipAttempts);
    }
}
