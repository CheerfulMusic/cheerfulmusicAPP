package com.qingfeng.music.server.observability;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;

/** Explicit operator tool. Application startup never invokes or auto-enables this migration stream. */
public final class ObservationSchemaTool {
    private ObservationSchemaTool(){}
    public static void main(String[] args)throws Exception{
        if(args.length!=7&&args.length!=8)throw new IllegalArgumentException("Expected --config <private-file> --database <name> --server-uuid <uuid> --port=3306 [--apply]");
        if(!args[0].equals("--config")||!args[2].equals("--database")||!args[4].equals("--server-uuid")||!args[6].equals("--port=3306")||(args.length==8&&!args[7].equals("--apply")))throw new IllegalArgumentException("Invalid schema tool arguments");
        String database=args[3],uuid=args[5];boolean apply=args.length==8;
        if(!database.matches("[A-Za-z0-9_]{1,64}")||!uuid.matches("[a-fA-F0-9-]{36}"))throw new IllegalArgumentException("Explicit database identity required");
        var properties=new Properties();try(var input=Files.newInputStream(Path.of(args[1]))){properties.load(input);}
        String url=required(properties,"spring.datasource.url"),user=required(properties,"spring.datasource.username"),password=properties.getProperty("spring.datasource.password","");
        if(!url.startsWith("jdbc:mysql:")||url.toLowerCase(Locale.ROOT).matches(".*[?&](?:password|user)=.*"))throw new IllegalArgumentException("MySQL URL without embedded credentials required");
        try(var connection=DriverManager.getConnection(url,user,password)){
            connection.setReadOnly(true);
            try(var statement=connection.createStatement();var row=statement.executeQuery("SELECT DATABASE(),@@port,@@server_uuid")){
                if(!row.next()||!database.equals(row.getString(1))||row.getInt(2)!=3306||!uuid.equalsIgnoreCase(row.getString(3)))throw new IllegalStateException("Database identity differs; nothing was changed");
            }
            if(!apply){
                try(var statement=connection.prepareStatement("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=? AND table_name IN ('diagnostic_authorization','diagnostic_task_context','diagnostic_schema_history')")){
                    statement.setString(1,database);try(var row=statement.executeQuery()){row.next();System.out.println("Identity verified; diagnostic metadata tables present: "+row.getInt(1)+"/3. Read-only check; no migration executed.");}
                }
                return;
            }
        }catch(SQLException error){throw new IllegalStateException("Schema connection failed; SQLState="+error.getSQLState());}
        migrate(url,user,password,database);
        System.out.println("Independent diagnostic schema validated. Core Flyway history and financial migrations were not operated.");
    }
    static void migrate(String url,String user,String password,String database){
        Flyway.configure().dataSource(url,user,password).locations("classpath:db/observability").table("diagnostic_schema_history")
            .defaultSchema(database).schemas(database).createSchemas(false).baselineOnMigrate(true).baselineVersion("0").target("1").cleanDisabled(true).load().migrate();
    }
    private static String required(Properties properties,String key){String value=properties.getProperty(key);if(value==null||value.isBlank())throw new IllegalArgumentException("Missing "+key);return value;}
}
