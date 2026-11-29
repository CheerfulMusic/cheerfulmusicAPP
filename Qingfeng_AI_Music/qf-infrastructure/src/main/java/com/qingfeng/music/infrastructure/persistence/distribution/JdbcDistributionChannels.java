package com.qingfeng.music.infrastructure.persistence.distribution;

import com.qingfeng.music.distribution.DistributionChannels.Channel;
import com.qingfeng.music.distribution.DistributionChannels.Settings;
import com.qingfeng.music.distribution.DistributionChannels.Store;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

public final class JdbcDistributionChannels implements Store {
    private static final TypeReference<List<Channel>> CHANNELS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json = new ObjectMapper();

    public JdbcDistributionChannels(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    @Override public Optional<Settings> latest() {
        return jdbc.query("""
                SELECT revision, channel_payload, staff_id, changed_at
                FROM distribution_channel_change ORDER BY revision DESC LIMIT 1
                """, (row, n) -> new Settings(row.getLong("revision"), json.readValue(row.getString("channel_payload"), CHANNELS),
                row.getString("staff_id"), row.getTimestamp("changed_at").toInstant())).stream().findFirst();
    }

    @Override public boolean save(long expectedRevision, Settings settings, List<Channel> previous) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            if (jdbc.update("UPDATE distribution_channel_revision SET revision=? WHERE id=1 AND revision=?",
                    settings.revision(), expectedRevision) != 1) return false;
            jdbc.update("""
                    INSERT INTO distribution_channel_change (revision, previous_payload, channel_payload, staff_id, changed_at)
                    VALUES (?,?,?,?,?)
                    """, settings.revision(), json.writeValueAsString(previous), json.writeValueAsString(settings.channels()),
                    settings.updatedBy(), Timestamp.from(settings.updatedAt()));
            return true;
        }));
    }

    @Override public boolean canManage(String employee) {
        return !jdbc.queryForList("SELECT staff_id FROM distribution_channel_staff WHERE staff_id=?", String.class, employee).isEmpty();
    }
}
