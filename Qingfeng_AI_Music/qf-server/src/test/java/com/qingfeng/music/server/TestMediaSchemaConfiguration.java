package com.qingfeng.music.server;

import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.jdbc.init.DataSourceScriptDatabaseInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Supplies the V88 test column on legacy schemas using JDBC metadata on both H2 and MySQL. */
@Configuration(proxyBeanMethods=false)
public class TestMediaSchemaConfiguration {
    @Bean static BeanPostProcessor testMediaColumns(ObjectProvider<DataSource> sources) {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean,String name) {
                if (bean instanceof DataSourceScriptDatabaseInitializer) ensure(sources.getObject());
                return bean;
            }
        };
    }

    public static synchronized void ensure(DataSource source) {
        try (var connection=source.getConnection()) {
            var metadata=connection.getMetaData();
            try (var tables=metadata.getTables(connection.getCatalog(),null,"%",new String[]{"TABLE"})) {
                while (tables.next()) {
                    if (!"media_asset".equalsIgnoreCase(tables.getString("TABLE_NAME"))) continue;
                    try (var columns=metadata.getColumns(connection.getCatalog(),tables.getString("TABLE_SCHEM"),tables.getString("TABLE_NAME"),"%")) {
                        while(columns.next()) if ("discover_title_locked".equalsIgnoreCase(columns.getString("COLUMN_NAME"))) return;
                    }
                    try (var statement=connection.createStatement()) {
                        statement.execute("ALTER TABLE media_asset ADD COLUMN discover_title_locked BOOLEAN NOT NULL DEFAULT FALSE");
                    }
                    return;
                }
            }
        } catch (java.sql.SQLException failure) { throw new IllegalStateException("Test media schema initialization failed",failure); }
    }
}
