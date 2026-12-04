package qa;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.identity.application.IdentityService;
import com.qingfeng.music.credits.FirstLoginCredits;
import com.qingfeng.music.infrastructure.persistence.identity.IdentityMapper;
import com.qingfeng.music.infrastructure.persistence.identity.MyBatisIdentityRepository;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import java.io.*;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.zip.*;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** C-executed, synthetic-only, one-shot population. No Spring application, schema setup or HTTP service. */
public final class SummitPopulationInitializer {
    private static String candidateCommit;
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final int PEOPLE=5000;
    private static final Set<String> TRIGGER_TABLES=Set.of("CREDIT_LEDGER","P0_CREDIT_NATIVE_IDENTITY","P0_CREDIT_REFUND",
            "P0_CREDIT_REFUND_RETURN","P0_CREDIT_REFUND_TERMINAL","P0_STRIPE_DISPUTE_PROOF","PAYMENT_INBOX_ATTEMPT","PAYMENT_INBOX_REVIEW");
    private static String run, schema;
    private static int committed, prepared, funded;
    private static Path output;
    private static final Map<String,Object> receipt=new LinkedHashMap<>();
    private static JsonNode visibilityReadback;
    private static List<String> rootTableNames;

    public static void main(String[] argv) {
        int code=1;
        try {
            Map<String,String> args=arguments(argv);
            Path descriptor=file(args,"--runtime","--runtime-sha256");
            JsonNode runtime=JSON.readTree(Files.readAllBytes(descriptor));
            candidateCommit=text(runtime,"candidateCommit");
            require(candidateCommit.matches("[a-f0-9]{40}")
                    && !text(runtime,"runId").equals("20261204T145800Z-3bc1204"),"FRESH_RUNTIME_CANDIDATE_REQUIRED");
            require(text(runtime,"format").equals("qf-c-v78-run-descriptor-v2"),"RUNTIME_FORMAT");
            require(text(runtime,"candidateCommit").equals(candidateCommit),"RUNTIME_CANDIDATE");
            run=text(runtime,"runId"); require(run.matches("[A-Za-z0-9_-]{8,100}"),"RUN_ID");
            schema=text(runtime.path("schemas"),"execution");require(schema.matches("qf_summit_[a-zA-Z0-9_]+"),"ISOLATED_SCHEMA");
            int formal=args.get("--scenario").equals("application-ceiling")?3300:1100;
            int warm=Integer.parseInt(args.get("--preheat"));require(warm>=2&&warm<=500,"BOUNDED_PREHEAT");
            receipt.put("format","qf-summit-load-initialization-v1");receipt.put("runId",run);receipt.put("candidateCommit",candidateCommit);
            receipt.put("scenario",args.get("--scenario"));receipt.put("formalCount",formal);receipt.put("preheatCount",warm);
            receipt.put("profileId",args.get("--scenario").equals("application-ceiling")
                    ?"application-capacity-ceiling-v1":"supplier-feasibility-90s-v1");
            receipt.put("syntheticOnly",true);receipt.put("nonProduction",true);receipt.put("schema",schema);
            receipt.put("initializationMethod","CONTROLLED_SYNTHETIC_SEED");receipt.put("startedUtc",Instant.now().toString());
            receipt.put("runtimeSha256",args.get("--runtime-sha256"));receipt.put("automaticRetryOrResume",false);
            receipt.put("sourceCompileAttestation","EXTERNAL_C_EXACT_SOURCE_JAVAC_REQUIRED");
            require(args.get("--grants-sha256").matches("[0-9a-f]{64}"),"INDEPENDENT_GRANTS_PIN_REQUIRED");
            checkReceipts(args,runtime);
            checkInventoryReadback(args,runtime,descriptor);
            checkClasses(file(args,"--jar","--jar-sha256"));receipt.put("jarSha256",args.get("--jar-sha256"));
            if(!args.containsKey("--execute")) {
                System.out.println("POPULATION_PLAN_ONLY candidate="+candidateCommit+" sessions=5000 formal="+formal+" preheat="+warm);
                return;
            }
            Path proposed=Path.of(args.get("--out")).toAbsolutePath().normalize();
            require(proposed.toString().replace('\\','/').toLowerCase(Locale.ROOT).startsWith("d:/it_ai/audits/")
                    &&proposed.toRealPath().equals(proposed)&&Files.isDirectory(proposed),"C_PRIVATE_D_OUTPUT_REQUIRED");
            try(var files=Files.list(proposed)){require(files.findAny().isEmpty(),"NEW_EMPTY_PRIVATE_OUTPUT_REQUIRED");}
            output=proposed;
            Files.writeString(output.resolve("SEED-STARTED.marker"),run+"\n"+candidateCommit+"\n",StandardOpenOption.CREATE_NEW);
            execute(args,runtime,formal,warm);
            receipt.put("status","INITIALIZATION_VERIFIED");code=0;
        } catch(Throwable failure) {
            receipt.put("status","HOLD_NO_AUTOMATIC_RESEED");receipt.put("failure",safe(failure));
            receipt.put("requiresIndependentCommitReadback",prepared>committed);
            System.err.println("POPULATION_INITIALIZER_HOLD "+safe(failure));
        } finally {
            receipt.put("committedCreatorsObserved",committed);receipt.put("preparedTransactions",prepared);
            receipt.put("fundedCreatorsObserved",funded);receipt.put("finishedUtc",Instant.now().toString());
            receipt.put("httpOrVendorOrVerifiedLoginCalls",0);receipt.put("schemaOrGrantChanges",0);
            if(output!=null) {
                try { atomic(output.resolve("initialization-receipt.json"),receipt); }
                catch(Throwable failure){System.err.println("POPULATION_RECEIPT_WRITE_FAILED");code=1;}
            }
        }
        System.exit(code);
    }

    private static void execute(Map<String,String> args,JsonNode runtime,int formal,int warm)throws Exception {
        JsonNode mysql=runtime.path("mysql");int port=mysql.path("port").asInt();
        require(text(mysql,"bindAddress").equals("127.0.0.1")&&port>=50000&&port<=59999,"C_LOOPBACK_TEST_INSTANCE_REQUIRED");
        require(text(mysql,"version").equals("8.0.46"),"MYSQL_VERSION_PIN");
        String user=env("QF_V76_EXECUTION_API_USER"),password=env("QF_V76_EXECUTION_API_PASSWORD");
        require(user.matches("[A-Za-z0-9_-]{1,32}")&&!user.equalsIgnoreCase("root"),"NONROOT_API_IDENTITY_REQUIRED");
        String url="jdbc:mysql://127.0.0.1:"+port+"/"+schema+"?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
                +"&useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=8000&autoReconnect=false&allowMultiQueries=false";
        var source=new DriverManagerDataSource(url,user,password);
        var db=new JdbcTemplate(source);var manager=new DataSourceTransactionManager(source);var tx=new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        try(Connection connection=source.getConnection();Statement s=connection.createStatement();ResultSet row=s.executeQuery(
                "SELECT VERSION(),@@server_uuid,@@port,@@bind_address,@@datadir,DATABASE(),@@read_only,@@super_read_only,CURRENT_USER(),CURRENT_ROLE()")) {
            require(row.next()&&row.getString(1).equals(text(mysql,"version"))&&row.getString(2).equals(text(mysql,"uuid"))
                    &&row.getInt(3)==port&&row.getString(4).equals("127.0.0.1")&&normalized(row.getString(5)).equals(normalized(text(mysql,"dataDir")))
                    &&row.getString(6).equals(schema)&&row.getInt(7)==0&&row.getInt(8)==0,"ACTUAL_INSTANCE_FENCE");
            require(row.getString(9).startsWith(user+"@")&&row.getString(10).equals("NONE"),"ACTUAL_API_USER_ROLE");
            receipt.put("mysqlUuid",row.getString(2));receipt.put("mysqlPort",port);receipt.put("currentUserSha256",sha(row.getString(9).getBytes(StandardCharsets.UTF_8)));
        }
        List<String> grants=db.queryForList("SHOW GRANTS",String.class);
        require(sha(JSON.writeValueAsBytes(grants)).equals(args.get("--grants-sha256")),"ACTUAL_GRANTS_PIN");
        for(String line:grants) {
            String grant=line.replace("`","").toUpperCase(Locale.ROOT);int on=grant.indexOf(" ON "),to=grant.indexOf(" TO ");
            require(grant.startsWith("GRANT ")&&on>0&&to>on&&!grant.contains("WITH GRANT OPTION"),"UNEXPECTED_GRANT");
            String privileges=grant.substring(6,on).replaceAll("\\([^)]*\\)","").trim(),scope=grant.substring(on+4,to).trim();
            if(scope.equals("*.*")){require(privileges.equals("USAGE"),"NO_GLOBAL_PRIVILEGE");continue;}
            require(scope.startsWith(schema.toUpperCase(Locale.ROOT)+"."),"OTHER_SCHEMA_GRANT");
            for(String privilege:privileges.split(",")) {
                String p=privilege.trim();require(Set.of("SELECT","INSERT","UPDATE","DELETE","TRIGGER").contains(p),"NO_DDL_OR_ADMIN_PRIVILEGE");
                if(scope.endsWith(".*"))require(p.equals("SELECT"),"NO_SCHEMA_WIDE_WRITES");
                if(p.equals("TRIGGER"))require(TRIGGER_TABLES.contains(scope.substring(scope.indexOf('.')+1)),"ONLY_APPROVED_TRIGGER_TABLES");
            }
        }
        receipt.put("grantsSha256",args.get("--grants-sha256"));
        require(db.queryForObject("SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success=1",Integer.class)==78
                &&number(db,"SELECT COUNT(*) FROM flyway_schema_history WHERE success=0")==0,"ACTUAL_V78");
        checkActorTables(db,grants,user);
        require(number(db,"SELECT protocol FROM p0_credit_writer_policy WHERE id=1")==3
                &&"ACTIVE".equals(db.queryForObject("SELECT status FROM p0_credit_cutover_state WHERE id=1",String.class))
                &&number(db,"SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE()")==17,"ACTIVE_WRITER_PROTOCOL_AND_TRIGGER_VISIBILITY");
        for(String table:List.of("creator","creator_session","credit_account","credit_ledger","p0_credit_batch","quick_creation","generation_task","payment_order"))
            require(number(db,"SELECT COUNT(*) FROM "+table)==0,"FRESH_BUSINESS_SCHEMA_REQUIRED_NO_RESUME");
        var ledger=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        var configuration=new org.apache.ibatis.session.Configuration();configuration.setMapUnderscoreToCamelCase(true);
        configuration.setLogImpl(NoLoggingImpl.class);configuration.addMapper(IdentityMapper.class);
        var factory=new SqlSessionFactoryBean();factory.setDataSource(source);factory.setConfiguration(configuration);
        var sessions=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        var identity=new IdentityService(new MyBatisIdentityRepository(sessions.getMapper(IdentityMapper.class)),
                new FirstLoginCredits((owner,amount,reference)->{throw new Rejected("GUEST_MUST_NOT_INVOKE_VERIFIED_WELCOME");},
                        owner->{throw new Rejected("GUEST_MUST_NOT_INVOKE_REFERRAL");}));
        List<Map<String,Object>> readers=new ArrayList<>(),formalRows=new ArrayList<>(),warmRows=new ArrayList<>();
        Set<String> owners=new HashSet<>(),tokens=new HashSet<>();
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(300);
        try(FileChannel journal=FileChannel.open(output.resolve("session-intents.private.jsonl"),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
            for(int index=0;index<PEOPLE;index++) {
                require(System.nanoTime()<deadline,"INITIALIZATION_BUDGET_EXCEEDED_HOLD_NO_RESUME");
                final boolean hasCredit=index<formal+warm;final IdentityApi.Session[] pending=new IdentityApi.Session[1];
                IdentityApi.Session created=tx.execute(status->{
                    IdentityApi.Session session=identity.create();pending[0]=session;
                    require(session.token().matches("[A-Za-z0-9_-]{43}")&&session.creatorId().matches("[0-9a-f-]{36}"),"ACTUAL_IDENTITY_RESULT");
                    String ref="summit-gift:"+run+":"+session.creatorId();require(ref.length()<=160,"REFERENCE_LENGTH");
                    // Durable private readback material before commit; contains only this run's synthetic bearer.
                    append(journal,Map.of("event","PREPARED","owner",session.creatorId(),"session",session.token(),"creditReference",ref,"amount",hasCredit?10:0));
                    prepared++;
                    if(hasCredit)ledger.credit(session.creatorId(),10,ref);
                    return session;
                });
                require(created!=null&&pending[0]!=null,"COMMIT_RESULT_REQUIRED");committed++;
                if(hasCredit)funded++;
                append(journal,Map.of("event","COMMIT_OBSERVED","owner",created.creatorId()));
                require(owners.add(created.creatorId())&&tokens.add(created.token()),"UNIQUE_REAL_IDENTITY_SESSION");
                require(identity.resolve(created.token()).filter(created.creatorId()::equals).isPresent(),"PERSISTED_SESSION_OWNER_READBACK");
                long balance=ledger.balance(created.creatorId());require(balance==(hasCredit?10:0),"ACTUAL_INITIAL_BALANCE");
                readers.add(Map.of("creatorId",created.creatorId(),"session",created.token(),"initialBalance",balance));
                if(index<formal)formalRows.add(assignment(created.creatorId()));
                else if(index<formal+warm)warmRows.add(assignment(created.creatorId()));
            }
        }
        require(number(db,"SELECT COUNT(*) FROM creator")==PEOPLE&&number(db,"SELECT COUNT(*) FROM creator_session")==PEOPLE,"ACTUAL_POPULATION_TOTAL");
        require(number(db,"SELECT COUNT(*) FROM credit_ledger WHERE entry_type='CREDIT'")==funded
                &&number(db,"SELECT COALESCE(SUM(amount),0) FROM credit_ledger")==10L*funded
                &&number(db,"SELECT COUNT(*) FROM credit_ledger WHERE entry_type<>'CREDIT'")==0
                &&number(db,"SELECT COALESCE(SUM(balance),0) FROM credit_account")==10L*funded,"ACTUAL_LEDGER_ACCOUNT_CONSERVATION");
        require(number(db,"SELECT COUNT(*) FROM p0_credit_batch")==funded
                &&number(db,"SELECT COUNT(*) FROM p0_credit_batch WHERE source_type='GIFT' AND original=10 AND consumed=0 AND adjusted=0 AND held=0 AND status='ACTIVE'")==funded
                &&number(db,"SELECT COUNT(*) FROM p0_credit_allocation")==0,"ACTUAL_GIFT_BATCH_CONSERVATION");
        for(String table:List.of("quick_creation","generation_task","payment_order","model_usage_reservation"))
            require(number(db,"SELECT COUNT(*) FROM "+table)==0,"NO_PRECREATED_ORDER_OR_TASK");
        Map<String,Object> population=Map.of("format","qf-summit-b-load-population-v1","runId",run,"candidateCommit",candidateCommit,
                "readers",readers,"formal",formalRows,"preheat",warmRows);
        Path populationFile=output.resolve("population.private.json");atomic(populationFile,population);
        receipt.put("populationSha256",sha(Files.readAllBytes(populationFile)));receipt.put("populationFile","population.private.json");
        receipt.put("sessionCount",PEOPLE);receipt.put("sessionOwnerBindingsVerified",true);receipt.put("fundingVerified",true);
        receipt.put("distinctSessionCreators",owners.size());
        receipt.put("totalGiftCredits",10L*funded);receipt.put("actualCreditRows",funded);receipt.put("actualGiftBatches",funded);
        receipt.put("actualDebitRows",0);receipt.put("verifiedWelcomeOrReferralCalls",0);receipt.put("requiresCPrivateStorageOrDpapiWrapping",true);
        receipt.put("containsSyntheticBearerOnlyInPrivateFiles",true);
        System.out.println("POPULATION_INITIALIZED sessions=5000 funded="+funded+" credits="+(10L*funded));
    }

    private static Map<String,Object> assignment(String owner) {
        String request=UUID.randomUUID().toString();
        return Map.of("creatorId",owner,"requestId",request,"draftKey",UUID.randomUUID().toString(),"marker","SUMMITC-"+request.replace("-",""));
    }
    private static void checkReceipts(Map<String,String> args,JsonNode runtime)throws Exception {
        JsonNode created=JSON.readTree(Files.readAllBytes(file(args,"--created","--created-sha256")));
        JsonNode active=JSON.readTree(Files.readAllBytes(file(args,"--activated","--activated-sha256")));
        for(JsonNode value:List.of(created,active)) {
            require(text(value,"runId").equals(run)&&text(value,"candidateCommit").equals(candidateCommit)
                    &&text(value,"runDescriptorSha256").equals(args.get("--runtime-sha256")),"RECEIPT_RUNTIME_BINDING");
            require(text(value,"mysqlUuid").equals(text(runtime.path("mysql"),"uuid"))
                    &&value.path("mysqlPort").asInt()==runtime.path("mysql").path("port").asInt(),"RECEIPT_INSTANCE_BINDING");
        }
        require(text(created,"format").equals("qf-c-v78-schema-created-v1")
                &&text(active,"format").equals("qf-c-v78-schema-activated-v1")
                &&text(active,"schema").equals(schema)
                &&text(active,"schemaCreatedReceiptSha256").equals(args.get("--created-sha256")),"CREATED_ACTIVATED_PIN_CHAIN");
        require(created.path("tablesCreated").asInt(-1)==0&&created.path("migrationsRun").asInt(-1)==0
                &&!created.path("writerActivated").asBoolean(true),"CREATED_EMPTY_PREBOOTSTRAP_RECEIPT");
        require(active.path("flywayVersion").asInt()==78&&text(active,"flywayValidation").equals("PASS")
                &&active.path("writerActivated").asBoolean(false)&&active.path("businessTablesEmptyBeforeAndAfter").asBoolean(false)
                &&active.path("baseTableCountAfterOptionalRuntimeSupport").asInt()==127
                &&text(active,"baseTableSetAfterOptionalRuntimeSupportSha256").equals(text(runtime.path("pins"),"postOptionalTableSetSha256")),
                "REAL_V78_ACTIVATION_AND_OPTIONAL_TABLES");
        receipt.put("createdReceiptSha256",args.get("--created-sha256"));receipt.put("activatedReceiptSha256",args.get("--activated-sha256"));
    }
    private static List<String> strings(JsonNode node,String name) {
        JsonNode entries=node.path(name);require(entries.isArray(),"STRING_ARRAY_REQUIRED_"+name);
        var result=new ArrayList<String>();
        for(JsonNode entry:entries){require(entry.isString(),"STRING_ITEM_REQUIRED_"+name);result.add(entry.asText());}
        return result;
    }
    private static void checkInventoryReadback(Map<String,String> args,JsonNode runtime,Path descriptor)throws Exception {
        Path path=file(args,"--table-visibility","--table-visibility-sha256");
        require(path.getParent().equals(descriptor.getParent()),"VISIBILITY_SAME_RUN_DIRECTORY");
        visibilityReadback=JSON.readTree(Files.readAllBytes(path));
        require(text(visibilityReadback,"format").equals("qf-c-v78-actor-table-visibility-v1")
                &&text(visibilityReadback,"runId").equals(run)&&text(visibilityReadback,"candidateCommit").equals(candidateCommit),"ROOT_READBACK_RUN_CANDIDATE");
        require(text(visibilityReadback,"mysqlUuid").equals(text(runtime.path("mysql"),"uuid"))
                &&visibilityReadback.path("mysqlPort").asInt()==runtime.path("mysql").path("port").asInt(),"ROOT_READBACK_INSTANCE");
        require(visibilityReadback.path("readOnly").asBoolean(false)&&visibilityReadback.path("noRowsQueried").asBoolean(false)
                &&visibilityReadback.path("noDdlOrGrantMutation").asBoolean(false)&&visibilityReadback.path("rootInventoryMatchesDescriptor").asBoolean(false)
                &&text(visibilityReadback,"rootCurrentUser").startsWith("root@"),"INDEPENDENT_ROOT_READBACK_REQUIRED");
        require(text(visibilityReadback,"executionSchema").equals(schema)
                ,"ROOT_READBACK_SCHEMA_PAIR");
        rootTableNames=strings(visibilityReadback,"rootTableNames");
        require(visibilityReadback.path("rootBaseTableCount").asInt()==127&&rootTableNames.size()==127
                &&rootTableNames.equals(new ArrayList<>(new TreeSet<>(rootTableNames)))
                &&rootTableNames.stream().allMatch(name->name.matches("[a-z0-9_]+")),"ROOT_FULL_127_SORTED_UNIQUE_TABLES");
        String pin=text(runtime.path("pins"),"postOptionalTableSetSha256");
        require(sha((String.join("\n",rootTableNames)+"\n").getBytes(StandardCharsets.UTF_8)).equals(pin)
                &&text(visibilityReadback,"rootTableSetSha256").equals(pin)
                &&text(visibilityReadback,"descriptorPostOptionalTableSetSha256").equals(pin),"ROOT_FULL_INVENTORY_ACTIVATION_RUNTIME_PIN");
        receipt.put("fullInventoryProof","INDEPENDENT_PINNED_ROOT_READBACK_AND_ACTIVATION");
        receipt.put("tableVisibilityReadbackSha256",args.get("--table-visibility-sha256"));
    }
    private static void checkActorTables(JdbcTemplate db,List<String> grants,String user) {
        JsonNode observed=null;
        require(visibilityReadback.path("actors").isArray(),"ACTOR_READBACK_ARRAY_REQUIRED");
        for(JsonNode actor:visibilityReadback.path("actors"))if(text(actor,"role").equals("execution-api")) {
            require(observed==null,"DUPLICATE_API_READBACK");observed=actor;
        }
        require(observed!=null&&text(observed,"username").equals(user)&&text(observed,"schema").equals(schema)
                &&observed.path("exit").asInt(-1)==0,"API_READBACK_IDENTITY_PIN");
        var expected=new TreeSet<String>();
        for(String line:grants) {
            String grant=line.replace("`","");int on=grant.indexOf(" ON "),to=grant.indexOf(" TO ");
            require(on>0&&to>on,"TABLE_GRANT_SCOPE_REQUIRED");String scope=grant.substring(on+4,to).trim();
            if(scope.equals("*.*"))continue;
            require(scope.startsWith(schema+"."),"TABLE_GRANT_SCHEMA_REQUIRED");String table=scope.substring(schema.length()+1);
            if(table.equals("*"))expected.addAll(rootTableNames);
            else {require(rootTableNames.contains(table),"TABLE_GRANT_OUTSIDE_ROOT_INVENTORY");expected.add(table);}
        }
        List<String> tables=db.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME",String.class);
        require(tables.equals(new ArrayList<>(expected))&&tables.equals(strings(observed,"visibleTableNames"))
                &&observed.path("visibleTableCount").asInt(-1)==tables.size(),"ACTUAL_API_GRANTS_DERIVED_VISIBLE_SET_PIN");
        for(String table:List.of("creator","creator_session","credit_account","credit_ledger","p0_credit_batch","p0_credit_allocation",
                "p0_credit_writer_policy","p0_credit_cutover_state","quick_creation","generation_task","payment_order","model_usage_reservation")) {
            require(expected.contains(table),"API_REQUIRED_TABLE_VISIBLE_"+table);
            db.queryForList("SELECT 1 FROM "+table+" WHERE 1=0",Integer.class);
        }
        receipt.put("actorVisibleBaseTableCount",tables.size());
        receipt.put("actorVisibleTableSetSha256",sha((String.join("\n",tables)+"\n").getBytes(StandardCharsets.UTF_8)));
        receipt.put("historicalGrantProvenance","EXTERNAL_C_ATTESTATION_REQUIRED");
    }
    private static void checkClasses(Path jar)throws Exception {
        Map<String,String> pins=new TreeMap<>();
        try(ZipFile zip=new ZipFile(jar.toFile())) {
            require(new String(entry(zip,"BOOT-INF/classes/release-commit.txt"),StandardCharsets.UTF_8).trim().equals(candidateCommit),"JAR_RELEASE_COMMIT");
            for(Class<?> type:List.of(IdentityApi.class,IdentityService.class,IdentityMapper.class,MyBatisIdentityRepository.class,
                    FirstLoginCredits.class,JdbcCreditsLedger.class,JdbcFencedCreditsLedger.class,JdbcTemplate.class,
                    DataSourceTransactionManager.class,SqlSessionFactoryBean.class,SqlSessionTemplate.class,ObjectMapper.class)) {
                String resource=type.getName().replace('.','/')+".class";
                var resources=Collections.list(type.getClassLoader().getResources(resource));require(resources.size()==1,"CLASS_SHADOWED");
                URL origin=type.getProtectionDomain().getCodeSource().getLocation();require(origin.getProtocol().equals("file"),"LOCAL_CLASS_SOURCE_REQUIRED");
                Path location=Path.of(origin.toURI()).toRealPath();require(location.toString().replace('\\','/').toLowerCase(Locale.ROOT).startsWith("d:/"),"FINAL_D_RUNTIME_REQUIRED");
                String expected;
                if(Files.isDirectory(location))expected=sha(entry(zip,"BOOT-INF/classes/"+resource));
                else {
                    byte[] library=entry(zip,"BOOT-INF/lib/"+location.getFileName());
                    require(sha(Files.readAllBytes(location)).equals(sha(library)),"DEPENDENCY_JAR_MISMATCH");
                    byte[] found=null;
                    try(ZipInputStream nested=new ZipInputStream(new ByteArrayInputStream(library))) {
                        for(ZipEntry item;(item=nested.getNextEntry())!=null;)if(item.getName().equals(resource)){found=nested.readAllBytes();break;}
                    }
                    require(found!=null,"FINAL_NESTED_CLASS_MISSING");expected=sha(found);
                }
                try(InputStream input=resources.get(0).openStream()){require(sha(input.readAllBytes()).equals(expected),"LOADED_CLASS_MISMATCH");}
                pins.put(type.getName(),expected);
            }
        }
        receipt.put("loadedClassSha256",pins);
    }
    private static Map<String,String> arguments(String[] argv) {
        Set<String> names=Set.of("--runtime","--runtime-sha256","--created","--created-sha256","--activated","--activated-sha256",
                "--jar","--jar-sha256","--grants-sha256","--table-visibility","--table-visibility-sha256","--scenario","--preheat","--out");
        Map<String,String> args=new LinkedHashMap<>();
        for(int i=0;i<argv.length;i++) {
            String key=argv[i];require(!args.containsKey(key),"DUPLICATE_ARGUMENT");
            if(key.equals("--execute"))args.put(key,"true");
            else {require(names.contains(key)&&i+1<argv.length,"ARGUMENT");args.put(key,argv[++i]);}
        }
        for(String key:names)require(args.containsKey(key),"MISSING_ARGUMENT");
        require(Set.of("application-ceiling","supplier90s").contains(args.get("--scenario")),"SCENARIO");return args;
    }
    private static Path file(Map<String,String> args,String name,String pin)throws Exception {
        Path path=Path.of(args.get(name)).toAbsolutePath().normalize();
        require(path.toString().replace('\\','/').toLowerCase(Locale.ROOT).startsWith("d:/")&&Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)
                    &&path.toRealPath().equals(path)&&args.get(pin).matches("[0-9a-f]{64}")&&sha(path).equals(args.get(pin)),"INPUT_FILE_PIN");return path;
    }
    private static long number(JdbcTemplate db,String sql){Long value=db.queryForObject(sql,Long.class);require(value!=null,"COUNT_REQUIRED");return value;}
    private static String text(JsonNode node,String key){JsonNode value=node.path(key);require(value.isString()&&!value.asText().isBlank(),"REQUIRED_FIELD_"+key);return value.asText();}
    private static String normalized(String value){return value.replace('\\','/').replaceAll("/+$","").toLowerCase(Locale.ROOT);}
    private static String env(String name){String value=System.getenv(name);require(value!=null&&!value.isBlank(),"CREDENTIAL_ENV_REQUIRED");return value;}
    private static void append(FileChannel out,Object value){try{byte[] bytes=(JSON.writeValueAsString(value)+"\n").getBytes(StandardCharsets.UTF_8);ByteBuffer b=ByteBuffer.wrap(bytes);while(b.hasRemaining())out.write(b);out.force(true);}catch(IOException error){throw new Rejected("PRIVATE_INTENT_WRITE_FAILED");}}
    private static void atomic(Path target,Object value)throws Exception {Path tmp=target.resolveSibling(target.getFileName()+".tmp");require(!Files.exists(target)&&!Files.exists(tmp),"NEW_EVIDENCE_FILE_REQUIRED");Files.write(tmp,JSON.writeValueAsBytes(value),StandardOpenOption.CREATE_NEW);Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE);}
    private static byte[] entry(ZipFile zip,String name)throws IOException {ZipEntry item=zip.getEntry(name);require(item!=null,"JAR_ENTRY_REQUIRED");try(InputStream in=zip.getInputStream(item)){return in.readAllBytes();}}
    private static String sha(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception error){throw new IllegalStateException();}}
    private static String sha(Path path)throws Exception {MessageDigest digest=MessageDigest.getInstance("SHA-256");try(InputStream input=Files.newInputStream(path)){byte[] buffer=new byte[65536];for(int n;(n=input.read(buffer))!=-1;)digest.update(buffer,0,n);}return HexFormat.of().formatHex(digest.digest());}
    private static void require(boolean ok,String code){if(!ok)throw new Rejected(code);}
    private static String safe(Throwable failure){if(failure instanceof Rejected r)return r.code;for(Throwable c=failure;c!=null;c=c.getCause())if(c instanceof SQLException s)return "SQL_"+s.getSQLState()+"_"+s.getErrorCode();return failure.getClass().getSimpleName();}
    private static final class Rejected extends RuntimeException {final String code;Rejected(String code){super(code);this.code=code;}}
}
