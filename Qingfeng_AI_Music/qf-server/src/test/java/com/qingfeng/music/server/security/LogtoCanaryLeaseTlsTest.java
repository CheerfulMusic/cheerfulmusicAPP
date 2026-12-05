package com.qingfeng.music.server.security;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "qf.redis.gray.tls-port", matches = "57[0-9]{3}")
class LogtoCanaryLeaseTlsTest {
    private final Path fixture = Path.of(System.getProperty("qf.redis.gray.tls-fixture", ".")).toAbsolutePath();

    @Test
    void twoTlsClientsObserveAnOperatorLeaseWithoutUsingTheirStateCredentials() throws Exception {
        String id = secretFile("lease.id");
        String key = "qingfeng:login:canary:lease:" + id;
        var operator = client("operator", "lease-operator");
        var nodeA = client("a", "a");
        var nodeB = client("b", "b");
        operator.run(admin -> nodeA.run(a -> nodeB.run(b -> {
            var writer = admin.getBean(StringRedisTemplate.class);
            var stateA = a.getBean(StringRedisTemplate.class);
            var stateB = b.getBean(StringRedisTemplate.class);
            assertThrows(IllegalStateException.class,
                () -> LogtoCanaryLease.connect(stateA, id, "login-gray-a", secretFile("a.password")));
            try (var readerA = LogtoCanaryLease.connect(stateA, id, "login-gray-lease-a", secretFile("lease-a.password"));
                 var readerB = LogtoCanaryLease.connect(stateB, id, "login-gray-lease-b", secretFile("lease-b.password"))) {
                assertFalse(readerA.active());
                writer.opsForValue().set(key, "open", Duration.ofMinutes(1));
                try {
                    assertTrue(readerA.active());
                    assertTrue(readerB.active());
                } finally {
                    writer.delete(key);
                }
                assertFalse(readerA.active());
                assertFalse(readerB.active());
            }
        })));
    }

    private String secretFile(String file) throws java.io.IOException {
        return Files.readString(fixture.resolve(file)).strip();
    }

    private ApplicationContextRunner client(String certificate, String account) throws java.io.IOException {
        return new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
            .withPropertyValues(
                "spring.data.redis.host=127.0.0.1",
                "spring.data.redis.port=" + System.getProperty("qf.redis.gray.tls-port"),
                "spring.data.redis.username=login-gray-" + account,
                "spring.data.redis.password=" + secretFile(account + ".password"),
                "spring.data.redis.timeout=1s",
                "spring.data.redis.ssl.enabled=true",
                "spring.data.redis.ssl.bundle=gray",
                "spring.ssl.bundle.pem.gray.truststore.certificate=" + fixture.resolve("ca.crt").toUri(),
                "spring.ssl.bundle.pem.gray.keystore.certificate=" + fixture.resolve(certificate + ".crt").toUri(),
                "spring.ssl.bundle.pem.gray.keystore.private-key=" + fixture.resolve(certificate + ".key").toUri());
    }
}
