package com.qingfeng.music.server.config;

import com.qingfeng.music.server.security.*;
import java.time.Clock;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile({"mysql", "test"})
public class LoginTrafficConfiguration {
    @Bean LoginTrafficPolicy loginTrafficPolicy(Environment env) { return LoginTrafficPolicy.from(env); }
    @Bean NativeLoginRateLimiter nativeLoginRateLimiter(LoginTrafficPolicy policy) {
        return new NativeLoginRateLimiter(policy, Clock.systemUTC());
    }
}
