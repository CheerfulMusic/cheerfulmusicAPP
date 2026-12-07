package com.qingfeng.music.server.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.Environment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductionSmsConfigTest {
    @TempDir Path directory;

    private ApplicationContextRunner productionTemplate() throws Exception {
        Path config = directory.resolve("application.properties");
        Files.copy(Path.of("../deploy/production.properties.example"), config);
        return new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withPropertyValues("spring.config.location=" + config.toUri(),
                                "qingfeng.auth.logto.phone-enabled=true",
                                "qingfeng.auth.logto.phone-international-enabled=true");
    }

    private List<String> regions(Environment environment) {
        return new SmsBridgeConfiguration().smsDestinationPolicy(environment).availableRegions(true, true);
    }

    @Test void absentOptionalFileKeepsSmsOff() throws Exception {
        productionTemplate().run(context -> assertThat(regions(context.getEnvironment())).isEmpty());
    }

    @Test void loadsOnlyApprovedDestinationsFromAdjacentPrivateFile() throws Exception {
        Files.writeString(directory.resolve("sms-bridge.properties"), """
            qingfeng.auth.sms-bridge.enabled=true
            qingfeng.auth.sms-bridge.cn.enabled=true
            qingfeng.auth.sms-bridge.international.enabled=true
            qingfeng.auth.sms-bridge.international.allowed-regions=GB
            """);
        productionTemplate().run(context -> assertThat(regions(context.getEnvironment())).containsExactly("CN", "GB"));
    }

    @Test void requiredPrivateFileCannotSilentlyDisappearOnOneReplica() throws Exception {
        var runner = productionTemplate().withPropertyValues("QF_SMS_BRIDGE_CONFIG=" + directory.resolve("missing.properties").toUri());
        assertThatThrownBy(() -> runner.run(context -> context.getBeanFactory()))
            .hasStackTraceContaining("missing.properties");
    }

    @Test void routedLoginRestrictsBothAdvertisingAndDeliveryToMainlandAndGreatBritain() {
        var env=new org.springframework.mock.env.MockEnvironment()
            .withProperty("qingfeng.auth.logto.routing.enabled","true")
            .withProperty("qingfeng.auth.logto.phone-enabled","true")
            .withProperty("qingfeng.auth.logto.phone-international-enabled","true")
            .withProperty("qingfeng.auth.sms-bridge.enabled","true")
            .withProperty("qingfeng.auth.sms-bridge.cn.enabled","true")
            .withProperty("qingfeng.auth.sms-bridge.international.enabled","true")
            .withProperty("qingfeng.auth.sms-bridge.international.allowed-regions","US, GB, JE");
        var policy=new SmsBridgeConfiguration().smsDestinationPolicy(env);
        assertThat(policy.availableRegions(true,true)).containsExactly("CN","GB");
        assertThat(policy.allows("8613800138000")).isTrue();
        assertThat(policy.allows("447797712345")).isFalse(); // Jersey allocation
        assertThat(policy.allows("447400123456")).isTrue();
        assertThat(policy.allows("12025550123")).isFalse();
    }
}
