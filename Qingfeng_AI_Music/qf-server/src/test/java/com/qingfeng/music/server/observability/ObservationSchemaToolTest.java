package com.qingfeng.music.server.observability;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class ObservationSchemaToolTest {
    @Test void independentMigrationDoesNotAdvanceTheBusinessMigrationHistory(){
        String url="jdbc:h2:mem:obs_schema_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var jdbc=new JdbcTemplate(new DriverManagerDataSource(url,"sa",""));
        jdbc.execute("CREATE TABLE flyway_schema_history(version VARCHAR(10))");jdbc.update("INSERT INTO flyway_schema_history VALUES ('44')");
        ObservationSchemaTool.migrate(url,"sa","","public");ObservationSchemaTool.migrate(url,"sa","","public");
        assertEquals("44",jdbc.queryForObject("SELECT version FROM flyway_schema_history",String.class));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM diagnostic_schema_history WHERE version='1' AND success=TRUE",Integer.class));
        jdbc.queryForList("SELECT subject_id,token_hash FROM diagnostic_authorization");jdbc.queryForList("SELECT task_id,attempts FROM diagnostic_task_context");
    }
}
