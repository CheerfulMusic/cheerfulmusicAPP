package qa;
import com.qingfeng.music.server.config.CreditSchemaReadiness;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.sql.*;
import java.util.zip.ZipFile;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import tools.jackson.databind.*;
public final class FreshV78Bootstrap {
static final ObjectMapper JSON=new ObjectMapper();
static void assertTrue(boolean ok,String...why){if(!ok)throw new IllegalStateException(why.length>0?why[0]:"CHECK_FAILED");}
static void assertEquals(Object a,Object b,String...why){boolean same=a instanceof Number&&b instanceof Number?new java.math.BigDecimal(a.toString()).compareTo(new java.math.BigDecimal(b.toString()))==0:Objects.equals(a,b);assertTrue(same,why);}
static String sha(byte[] b)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));}
static String fileSha(Path p)throws Exception{var md=MessageDigest.getInstance("SHA-256");try(var in=Files.newInputStream(p)){byte[] b=new byte[65536];for(int n;(n=in.read(b))>0;)md.update(b,0,n);}return HexFormat.of().formatHex(md.digest());}
static void identity(JdbcTemplate db,JsonNode d,String schema){var m=d.path("mysql");assertEquals(m.path("uuid").asText(),db.queryForObject("SELECT @@server_uuid",String.class));assertEquals(m.path("port").asInt(),db.queryForObject("SELECT @@port",Integer.class));assertEquals("127.0.0.1",db.queryForObject("SELECT @@bind_address",String.class));assertEquals("8.0.46",db.queryForObject("SELECT VERSION()",String.class));assertEquals(Path.of(m.path("dataDir").asText()).toAbsolutePath().normalize(),Path.of(db.queryForObject("SELECT @@datadir",String.class)).toAbsolutePath().normalize());assertEquals(schema,db.queryForObject("SELECT DATABASE()",String.class));assertEquals(0,db.queryForObject("SELECT @@read_only+@@super_read_only",Integer.class));assertTrue(db.queryForObject("SELECT CURRENT_USER()",String.class).startsWith("root@"),"BOOTSTRAP_ROOT_REQUIRED");}
public static void main(String[] args)throws Exception{
 if(args.length<5||args.length>6)throw new IllegalArgumentException("descriptor descriptorSHA finalJar finalJarSHA workRoot [--execute]");
 Path workRoot=Path.of(args[4]).toRealPath();
 assertTrue(workRoot.toString().toLowerCase(Locale.ROOT).startsWith("d:\\") && Files.isDirectory(workRoot), "CANONICAL_D_WORK_ROOT");
 assertTrue(args[1].matches("[a-f0-9]{64}")&&args[3].matches("[a-f0-9]{64}"),"INDEPENDENT_PINS_REQUIRED");
 Path descriptor=Path.of(args[0]).toAbsolutePath().normalize(),jar=Path.of(args[2]).toAbsolutePath().normalize();
 assertTrue(descriptor.startsWith(workRoot)&&descriptor.equals(descriptor.toRealPath()),"PRIVATE_D_AUDIT_DESCRIPTOR");
 assertEquals(args[1],fileSha(descriptor));assertTrue(jar.equals(jar.toRealPath()),"CANONICAL_JAR_REQUIRED");assertEquals(args[3],fileSha(jar));
 JsonNode d=JSON.readTree(Files.readAllBytes(descriptor));var m=d.path("mysql");String schema=d.path("schemas").path("execution").asText();
 String commit=d.path("candidateCommit").asText();
 assertTrue(commit.matches("[a-f0-9]{40}")&&!d.path("runId").asText().equals("20261204T145800Z-3bc1204"),"FRESH_PINNED_CANDIDATE_REQUIRED");
 int port=m.path("port").asInt();
 assertTrue(port>=49152&&port<=65535&&!m.path("uuid").asText().equalsIgnoreCase("2f01d40f-eff3-11f1-8e99-84a938421519"),"FRESH_LOOPBACK_INSTANCE_REQUIRED");assertEquals("127.0.0.1",m.path("bindAddress").asText());assertEquals("8.0.46",m.path("version").asText());
 assertTrue(schema.matches("qf_summit_[a-z0-9_]+_execution"),"SYNTHETIC_SCHEMA_ONLY");assertTrue(m.path("uuid").asText().matches("[a-f0-9-]{36}"),"UUID_REQUIRED");
 assertTrue(Path.of(m.path("dataDir").asText()).toRealPath().startsWith(workRoot),"PRIVATE_DATA_DIR_REQUIRED");
 try(var z=new ZipFile(jar.toFile())){assertEquals(commit,new String(z.getInputStream(z.getEntry("BOOT-INF/classes/release-commit.txt")).readAllBytes(),StandardCharsets.UTF_8).trim());
  // Every library present on the runtime classpath must be byte-identical to this final JAR.
  for(String cp:System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))){Path p=Path.of(cp);if(Files.isRegularFile(p)&&cp.endsWith(".jar")){var e=z.getEntry("BOOT-INF/lib/"+p.getFileName());assertTrue(e!=null,"FOREIGN_LIBRARY");try(var in=z.getInputStream(e)){assertEquals(sha(in.readAllBytes()),fileSha(p));}}}
  String resource="com/qingfeng/music/server/config/CreditSchemaReadiness.class";
  try(var in=CreditSchemaReadiness.class.getResourceAsStream("/"+resource)){assertEquals(sha(z.getInputStream(z.getEntry("BOOT-INF/classes/"+resource)).readAllBytes()),sha(in.readAllBytes()));}
 }
 if(args.length==5){System.out.println("PLAN_ONLY V78 finalJar verified; no database connection");return;}
 assertEquals("--execute",args[5]);Path out=descriptor.getParent().resolve("SCHEMA-ACTIVATED-"+schema+".json"),intent=descriptor.getParent().resolve("V78-BOOTSTRAP-INTENT.json");assertTrue(!Files.exists(out)&&!Files.exists(intent),"NO_BOOTSTRAP_REPLAY");
 Path created=descriptor.getParent().resolve("SCHEMA-CREATED.json");String createdSha=fileSha(created);var c=JSON.readTree(Files.readAllBytes(created));assertEquals(commit,c.path("candidateCommit").asText());assertEquals(d.path("runId").asText(),c.path("runId").asText());assertEquals(args[1],c.path("runDescriptorSha256").asText());assertEquals(m.path("uuid").asText(),c.path("mysqlUuid").asText());assertEquals(port,c.path("mysqlPort").asInt());assertEquals(0,c.path("tablesCreated").asInt(-1));assertEquals(0,c.path("migrationsRun").asInt(-1));assertTrue(!c.path("writerActivated").asBoolean(true),"EMPTY_CREATED_RECEIPT_REQUIRED");
 String user=System.getenv("QF_V78_BOOTSTRAP_USER"),password=System.getenv("QF_V78_BOOTSTRAP_PASSWORD");assertEquals("root",user);assertTrue(password!=null,"PASSWORD_ENV_REQUIRED");
 String url="jdbc:mysql://127.0.0.1:"+port+"/"+schema+"?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
 var ds=new DriverManagerDataSource(url,user,password);var db=new JdbcTemplate(ds);identity(db,d,schema);
 assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()",Integer.class));
 Files.writeString(intent,JSON.writeValueAsString(Map.of("descriptorSha256",args[1],"candidateCommit",commit,"schema",schema,"automaticRetry",false)),StandardOpenOption.CREATE_NEW);
 var flyway=Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations(MIGRATIONS).target("78").load();assertEquals(78,flyway.migrate().migrationsExecuted);flyway.validate();
 CreditSchemaReadiness.requireInstalled(db);Map<String,Long> counts=tableCounts(db,schema);assertEquals(126,counts.size());assertEquals(CORE_TABLE_NAMES,counts.keySet());assertMigrationHistory(db);assertMigrationSeedSemantics(db);assertExpectedCountsAndEmptyBusinessData(counts);
 assertEquals(17,db.queryForObject("SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE()",Integer.class));
 var optional=new ClassPathResource(OPTIONAL_ANNOTATION_SQL);
 byte[] sql;
 try(var in=optional.getInputStream()){sql=in.readAllBytes();}
 // Pin the exact CRLF and LF variants of the same migration resource.
 assertTrue(Set.of("85eddf44f79d6b3ebbc6ee81c67bb5d29fbfd2263743db01058f7fac41bb508d",
                    "0b882f4812effbbbce9328b2c2955d0a81784c9bad3fe71c5e33c9fce70408c8").contains(sha(sql)),
     "OPTIONAL_ANNOTATION_SQL_PIN");
 try(var con=ds.getConnection()){ScriptUtils.executeSqlScript(con,new EncodedResource(optional,StandardCharsets.UTF_8));}
 assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM media_asset_annotation",Integer.class));var names=new ArrayList<>(tableCounts(db,schema).keySet());assertEquals(127,names.size());
 assertEquals(1,db.update("UPDATE p0_credit_cutover_state SET status='ACTIVE',activated_at=CURRENT_TIMESTAMP(6),evidence='SYNTHETIC_V78_EMPTY_SCHEMA_TEST' WHERE id=1 AND status='PREPARING'"));CreditSchemaReadiness.requireActive(db);identity(db,d,schema);
 var after=tableCounts(db,schema);assertEquals(0L,after.remove("media_asset_annotation"));assertEquals(counts,after);
 Map<String,Object> receipt=new LinkedHashMap<>();receipt.put("format","qf-c-v78-schema-activated-v1");receipt.put("runId",d.path("runId").asText());receipt.put("candidateCommit",commit);receipt.put("runDescriptorSha256",args[1]);receipt.put("schemaCreatedReceiptSha256",createdSha);receipt.put("jarSha256",args[3]);receipt.put("schema",schema);receipt.put("mysqlUuid",m.path("uuid").asText());receipt.put("mysqlPort",port);receipt.put("bindAddress","127.0.0.1");receipt.put("datadir",m.path("dataDir").asText());receipt.put("flywayVersion",78);receipt.put("flywayValidation","PASS");receipt.put("writerActivated",true);receipt.put("businessTablesEmptyBeforeAndAfter",true);receipt.put("migrationTableRowCounts",counts);receipt.put("baseTableCountAfterOptionalRuntimeSupport",127);receipt.put("baseTableSetAfterOptionalRuntimeSupportSha256",sha((String.join("\n",names)+"\n").getBytes(StandardCharsets.UTF_8)));receipt.put("tableNames",names);receipt.put("optionalRuntimeSupportSqlSha256",sha(sql));receipt.put("triggerCount",17);receipt.put("databaseTlsVerified",false);
 Files.write(out,JSON.writeValueAsBytes(receipt),StandardOpenOption.CREATE_NEW);System.out.println("V78_BOOTSTRAP_PASS tables127 triggers17 ACTIVE");
}
    private static final String MIGRATIONS = "classpath:db/migration";
    private static final String OPTIONAL_ANNOTATION_SQL = "db/optional/audio_version_annotations.sql";
    private static final Set<String> CORE_TABLE_NAMES = Set.of(
            "agent_admission_lock",
            "agent_chat_allowance",
            "agent_conversation",
            "agent_conversation_state",
            "agent_message",
            "agent_request_admission",
            "agent_semantic_index_job",
            "ai_capacity_job",
            "ai_capacity_model_usage",
            "ai_capacity_slot",
            "artist_profile",
            "artist_song_release",
            "avatar_generation_task",
            "cover_asset",
            "cover_edit_task",
            "creation_quote",
            "creation_quote_use",
            "creator",
            "creator_authing_identity",
            "creator_avatar",
            "creator_google_identity",
            "creator_oidc_identity",
            "creator_phone_binding",
            "creator_session",
            "credit_account",
            "credit_consumption",
            "credit_ledger",
            "credit_lock",
            "daily_quota",
            "discover_daily_play",
            "discover_song_comment",
            "discover_song_description",
            "discover_song_like",
            "discover_vocal_approval",
            "flyway_schema_history",
            "generation_attempt",
            "generation_audio_candidates",
            "generation_audio_reference",
            "generation_audio_source",
            "generation_music_preferences",
            "generation_task",
            "generation_worker_lock",
            "gift_daily_budget",
            "hot_song_metric",
            "hot_song_reaction",
            "image_moderation",
            "lyric_creative_plan",
            "lyric_revision",
            "lyrics_composition_request",
            "lyrics_preparation_candidate",
            "lyrics_preparation_control",
            "lyrics_preparation_job",
            "media_asset",
            "media_lyrics_timeline",
            "membership_gift",
            "membership_pack_carry",
            "membership_pack_payment",
            "membership_period",
            "membership_subscription",
            "model_usage_lock",
            "model_usage_reservation",
            "music_listening_feedback",
            "music_video_project",
            "music_video_shot",
            "music_work",
            "ops_user_entitlement_operation",
            "p0_credit_allocation",
            "p0_credit_batch",
            "p0_credit_cutover_state",
            "p0_credit_dispute",
            "p0_credit_financial_audit",
            "p0_credit_native_identity",
            "p0_credit_payment_binding",
            "p0_credit_recovery",
            "p0_credit_recovery_approval",
            "p0_credit_recovery_audit",
            "p0_credit_refund",
            "p0_credit_refund_return",
            "p0_credit_refund_terminal",
            "p0_credit_return",
            "p0_credit_writer_policy",
            "p0_legacy_debit_mapping",
            "p0_stripe_dispute_proof",
            "payment_inbox_attempt",
            "payment_inbox_review",
            "payment_order",
            "payment_reconciliation_cursor",
            "payment_risk_case",
            "payment_risk_event",
            "payment_risk_review",
            "payment_webhook_inbox",
            "quick_creation",
            "referral_pending",
            "rewrite_admission_lock",
            "rewrite_consumption",
            "section_edit",
            "share_link",
            "shared_download_entitlement",
            "site_event",
            "stripe_membership_checkout",
            "stripe_membership_payment",
            "stripe_membership_payment_review",
            "stripe_membership_upgrade",
            "summit_cover_attempt",
            "summit_cover_gate",
            "summit_creator_certificate",
            "summit_lyric_call",
            "summit_lyric_run",
            "summit_participant",
            "summit_pending_check_in",
            "summit_reward",
            "summit_reward_campaign",
            "summit_reward_code",
            "summit_reward_staff_limit",
            "summit_text_gate",
            "summit_work",
            "task_event_outbox",
            "text_moderation",
            "wechat_card_binding",
            "wechat_card_delivery",
            "welcome_dialog_receipt",
            "work_audio_selection",
            "work_cover",
            "work_music_preferences", "paypal_membership_checkout", "paypal_membership_payment");
    private static final Map<String, Long> MIGRATION_ROWS = Map.ofEntries(
            Map.entry("flyway_schema_history", 78L),
            Map.entry("model_usage_lock", 4L),
            Map.entry("credit_lock", 1L),
            Map.entry("rewrite_admission_lock", 1L),
            Map.entry("agent_admission_lock", 1L),
            Map.entry("p0_credit_writer_policy", 1L),
            Map.entry("p0_credit_cutover_state", 1L),
            Map.entry("ai_capacity_slot", 9000L),
            Map.entry("summit_reward_campaign", 1L),
            Map.entry("summit_cover_gate", 1L));

    private static void assertMigrationHistory(JdbcTemplate jdbc) {
        assertEquals(78, jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NOT NULL AND success=1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success=0", Integer.class));
        assertEquals(78, jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NOT NULL AND type='SQL'", Integer.class));
    }

    private static void assertMigrationSeedSemantics(JdbcTemplate jdbc) {
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(DISTINCT kind) FROM model_usage_lock WHERE kind IN ('MUSIC','LYRICS','TIMING','COVER')", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM model_usage_lock WHERE kind NOT IN ('MUSIC','LYRICS','TIMING','COVER')", Integer.class));
        assertEquals(3, jdbc.queryForObject("SELECT protocol FROM p0_credit_writer_policy WHERE id=1", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM p0_credit_writer_policy WHERE id=1 AND epoch IS NOT NULL AND CHAR_LENGTH(epoch)>0", Integer.class));
        assertEquals("PREPARING", jdbc.queryForObject("SELECT status FROM p0_credit_cutover_state WHERE id=1", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_capacity_slot WHERE job_id IS NOT NULL", Integer.class));
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT lane,purpose FROM ai_capacity_slot GROUP BY lane,purpose) seed_groups", Integer.class));
        assertEquals(118, jdbc.queryForObject("SELECT capacity FROM summit_reward_campaign WHERE id='new-york-2026'", Integer.class));
        assertEquals(110, jdbc.queryForObject("SELECT voucher_capacity FROM summit_reward_campaign WHERE id='new-york-2026'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT issued FROM summit_reward_campaign WHERE id='new-york-2026'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM summit_creator_certificate", Integer.class));
        List<Map<String, Object>> capacityGroups = jdbc.queryForList("SELECT lane,purpose,COUNT(*) slot_count,COUNT(job_id) assigned_count FROM ai_capacity_slot GROUP BY lane,purpose");
        assertEquals(6, capacityGroups.size());
        for (Map<String, Object> row : capacityGroups) {
            String lane = String.valueOf(row.get("lane"));
            String purpose = String.valueOf(row.get("purpose"));
            long expected = "ACTIVE".equals(purpose) ? 2000L : 1000L;
            assertTrue(List.of("LYRICS", "COVER", "AGENT").contains(lane));
            assertTrue(List.of("ACTIVE", "EXECUTE").contains(purpose));
            assertEquals(expected, ((Number) row.get("slot_count")).longValue());
            assertEquals(0L, ((Number) row.get("assigned_count")).longValue());
        }
    }

    private static void assertExpectedCountsAndEmptyBusinessData(Map<String, Long> counts) {
        assertEquals(MIGRATION_ROWS.keySet(), counts.entrySet().stream().filter(e -> e.getValue() > 0).map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()),
                "only the explicitly reviewed migration/control tables may contain rows before application tests");
        for (var expected : MIGRATION_ROWS.entrySet())
            assertEquals(expected.getValue(), counts.get(expected.getKey()), "migration seed count: " + expected.getKey());
        assertEquals(0L, counts.getOrDefault("summit_creator_certificate", -1L), "historical-business-derived migration seed must remain empty");
        for (var entry : counts.entrySet()) {
            if (!MIGRATION_ROWS.containsKey(entry.getKey()))
                assertEquals(0L, entry.getValue(), "unexpected data in table " + entry.getKey());
        }
    }

    private static Map<String, Long> tableCounts(JdbcTemplate jdbc, String schema) {
        List<String> names = jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME", String.class, schema);
        Map<String, Long> result = new LinkedHashMap<>();
        for (String table : names) {
            if (!table.matches("[A-Za-z0-9_]+")) throw new IllegalStateException("Unexpected table identifier in test schema");
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM `" + schema + "`.`" + table + "`", Long.class);
            result.put(table, count == null ? -1L : count);
        }
        return result;
    }


}
