package com.qingfeng.music.server.config;

import com.qingfeng.music.server.security.*;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile({"mysql", "test"})
public class LoginTrafficConfiguration {
    @Bean static org.springframework.beans.factory.config.BeanFactoryPostProcessor requireTrafficDatabaseValidation(Environment env) {
        return factory -> {
            String required=env.getProperty("management.endpoint.health.group.traffic-required-db.include");
            if (required!=null && (!"db".equals(required.trim()) || !env.getProperty(
                    "management.endpoint.health.validate-group-membership",Boolean.class,true)))
                throw new IllegalStateException("traffic-required-db must include db and require group membership validation");
        };
    }
    @Bean org.springframework.beans.factory.SmartInitializingSingleton requireDatabaseInTrafficHealth(Environment env,
            ObjectProvider<org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups> groups) {
        return () -> {
            if (!env.containsProperty("management.endpoint.health.group.traffic-required-db.include")) return;
            var bound=groups.getIfAvailable();
            var traffic=bound==null ? null : bound.get("traffic");
            if (traffic==null || !traffic.isMember("db"))
                throw new IllegalStateException("traffic health group must contain db");
        };
    }
    @Bean LoginTrafficPolicy loginTrafficPolicy(Environment env) { return LoginTrafficPolicy.from(env); }
    @Bean @ConditionalOnProperty(name="qingfeng.auth.shared-state-enabled",havingValue="true")
    SharedLoginState sharedNativeLogin(Environment env,StringRedisTemplate redis) {
        if (!env.getProperty("qingfeng.redis.enabled",Boolean.class,false))
            throw new IllegalStateException("Shared login requires the Redis profile");
        return new SharedLoginState(redis,env.getRequiredProperty("qingfeng.auth.state-encryption-key"));
    }
    @Bean @ConditionalOnProperty(name="qingfeng.auth.shared-state-enabled",havingValue="true")
    @DependsOn("sharedNativeLogin")
    RedisLoginAdmission redisLoginAdmission(Environment env, StringRedisTemplate redis) {
        return new RedisLoginAdmission(redis,env.getRequiredProperty("qingfeng.auth.state-encryption-key"));
    }
    @Bean NativeLoginRateLimiter nativeLoginRateLimiter(LoginTrafficPolicy policy,ObjectProvider<SharedLoginState> shared,
                                                       ObjectProvider<StringRedisTemplate> redis) {
        return shared.getIfAvailable()==null ? new NativeLoginRateLimiter(policy,Clock.systemUTC())
                : NativeLoginRateLimiter.shared(policy,redis.getObject());
    }
}
