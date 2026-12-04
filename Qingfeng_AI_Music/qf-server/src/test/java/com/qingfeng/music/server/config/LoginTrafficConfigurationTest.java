package com.qingfeng.music.server.config;

import java.util.Base64;
import com.qingfeng.music.server.security.NativeLoginRateLimiter;
import com.qingfeng.music.server.security.SharedLoginState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoginTrafficConfigurationTest {
    private static String syntheticKey() { return Base64.getEncoder().encodeToString(new byte[32]); }
    private static AnnotationConfigApplicationContext context(boolean enabled, boolean redis, String key) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().setActiveProfiles("test");
        var properties = new java.util.HashMap<String,Object>();
        properties.put("qingfeng.auth.shared-state-enabled", enabled);
        properties.put("qingfeng.redis.enabled", redis);
        if (key != null) properties.put("qingfeng.auth.state-encryption-key", key);
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("synthetic", properties));
        context.register(LoginTrafficConfiguration.class);
        context.registerBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class));
        return context;
    }

    @Test void sharedLoginCannotStartWithRedisDisabled() {
        try (var context = context(true, false, syntheticKey())) {
            assertThrows(org.springframework.beans.factory.BeanCreationException.class, context::refresh);
        }
    }

    @Test void sharedLoginCannotStartWithoutItsPrivateKey() {
        try (var context = context(true, true, null)) {
            assertThrows(org.springframework.beans.factory.BeanCreationException.class, context::refresh);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"", "invalid-base64", "AA=="})
    void sharedLoginCannotStartWithAMalformedOrWrongLengthKey(String key) {
        try (var context = context(true, true, key)) {
            assertThrows(org.springframework.beans.factory.BeanCreationException.class, context::refresh);
        }
    }

    @Test void validSharedAssemblyNeverFallsBackToLocalAdmissionWhenRedisIsUnavailable() {
        try (var context = context(true, true, syntheticKey())) {
            context.refresh();
            assertNotNull(context.getBean(SharedLoginState.class));
            var limiter = context.getBean(NativeLoginRateLimiter.class);
            assertThrows(SharedLoginState.Unavailable.class, () -> limiter.acquire("fixture", "fixture@example.test", true));
        }
    }

    @Test void disabledSharedModeRetainsTheExistingLocalBudget() {
        try (var context = context(false, false, null)) {
            context.refresh();
            clearInvocations(context.getBean(StringRedisTemplate.class));
            assertTrue(context.getBeansOfType(SharedLoginState.class).isEmpty());
            var limiter = context.getBean(NativeLoginRateLimiter.class);
            limiter.acquire("fixture", "fixture@example.test", true);
            assertThrows(NativeLoginRateLimiter.Limited.class, () -> limiter.acquire("fixture", "fixture@example.test", true));
            verifyNoInteractions(context.getBean(StringRedisTemplate.class));
        }
    }
}
