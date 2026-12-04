package com.qingfeng.music.server.config;

import java.io.IOException;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;

/** All API and worker processes opt in with the same systemd environment variable. */
public final class LimitedReleaseEnvironment implements EnvironmentPostProcessor, Ordered {
    @Override public int getOrder() { return Ordered.LOWEST_PRECEDENCE; }

    @Override public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!environment.getProperty("QF_SINGER_LIMITED", Boolean.class, false)) return;
        try {
            environment.getPropertySources().addFirst(new ResourcePropertySource("singerLimited",
                    new ClassPathResource("singer-limited.properties")));
        } catch (IOException missing) {
            throw new IllegalStateException("Missing limited release controls", missing);
        }
    }
}
