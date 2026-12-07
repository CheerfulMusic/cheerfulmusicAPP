package com.qingfeng.music.server.security;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "qf.redis.gray.tls-port", matches = "57[0-9]{3}")
class GrayRedisTlsIntegrationTest {
    private ApplicationContextRunner client(String node) throws Exception {
        Path directory = Path.of(System.getProperty("qf.redis.gray.tls-fixture")).toAbsolutePath();
        return new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
            .withPropertyValues(
                "spring.data.redis.host=127.0.0.1",
                "spring.data.redis.port=" + System.getProperty("qf.redis.gray.tls-port"),
                "spring.data.redis.username=login-gray-" + node,
                "spring.data.redis.password=" + Files.readString(directory.resolve(node + ".password")).strip(),
                "spring.data.redis.connect-timeout=1s",
                "spring.data.redis.timeout=1s",
                "spring.data.redis.ssl.enabled=true",
                "spring.data.redis.ssl.bundle=gray",
                "spring.ssl.bundle.pem.gray.truststore.certificate=" + directory.resolve("ca.crt").toUri(),
                "spring.ssl.bundle.pem.gray.keystore.certificate=" + directory.resolve(node + ".crt").toUri(),
                "spring.ssl.bundle.pem.gray.keystore.private-key=" + directory.resolve(node + ".key").toUri());
    }

    @Test
    void fencedLoginStateContinuesAcrossSeparateMutuallyAuthenticatedClients() throws Exception {
        client("a").run(contextA -> client("b").run(contextB -> {
            assertNull(contextA.getStartupFailure());
            assertNull(contextB.getStartupFailure());
            var key = Base64.getEncoder().encodeToString(new byte[32]);
            var a = new SharedLoginState(contextA.getBean(StringRedisTemplate.class), key);
            var b = new SharedLoginState(contextB.getBean(StringRedisTemplate.class), key);
            String id = UUID.randomUUID().toString().replace("-", "").repeat(2);
            byte[] payload = {1, 2, 3};
            var pending = a.take(id);
            pending.ensureOwned();
            assertThrows(SharedLoginState.Busy.class, () -> b.take(id));
            pending.finish(payload, System.currentTimeMillis() + 60_000);

            var accepted = b.take(id);
            assertArrayEquals(payload, accepted.original());
            accepted.ensureOwned();
            accepted.finish(null, 0);
            var replay = a.take(id);
            assertNull(replay.original());
            replay.finish(null, 0);
        }));
    }
}
