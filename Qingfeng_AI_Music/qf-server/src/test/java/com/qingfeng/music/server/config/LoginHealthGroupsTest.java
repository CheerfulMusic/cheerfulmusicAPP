package com.qingfeng.music.server.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.endpoint.ApiVersion;
import org.springframework.boot.actuate.endpoint.SecurityContext;
import org.springframework.boot.actuate.endpoint.web.WebServerNamespace;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointWebExtension;
import org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration;
import org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.jdbc.autoconfigure.health.DataSourceHealthContributorAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Boot 4.1 groups and real in-memory H2 health, with simulated Redis/disk faults. No socket servers. */
class LoginHealthGroupsTest {
    static class ToggleDataSource extends AbstractDataSource {
        final AtomicBoolean failed = new AtomicBoolean();
        private final DataSource target = new DriverManagerDataSource("jdbc:h2:mem:ha_health_" + UUID.randomUUID(), "sa", "");
        @Override public Connection getConnection() throws SQLException {
            if (failed.get()) throw new SQLException("synthetic database unavailable");
            return target.getConnection();
        }
        @Override public Connection getConnection(String username, String password) throws SQLException { return getConnection(); }
    }

    static class Flags {
        final AtomicBoolean redis = new AtomicBoolean();
        final AtomicBoolean disk = new AtomicBoolean();
    }

    @Configuration(proxyBeanMethods = false) static class Indicators {
        @Bean Flags flags() { return new Flags(); }
        @Bean HealthIndicator redisHealthIndicator(Flags flags) {
            return () -> flags.redis.get() ? Health.down().withDetail("private", "synthetic redis address").build() : Health.up().build();
        }
        @Bean HealthIndicator diskSpaceHealthIndicator(Flags flags) { return () -> flags.disk.get() ? Health.down().build() : Health.up().build(); }
    }

    @Configuration(proxyBeanMethods = false) static class Database {
        @Bean ToggleDataSource dataSource() { return new ToggleDataSource(); }
    }

    private static WebApplicationContextRunner context(boolean withDatabase) throws IOException {
        var properties = new Properties();
        try (var input = Files.newInputStream(Path.of("../deploy/summit-login-ha.properties.example"))) { properties.load(input); }
        String[] health = properties.stringPropertyNames().stream().filter(key -> key.startsWith("management."))
                .map(key -> key + "=" + properties.getProperty(key)).toArray(String[]::new);
        var runner = new WebApplicationContextRunner().withConfiguration(AutoConfigurations.of(
                DataSourceHealthContributorAutoConfiguration.class, HealthContributorRegistryAutoConfiguration.class,
                HealthEndpointAutoConfiguration.class)).withUserConfiguration(Indicators.class)
                .withUserConfiguration(LoginTrafficConfiguration.class).withPropertyValues(health)
                .withPropertyValues("management.endpoints.web.exposure.include=health", "spring.profiles.active=test");
        return withDatabase ? runner.withUserConfiguration(Database.class) : runner;
    }

    private static int status(HealthEndpointWebExtension endpoint, String... group) {
        return endpoint.health(ApiVersion.V3, WebServerNamespace.SERVER, SecurityContext.NONE, false, group).getStatus();
    }

    @Test void redisFailureDoesNotHideItsHealthOrRemoveAnOtherwiseHealthyDatabaseFromTraffic() throws Exception {
        context(true).run(app -> {
            assertNull(app.getStartupFailure());
            var endpoint = app.getBean(HealthEndpointWebExtension.class);
            assertEquals(200, status(endpoint));
            assertEquals(200, status(endpoint, "traffic"));
            assertEquals(200, status(endpoint, "loginState"));
            app.getBean(Flags.class).redis.set(true);
            assertEquals(503, status(endpoint));
            assertEquals(503, status(endpoint, "loginState"));
            assertEquals(200, status(endpoint, "traffic"));
            var body = new ObjectMapper().writeValueAsString(endpoint.health(ApiVersion.V3, WebServerNamespace.SERVER,
                    SecurityContext.NONE, false, "loginState").getBody());
            assertFalse(body.contains("synthetic redis address"));
            assertFalse(body.contains("details"));
            assertFalse(body.contains("components"));
        });
    }

    @Test void aRealDatabaseHealthFailureCannotLeaveTrafficHealthy() throws Exception {
        context(true).run(app -> {
            var endpoint = app.getBean(HealthEndpointWebExtension.class);
            assertEquals(200, status(endpoint, "traffic"));
            app.getBean(ToggleDataSource.class).failed.set(true);
            assertEquals(503, status(endpoint, "traffic"));
            assertEquals(503, status(endpoint));
            assertEquals(200, status(endpoint, "loginState"));
        });
    }

    @Test void trafficRetainsOtherRegisteredDependenciesAndRecoversOnlyAfterTheyRecover() throws Exception {
        context(true).run(app -> {
            var endpoint = app.getBean(HealthEndpointWebExtension.class);
            app.getBean(Flags.class).disk.set(true);
            assertEquals(503, status(endpoint, "traffic"));
            app.getBean(Flags.class).disk.set(false);
            assertEquals(200, status(endpoint, "traffic"));
        });
    }

    @Test void missingDatabaseContributorIsAStartupFailureNotAnEmptyHealthyTrafficGroup() throws Exception {
        context(false).run(app -> assertDatabaseMembershipFailure(app.getStartupFailure()));
    }

    @Test void disablingDatabaseHealthCannotBypassTheDatabaseRequirement() throws Exception {
        context(true).withPropertyValues("management.health.db.enabled=false")
                .run(app -> assertDatabaseMembershipFailure(app.getStartupFailure()));
    }

    @Test void anOverrideCannotDisableTheRequiredDatabaseMembershipValidation() throws Exception {
        context(false).withPropertyValues("management.endpoint.health.validate-group-membership=false")
                .run(app -> assertDatabaseMembershipFailure(app.getStartupFailure()));
    }

    @Test void anOverrideCannotReplaceTheRequiredDatabaseWithAnUnrelatedIndicator() throws Exception {
        context(false).withPropertyValues("management.endpoint.health.group.traffic-required-db.include=redis")
                .run(app -> assertDatabaseMembershipFailure(app.getStartupFailure()));
    }

    @Test void excludingDatabaseFromTrafficCannotBypassTheRealBoundMembershipCheck() throws Exception {
        context(true).withPropertyValues("management.endpoint.health.group.traffic.exclude=redis,db")
                .run(app -> assertTrafficDatabaseFailure(app.getStartupFailure()));
    }

    @Test void includingOnlyDiskInTrafficCannotBypassTheRealBoundMembershipCheck() throws Exception {
        context(true).withPropertyValues("management.endpoint.health.group.traffic.include=diskSpace")
                .run(app -> assertTrafficDatabaseFailure(app.getStartupFailure()));
    }

    private static Throwable rootCause(Throwable failure) {
        assertNotNull(failure, "Unsafe candidate must not start");
        while (failure.getCause()!=null) failure=failure.getCause();
        return failure;
    }

    private static void assertDatabaseMembershipFailure(Throwable failure) {
        var root=rootCause(failure);
        assertTrue(root instanceof IllegalStateException || root instanceof org.springframework.boot.diagnostics.FailureAnalyzedException,
                () -> "Unexpected fixture failure: " + root.getClass().getName());
        assertTrue(root.getMessage().contains("traffic-required-db"), root::getMessage);
        assertTrue(root.getMessage().contains("db"), root::getMessage);
    }

    private static void assertTrafficDatabaseFailure(Throwable failure) {
        var root=rootCause(failure);
        assertInstanceOf(IllegalStateException.class, root);
        assertEquals("traffic health group must contain db", root.getMessage());
    }
}
