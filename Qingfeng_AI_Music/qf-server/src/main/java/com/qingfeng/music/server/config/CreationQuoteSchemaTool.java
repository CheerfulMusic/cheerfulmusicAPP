package com.qingfeng.music.server.config;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.json.JsonMapper;

/** Explicit V62-to-V63 operator command, without starting Spring or business workers. */
public final class CreationQuoteSchemaTool {
    private CreationQuoteSchemaTool() {}
    public static void main(String[] args) {
        try {
            if ((args.length != 7 && args.length != 8) || !args[0].equals("--config") || !args[2].equals("--database")
                    || !args[4].equals("--server-uuid") || !args[6].equals("--port=3306")
                    || (args.length == 8 && !args[7].equals("--apply"))) throw new IllegalArgumentException("INVALID_ARGUMENTS");
            var properties = new Properties();
            try (var input = Files.newInputStream(Path.of(args[1]))) { properties.load(input); }
            System.out.println(JsonMapper.builder().build().writeValueAsString(execute(properties,args[3],args[5],3306,args.length == 8)));
        } catch (Exception failure) {
            System.err.println("CREATION_QUOTE_SCHEMA_CHECK_FAILED");
            System.exit(2);
        }
    }
    public static Map<String,Object> execute(Properties config,String database,String uuid,int port,boolean apply) throws SQLException {
        if (!database.matches("[A-Za-z0-9_]{1,64}") || !uuid.matches("[a-fA-F0-9-]{36}") || port < 1)
            throw new IllegalArgumentException("EXPLICIT_DATABASE_IDENTITY_REQUIRED");
        String url=config.getProperty("spring.datasource.url","");
        if (!url.matches("jdbc:mysql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/[A-Za-z0-9_]+(?:\\?.*)?")
                || url.toLowerCase(Locale.ROOT).matches(".*[?&](?:password|user)=.*"))
            throw new IllegalArgumentException("LOCAL_MYSQL_WITHOUT_EMBEDDED_CREDENTIALS_REQUIRED");
        try (var connection=DriverManager.getConnection(url,config.getProperty("spring.datasource.username"),config.getProperty("spring.datasource.password",""))) {
            connection.setReadOnly(true);
            try (var statement=connection.createStatement();var row=statement.executeQuery("SELECT DATABASE(),@@port,@@server_uuid")) {
                if (!row.next() || !database.equals(row.getString(1)) || row.getInt(2)!=port || !uuid.equalsIgnoreCase(row.getString(3)))
                    throw new IllegalStateException("DATABASE_IDENTITY_MISMATCH");
            }
            int before=history(connection);
            int executed=0;
            if (apply) {
                connection.setReadOnly(false);
                var source=new SingleConnectionDataSource(connection,true);
                executed=Flyway.configure().dataSource(source).locations("classpath:db/migration").target("63")
                    .createSchemas(false).baselineOnMigrate(false).outOfOrder(false).cleanDisabled(true)
                    .validateOnMigrate(true).ignoreMigrationPatterns(new String[0]).load().migrate().migrationsExecuted;
                if (history(connection)!=63) throw new IllegalStateException("QUOTE_MIGRATION_NOT_CONFIRMED");
                try (var statement=connection.createStatement();var row=statement.executeQuery("SELECT (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('creation_quote','creation_quote_use'))+(SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quick_creation' AND column_name='quote_id')")) {
                    if (!row.next() || row.getInt(1)!=3) throw new IllegalStateException("QUOTE_SCHEMA_NOT_CONFIRMED");
                }
            }
            return Map.of("beforeVersion",before,"afterVersion",apply?63:before,"applied",apply,"migrationsExecuted",executed,"readOnly",!apply);
        }
    }
    private static int history(Connection connection) throws SQLException {
        int version=0;
        try (var statement=connection.createStatement();var rows=statement.executeQuery("SELECT version,script,checksum,success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")) {
            while (rows.next()) {
                version++;
                if (!Integer.toString(version).equals(rows.getString(1)) || !rows.getBoolean(4)) throw new IllegalStateException("INVALID_EXISTING_HISTORY");
                String file=rows.getString(2);int checksum=rows.getInt(3);
                if (version==61 && (!"V61__image_moderation.sql".equals(file) || checksum!=581648522)
                        || version==62 && (!"V62__summit_check_in.sql".equals(file) || checksum!=-781792966)
                        || version==63 && (!"V63__creation_quotes.sql".equals(file) || checksum!=-1360509727))
                    throw new IllegalStateException("EXISTING_FEATURE_HISTORY_MISMATCH");
            }
        }
        if (version!=62 && version!=63) throw new IllegalStateException("EXPECTED_EXISTING_V62_OR_V63");
        return version;
    }
}
