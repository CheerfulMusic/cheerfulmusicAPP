package com.qingfeng.music.server.config;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;

class AutomaticCoverConcurrencyConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withPropertyValues("spring.config.location=classpath:/");

    @Test void workerEnablesSeparatePoolsWhileApiKeepsSchedulingDisabled() {
        context.withPropertyValues("spring.profiles.active=worker").run(app -> {
            var env = app.getEnvironment();
            assertThat(env.getProperty("qingfeng.cover.automatic.enabled", Boolean.class)).isTrue();
            assertThat(env.getProperty("qingfeng.cover.automatic.scheduler-enabled", Boolean.class)).isTrue();
            assertThat(env.getProperty("qingfeng.cover.automatic.workers", Integer.class)).isEqualTo(8);
            assertThat(env.getProperty("qingfeng.cover.automatic.archive-workers", Integer.class)).isEqualTo(12);
            assertThat(env.getProperty("qingfeng.cover.automatic.images-per-minute", Integer.class)).isEqualTo(40);
            assertThat(env.getProperty("qingfeng.cover.automatic.defer-at-daily-limit", Boolean.class)).isTrue();
        });
        context.withPropertyValues("spring.profiles.active=api").run(app ->
                assertThat(app.getEnvironment().getProperty(
                        "qingfeng.cover.automatic.scheduler-enabled", Boolean.class)).isFalse());
    }

    @Test void deploymentOverlayOverridesLegacyDailyLimit(@TempDir Path directory) throws Exception {
        Path legacy = directory.resolve("activation.properties");
        Files.writeString(legacy, "qingfeng.cover.automatic.daily-limit=100\n");
        Path overlay = Path.of("../deploy/automatic-cover-concurrency.properties").toAbsolutePath().normalize();
        context.withPropertyValues("spring.profiles.active=worker",
                "spring.config.additional-location=" + legacy.toUri() + "," + overlay.toUri()).run(app -> {
            assertThat(app.getEnvironment().getProperty(
                    "qingfeng.cover.automatic.daily-limit", Integer.class)).isEqualTo(10000);
            assertThat(app.getEnvironment().getProperty(
                    "qingfeng.cover.automatic.archive-workers", Integer.class)).isEqualTo(12);
        });
    }
}
