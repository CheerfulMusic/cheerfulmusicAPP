package com.qingfeng.music.server;

import java.util.HashMap;
import java.util.Map;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.Profiles;
import org.springframework.util.ClassUtils;

final class LocalReleaseAcceptance {
    static final String ENABLED = "qingfeng.distribution.local-acceptance.enabled";
    private static final String CONFIGURATION = "com.qingfeng.preview.DistributionLocalAcceptanceConfiguration";

    private LocalReleaseAcceptance() {}

    static void configure(ConfigurableApplicationContext context) {
        var environment = context.getEnvironment();
        if (!environment.getProperty(ENABLED, Boolean.class, false)) return;
        if (!environment.acceptsProfiles(Profiles.of("mysql & !payment-demo & !paypal-live"))
                || !"127.0.0.1".equals(environment.getProperty("server.address"))
                || environment.getProperty("server.port", Integer.class, 8080) != 8080)
            throw new IllegalStateException("Local release acceptance requires the mysql profile on 127.0.0.1:8080.");

        Class<?> configuration;
        try {
            configuration = ClassUtils.forName(CONFIGURATION, MusicApplication.class.getClassLoader());
        } catch (ClassNotFoundException unavailable) {
            throw new IllegalStateException("Local release acceptance can only run from the project classpath.", unavailable);
        }

        // Guard the original application's database and merchant settings before any beans start.
        var overrides = new HashMap<String, Object>(Map.of("spring.flyway.enabled", false, "spring.sql.init.mode", "never"));
        for (String key : new String[] {
                "distribution.enabled", "distribution.preview-enabled", "distribution.accepting-new-payments",
                "distribution.multichannel.enabled", "payments.enabled", "payment-demo.enabled",
                "stripe.enabled", "paypal.enabled", "paypal.live-enabled", "paypal.public-live-enabled",
                "payment.inbox.scheduler-enabled", "generation.scheduler-enabled", "quick.scheduler-enabled",
                "cover.ai.scheduler-enabled", "cover.automatic.scheduler-enabled",
                "lyrics.preparation.scheduler-enabled"
        }) {
            overrides.put("qingfeng." + key, false);
        }
        environment.getPropertySources().addFirst(new MapPropertySource("localReleaseAcceptance", overrides));
        ((GenericApplicationContext) context).registerBean(configuration);
    }
}
