package com.qingfeng.music.server.operations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Reads the sanitized snapshot produced by the separate monitoring process. */
@RestController
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
class ChannelMonitoringController {
    private static final Set<String> SOURCES = Set.of("manual", "vendor", "prometheus");
    private static final int MAX_BYTES = 128 * 1024;
    private final OpsStaff staff;
    private final ObjectMapper mapper;
    private final String file;

    ChannelMonitoringController(OpsStaff staff, ObjectMapper mapper,
            @Value("${qingfeng.operations.channel-monitoring.snapshot:}") String file) {
        this.staff = staff;
        this.mapper = mapper;
        this.file = file;
    }

    record Metric(String channel, String metric, String unit, String source,
            Integer maxAgeSeconds, Double value, String observedAt, boolean collectionFailed, Double rechargeBelow) {}
    record Snapshot(String status, List<Metric> metrics) {}

    @GetMapping("/api/admin/channel-monitoring")
    ResponseEntity<Snapshot> view(Authentication auth) {
        if (!staff.require(auth).canManageStaff()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(read());
    }

    private Snapshot read() {
        if (file.isBlank()) return new Snapshot("not_configured", List.of());
        try (var input = Files.newInputStream(Path.of(file))) {
            var bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("snapshot size");
            var root = mapper.readTree(bytes);
            var rows = root.path("metrics");
            if (root.path("version").asInt() != 1 || !rows.isArray() || rows.size() > 500)
                throw new IllegalArgumentException("snapshot schema");
            var metrics = new ArrayList<Metric>();
            for (var row : rows) {
                var channel = code(row.path("channel").asText());
                var metric = code(row.path("metric").asText());
                var unit = code(row.path("unit").asText());
                var source = row.path("source").asText();
                int age = row.path("maxAgeSeconds").asInt();
                var number = row.path("value");
                Double value = number.isNumber() ? number.asDouble() : null;
                var threshold = row.path("rechargeBelow");
                Double rechargeBelow = threshold.isNumber() ? threshold.asDouble() : null;
                if (!SOURCES.contains(source) || age < 30 || age > 366 * 86400
                        || (value != null && !Double.isFinite(value))
                        || (rechargeBelow != null && (!Double.isFinite(rechargeBelow) || rechargeBelow <= 0)))
                    throw new IllegalArgumentException("snapshot metric");
                String observed = value == null ? null : Instant.parse(row.path("observedAt").asText()).toString();
                metrics.add(new Metric(channel, metric, unit, source, age, value, observed,
                        row.path("collectionFailed").asBoolean(), rechargeBelow));
            }
            return new Snapshot("available", metrics);
        } catch (IOException | RuntimeException error) {
            return new Snapshot("unavailable", List.of());
        }
    }

    private static String code(String value) {
        if (!value.matches("[a-z0-9][a-z0-9_-]{0,63}") || value.equals("ace") || value.startsWith("ace-"))
            throw new IllegalArgumentException("snapshot identifier");
        return value;
    }
}
