package com.qingfeng.music.server.security;

import com.qingfeng.music.server.sharing.YoutubePublisher;
import com.qingfeng.music.server.agent.AgentAdmission;
import com.qingfeng.music.server.agent.JdbcAgentAdmission;
import com.qingfeng.music.server.agent.RedisAgentAdmission;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcCreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.common.exception.DomainException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.MaintNotificationsConfig;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.SslOptions;
import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.protocol.ProtocolVersion;
import io.lettuce.core.resource.DefaultClientResources;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;
import javax.net.ssl.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import tools.jackson.databind.ObjectMapper;

/** External synthetic-only storage probe. No Spring application, HTTP client calls or Redis lifecycle commands. */
public final class ActualRedisLoginProbe {
    private static String candidateCommit;
    private static final String HOST = "127.0.0.1";
    private static int redisPort;
    private static final String REDIS_VERSION = "8.2.11";
    private static final String STARTED = "qf.synthetic.started";
    private static final String ISSUER = "https://auth.redis-fixture.invalid/oidc";
    private static final String CLIENT = "redis-probe-client";
    private static final long LIMIT_NANOS = TimeUnit.SECONDS.toNanos(120);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger ASSERTIONS = new AtomicInteger();
    private static final List<String> PRODUCT_CLASSES = List.of(
            "com.qingfeng.music.server.security.SharedLoginState",
            "com.qingfeng.music.server.security.SharedLoginState$Claim",
            "com.qingfeng.music.server.security.SharedLoginState$Purpose",
            "com.qingfeng.music.server.security.RedisOAuthAuthorizationRequests",
            "com.qingfeng.music.server.security.RedisOAuthAuthorizationRequests$Saved",
            "com.qingfeng.music.server.security.RedisLoginAdmission",
            "com.qingfeng.music.server.security.RedisNativeLoginBudget",
            "com.qingfeng.music.server.security.NativeLoginRateLimiter",
            "com.qingfeng.music.server.security.NativeLoginRateLimiter$Rule",
            "com.qingfeng.music.server.security.LoginTrafficPolicy",
            "com.qingfeng.music.server.security.CreatorSessionFilter",
            "com.qingfeng.music.server.security.SmsBridgeService",
            "com.qingfeng.music.server.security.SmsBridgeService$Reservation",
            "com.qingfeng.music.server.sharing.YoutubePublisher",
            "com.qingfeng.music.server.sharing.YoutubeGateway",
            "com.qingfeng.music.server.security.RedisApiRateGate",
            "com.qingfeng.music.server.agent.AgentAdmission",
            "com.qingfeng.music.server.agent.AgentAdmission$Ticket",
            "com.qingfeng.music.server.agent.AgentAdmission$Limits",
            "com.qingfeng.music.server.agent.JdbcAgentAdmission",
            "com.qingfeng.music.server.agent.RedisAgentAdmission");

    private final Map<String,Object> report = new LinkedHashMap<>();
    private final List<Map<String,Object>> cases = new ArrayList<>();
    private final List<Node> nodes = new ArrayList<>();
    private final String namespace = "redis-probe-" + UUID.randomUUID();
    private long began;
    private String aesKey;
    private TrustManagerFactory trust;
    private StringRedisTemplate first, second;
    private SharedLoginState a, b;
    private ExecutorService pool;
    private Path output;

    public static void main(String[] argv) {
        ActualRedisLoginProbe probe = new ActualRedisLoginProbe();
        int exit = 1;
        try {
            Map<String,String> args = arguments(argv);
            candidateCommit = args.get("--commit");
            require(candidateCommit.matches("[a-f0-9]{40}"), "EXPECTED_COMMIT_REQUIRED");
            redisPort = Integer.parseInt(args.get("--redis-port"));
            require(redisPort >= 1024 && redisPort <= 65535 && redisPort != 6379, "ISOLATED_REDIS_PORT_REQUIRED");
            probe.output = privateOutput(args.get("--output"));
            probe.report.put("format", "qf-actual-redis-login-probe-v1");
            probe.report.put("candidateCommit", candidateCommit);
            probe.report.put("startedUtc", Instant.now().toString());
            probe.report.put("scope", "TWO_INDEPENDENT_CONNECTION_FACTORIES_REAL_REDIS_STORAGE");
            probe.report.put("twoRealApiProcesses", false);
            probe.report.put("httpOrAlbFailoverTested", false);
            probe.report.put("kernelEgressIsolation", false);
            probe.report.put("cloudOrProviderCalls", 0);
            probe.report.put("actualYoutubeUpload", false);
            probe.report.put("persistentRestartOrAofRecoveryTested", false);
            probe.report.put("cases", probe.cases);
            probe.verifyFilesAndClasspath(args);
            if (!args.containsKey("--execute")) {
                probe.report.put("status", "PLAN_ONLY_NO_ENV_SECRETS_NO_CONNECTIONS");
                exit = 0;
            } else {
                probe.execute(args);
                probe.report.put("status", "PASS");
                exit = 0;
            }
        } catch (Throwable failure) {
            probe.report.put("status", "FAIL_CLOSED");
            probe.report.put("failure", safeFailure(failure));
        } finally {
            List<String> cleanup = probe.closeOwnedClients();
            probe.report.put("cleanupFailures", cleanup);
            if (!cleanup.isEmpty()) { probe.report.put("status", "CLEANUP_FAILED"); exit = 1; }
            probe.report.put("finishedUtc", Instant.now().toString());
            probe.report.put("caseCount", probe.cases.size());
            probe.report.put("assertionCount", ASSERTIONS.get());
            probe.report.put("redisLifecycleCommands", 0);
            probe.report.put("globalDatabaseClearCommands", 0);
            try {
                if (probe.output != null) Files.write(probe.output, JSON.writeValueAsBytes(probe.report),
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                System.out.println("REDIS_STORAGE_PROBE " + probe.report.getOrDefault("status", "FAILED")
                        + " cases=" + probe.cases.size() + " assertions=" + ASSERTIONS.get());
            } catch (Throwable failure) {
                System.err.println("REDIS_STORAGE_PROBE_EVIDENCE_WRITE_FAILED"); exit = 1;
            }
        }
        System.exit(exit);
    }

    private static Map<String,String> arguments(String[] argv) {
        Set<String> keys = Set.of("--jar", "--jar-sha256", "--unpacked", "--source", "--source-sha256",
                "--ca", "--ca-sha256", "--run", "--output", "--commit", "--redis-port");
        Map<String,String> args = new LinkedHashMap<>();
        for (int i=0; i<argv.length; i++) {
            String name = argv[i];
            require(!args.containsKey(name), "DUPLICATE_ARGUMENT");
            if (name.equals("--execute")) args.put(name, "true");
            else { require(keys.contains(name) && i+1<argv.length, "INVALID_ARGUMENT"); args.put(name, argv[++i]); }
        }
        for (String name : keys) require(args.containsKey(name), "MISSING_ARGUMENT");
        require(args.get("--run").matches("r[0-9a-f]{12}"), "INVALID_FIXTURE_OWNER");
        for (String name : List.of("--jar-sha256", "--source-sha256", "--ca-sha256"))
            require(args.get(name).matches("[0-9a-f]{64}"), "INVALID_SHA256");
        return args;
    }

    private static Path privateOutput(String value) throws IOException {
        require(value != null, "EVIDENCE_PATH_REQUIRED");
        Path target = Path.of(value).toAbsolutePath().normalize();
        require(target.toString().replace('\\','/').toLowerCase(Locale.ROOT).startsWith("d:/it_ai/audits/"), "EVIDENCE_OUTSIDE_D_AUDIT");
        require(!Files.exists(target, LinkOption.NOFOLLOW_LINKS), "NEW_EVIDENCE_FILE_REQUIRED");
        require(Files.isDirectory(target.getParent(), LinkOption.NOFOLLOW_LINKS), "PRIVATE_RUN_DIRECTORY_REQUIRED");
        require(target.getParent().toRealPath().equals(target.getParent()), "EVIDENCE_REPARSE_PATH_REJECTED");
        return target;
    }

    private static Path inputFile(String value, String sha) throws Exception {
        Path path = Path.of(value).toAbsolutePath().normalize();
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && path.toRealPath().equals(path), "REGULAR_LOCAL_FILE_REQUIRED");
        require(path.toString().replace('\\','/').toLowerCase(Locale.ROOT).startsWith("d:/"), "D_INPUT_REQUIRED");
        require(hash(path).equals(sha), "INPUT_SHA_MISMATCH");
        return path;
    }

    private void verifyFilesAndClasspath(Map<String,String> args) throws Exception {
        Path jar = inputFile(args.get("--jar"), args.get("--jar-sha256"));
        Path source = inputFile(args.get("--source"), args.get("--source-sha256"));
        Path ca = inputFile(args.get("--ca"), args.get("--ca-sha256"));
        Path unpacked = Path.of(args.get("--unpacked")).toRealPath();
        require(unpacked.toString().replace('\\','/').toLowerCase(Locale.ROOT).startsWith("d:/"), "D_RUNTIME_REQUIRED");
        Path classes = unpacked.resolve("BOOT-INF/classes").toRealPath();
        Path libs = unpacked.resolve("BOOT-INF/lib").toRealPath();
        Path self = Path.of(ActualRedisLoginProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        require(Files.isDirectory(self) && !self.equals(classes), "EXTERNAL_PROBE_CLASS_DIRECTORY_REQUIRED");
        try (var paths = Files.walk(self)) {
            for (Path p : paths.filter(Files::isRegularFile).toList()) {
                String relative = self.relativize(p).toString().replace('\\','/');
                require(relative.matches("com/qingfeng/music/server/security/ActualRedisLoginProbe(?:\\$[A-Za-z0-9_]+)?\\.class"),
                        "UNAPPROVED_AUDIT_CLASSPATH_FILE");
            }
        }
        Set<Path> approved = new HashSet<>(Set.of(self, classes));
        Map<String,String> libPins = new TreeMap<>(), classPins = new TreeMap<>(), allClassPins = new TreeMap<>();
        ClassLoader loader = ActualRedisLoginProbe.class.getClassLoader();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            String release = new String(entry(zip, "BOOT-INF/classes/release-commit.txt"), StandardCharsets.UTF_8).trim();
            require(candidateCommit.equals(release), "JAR_RELEASE_COMMIT_MISMATCH");
            for (var item : Collections.list(zip.entries())) {
                if (!item.isDirectory() && item.getName().startsWith("BOOT-INF/classes/") && item.getName().endsWith(".class")) {
                    String resource=item.getName().substring("BOOT-INF/classes/".length());
                    Path extracted=classes.resolve(resource).toRealPath();
                    require(extracted.startsWith(classes),"CLASS_ESCAPES_CANDIDATE_RUNTIME");
                    String pin;
                    try (InputStream in=zip.getInputStream(item)) { pin=hash(in); }
                    require(hash(extracted).equals(pin),"EXTRACTED_CLASS_DIFFERS_FROM_FINAL_JAR");
                    require(allClassPins.put(resource,pin)==null,"DUPLICATE_FINAL_CLASS_ENTRY");
                }
                if (!item.isDirectory() && item.getName().matches("BOOT-INF/lib/[^/]+\\.jar")) {
                    String file = item.getName().substring("BOOT-INF/lib/".length());
                    Path dependency = libs.resolve(file).toRealPath();
                    String pin;
                    try (InputStream in = zip.getInputStream(item)) { pin = hash(in); }
                    require(hash(dependency).equals(pin), "DEPENDENCY_DIFFERS_FROM_FINAL_JAR");
                    require(libPins.put(file, pin) == null && approved.add(dependency), "DUPLICATE_DEPENDENCY");
                }
            }
            require(libPins.containsKey("spring-data-redis-4.1.2.jar")
                    && libPins.containsKey("lettuce-core-7.5.2.RELEASE.jar"), "UNREVIEWED_REDIS_DEPENDENCY_VERSION");
            for (String name : PRODUCT_CLASSES) {
                String resource = name.replace('.','/') + ".class";
                String expected = hash(new ByteArrayInputStream(entry(zip, "BOOT-INF/classes/"+resource)));
                var locations = Collections.list(loader.getResources(resource));
                require(locations.size()==1, "PRODUCT_CLASS_SHADOWED_OR_MISSING");
                URL url = locations.get(0);
                require(url.getProtocol().equals("file") && Path.of(url.toURI()).toRealPath().equals(classes.resolve(resource).toRealPath()),
                        "PRODUCT_CLASS_OUTSIDE_FINAL_JAR_RUNTIME");
                try (InputStream in=url.openStream()) { require(hash(in).equals(expected), "PRODUCT_CLASS_SHA_MISMATCH"); }
                classPins.put(name, expected);
            }
        }
        try (var paths=Files.walk(classes)) {
            Set<String> extracted=new HashSet<>();
            for (Path file:paths.filter(p->Files.isRegularFile(p) && p.toString().endsWith(".class")).toList())
                extracted.add(classes.relativize(file).toString().replace('\\','/'));
            require(extracted.equals(allClassPins.keySet()),"EXTRA_OR_MISSING_EXTRACTED_PRODUCT_CLASS");
        }
        Set<Path> actual = new HashSet<>();
        for (String raw : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
            Path path = Path.of(raw).toRealPath();
            require(actual.add(path), "DUPLICATE_CLASSPATH_ENTRY");
        }
        require(actual.equals(approved), "ONLY_FINAL_JAR_AND_EXTERNAL_PROBE_CLASSPATH_ALLOWED");
        report.put("finalJarSha256", args.get("--jar-sha256"));
        report.put("sourceSha256", args.get("--source-sha256"));
        report.put("sourceCompileProvenance", "EXTERNAL_C_EXACT_JAVAC_ATTESTATION_REQUIRED");
        report.put("probeClassSha256", hash(self.resolve(ActualRedisLoginProbe.class.getName().replace('.','/')+".class")));
        report.put("productClassSha256", classPins); report.put("dependencyJarSha256", libPins);
        report.put("allExtractedClassCount",allClassPins.size());
        report.put("allExtractedClassInventorySha256",digest(allClassPins.entrySet().stream()
                .map(item->item.getKey()+" "+item.getValue()+"\n").collect(java.util.stream.Collectors.joining())));
        report.put("caSha256", args.get("--ca-sha256")); report.put("fixtureOwner", args.get("--run"));
        report.put("transport", Map.of("host",HOST,"port",redisPort,"database",0,"tls",true,"verifyPeer","FULL",
                "clientCertificate",false,"autoReconnect",false,"commandTimeoutMillis",2000));
        // Parse only the public CA in plan mode. Credentials are read only in execute().
        try (InputStream in=Files.newInputStream(ca)) {
            var certificates=CertificateFactory.getInstance("X.509").generateCertificates(in);
            require(certificates.size()==1, "ONE_SYNTHETIC_CA_REQUIRED");
            X509Certificate cert=(X509Certificate)certificates.iterator().next();
            cert.checkValidity(); require(cert.getBasicConstraints()>=0, "CA_CERTIFICATE_REQUIRED");
            KeyStore store=KeyStore.getInstance(KeyStore.getDefaultType()); store.load(null,null); store.setCertificateEntry("fixture",cert);
            trust=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); trust.init(store);
        }
    }

    private void execute(Map<String,String> args) throws Exception {
        began=System.nanoTime();
        String username=secret("QF_REDIS_PROBE_USERNAME"), password=secret("QF_REDIS_PROBE_PASSWORD");
        require(username.equals("qftest_"+args.get("--run")), "FIXTURE_APP_IDENTITY_REQUIRED");
        require(password.length()>=16 && password.length()<=256, "SYNTHETIC_ACL_PASSWORD_REQUIRED");
        aesKey=secret("QF_REDIS_PROBE_AES256_BASE64");
        byte[] decoded=Base64.getDecoder().decode(aesKey);
        require(decoded.length==32, "AES256_KEY_REQUIRED"); Arrays.fill(decoded,(byte)0);
        one("STRICT_TLS_AND_HOSTNAME", () -> {
            tlsHandshake(trust,HOST);
            expect(SSLHandshakeException.class, () -> tlsHandshake(trust,"wrong.redis-fixture.invalid"));
            KeyStore empty=KeyStore.getInstance(KeyStore.getDefaultType()); empty.load(null,null);
            TrustManagerFactory noTrust=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); noTrust.init(empty);
            expect(SSLException.class, () -> tlsHandshake(noTrust,HOST));
        });
        Node nodeA=node(username,password,"a"), nodeB=node(username,password,"b");
        require(nodeA.factory!=nodeB.factory && nodeA.resources!=nodeB.resources, "INDEPENDENT_FACTORIES_REQUIRED");
        first=nodeA.redis; second=nodeB.redis;
        one("TWO_AUTHENTICATED_CLIENTS_AND_FIXTURE_VERSION", () -> {
            String id=null;
            for (StringRedisTemplate redis : List.of(first,second)) {
                try (var connection=redis.getConnectionFactory().getConnection()) {
                    equal("PONG",connection.ping(),"APP_AUTH_PING");
                    Properties info=connection.serverCommands().info("server");
                    equal(REDIS_VERSION,info.getProperty("redis_version"),"REDIS_VERSION");
                    String run=info.getProperty("run_id"); require(run!=null && run.matches("[0-9a-f]{40}"),"REDIS_RUN_ID");
                    if (id==null) id=run; else equal(id,run,"SAME_REDIS_SERVER");
                }
            }
            report.put("independentConnectionFactories",2);
            report.put("sameRedisServerRunIdSha256",digest(id));
            report.put("appIdentityProof","SUCCESSFUL_AUTH_PLUS_UNKNOWN_USER_AND_BAD_PASSWORD_REJECTION");
        });
        a=new SharedLoginState(first,aesKey); b=new SharedLoginState(second,aesKey);
        pool=Executors.newFixedThreadPool(2, task -> { Thread thread=new Thread(task,"actual-redis-probe-race"); thread.setDaemon(false); return thread; });
        one("ACL_UNKNOWN_IDENTITY_BAD_PASSWORD_AND_NOPERM_FAIL_CLOSED", () -> {
            for (String[] bad : List.of(new String[]{"absent_"+UUID.randomUUID(),password},new String[]{username,password+"!"})) {
                Node invalid=node(bad[0],bad[1],"negative");
                RuntimeException rejected=expect(RuntimeException.class, () -> {
                    try (var connection=invalid.factory.getConnection()) { connection.ping(); }
                });
                require(hasToken(rejected,"WRONGPASS"),"AUTH_FAILURE_MUST_BE_EXPLICIT_WRONGPASS");
                expect(SharedLoginState.Unavailable.class, () -> new SharedLoginState(invalid.redis,aesKey).take(binding()));
                expect(SharedLoginState.Unavailable.class, () -> new RedisNativeLoginBudget(invalid.redis)
                        .reserve(List.of(new NativeLoginRateLimiter.Rule(namespace+":bad-auth",1,10000)),32768));
            }
            RuntimeException denied=expect(RuntimeException.class, () -> first.opsForValue().get("not-allowed:"+namespace));
            require(hasToken(denied,"NOPERM"),"ACL_FAILURE_MUST_NOT_BECOME_BUDGET_LIMIT");
        });
        one("NATIVE_CLAIM_CROSS_CONNECTION_EXCLUSIVE_CONSUMPTION",this::nativeClaims);
        one("ENCRYPTION_WRONG_KEY_AND_BINDING_REJECTED",this::wrongKeyAndBinding);
        one("OAUTH_CROSS_SESSION_PROVIDER_AND_CONCURRENT_ONCE",this::oauthCallbacks);
        one("SHARED_PURPOSE_AND_NONCE_ISOLATION",this::purposeIsolation);
        one("INVITE_SHARED_AND_CONCURRENT_BUDGET",this::invites);
        one("SMS_SENT_AND_UNKNOWN_RECEIPTS_NO_REDELIVERY",this::sms);
        one("NATIVE_BUDGET_SHARED_ATOMIC_AND_CONCURRENT",this::nativeBudget);
        one("YOUTUBE_30_DAY_CREDENTIAL_AND_7_DAY_RECEIPT_RETENTION",this::youtubeRetention);
        one("HTTP_RATE_GATE_ATOMIC_CROSS_CONNECTION", () -> {
            long at=redisMillis(); if(at%60000>55000)Thread.sleep(60050-at%60000);
            String key="redis-agent-probe:"+UUID.randomUUID();
            var left=new RedisApiRateGate(first); var right=new RedisApiRateGate(second);
            require(left.allow(key,2) && right.allow(key,2) && !left.allow(key,2),"SHARED_HTTP_RATE_LIMIT");
        });
        one("AGENT_REAL_MYSQL_RESERVATION_REDIS_GATES_REPLAY_AND_FAIL_CLOSED", () -> agentMysql(username,password));
        require(cases.size()==13,"ALL_REQUIRED_CASES_MUST_EXECUTE");
        report.put("syntheticRecordsRetainedUntilTheirTtls",true);
        report.put("realEmailSmsOrOAuthTokenRequests",0);
        report.put("connectionFactoryFailureTestsAreNotNetworkFaultInjection",true);
    }


    private String privateEnv(String name) {
        String value=System.getenv(name); require(value!=null&&!value.isBlank(),"REQUIRED_PRIVATE_AGENT_INPUT");return value;
    }
    private void agentMysql(String username,String password) throws Exception {
        Path descriptor=inputFile(privateEnv("QF_REDIS_AGENT_DESCRIPTOR_FILE"),privateEnv("QF_REDIS_AGENT_DESCRIPTOR_SHA256"));
        var context=JSON.readTree(Files.readAllBytes(descriptor));
        require(candidateCommit.equals(context.path("candidateCommit").asText()),"AGENT_DB_CANDIDATE_PIN");
        var mysql=context.path("mysql");String schema=context.path("schemas").path("execution").asText();
        int port=mysql.path("port").asInt();
        require("127.0.0.1".equals(mysql.path("bindAddress").asText()) && port>=20000 && port<=65535
                && schema.matches("qf_summit_[a-z0-9_]+") && "8.0.46".equals(mysql.path("version").asText()),"SYNTHETIC_AGENT_DB_ONLY");
        String user=privateEnv("QF_REDIS_AGENT_DB_USER");
        require(user.matches("c_[a-z0-9_]{1,60}"),"NONROOT_SYNTHETIC_AGENT_USER_REQUIRED");
        String[] owners={privateEnv("QF_REDIS_AGENT_OWNER_A"),privateEnv("QF_REDIS_AGENT_OWNER_B")};
        String[] conversations={privateEnv("QF_REDIS_AGENT_CONVERSATION_A"),privateEnv("QF_REDIS_AGENT_CONVERSATION_B")};
        for(String value:List.of(owners[0],owners[1],conversations[0],conversations[1]))UUID.fromString(value);
        require(!owners[0].equals(owners[1]) && !conversations[0].equals(conversations[1]),"TWO_DISTINCT_SYNTHETIC_ACTORS_REQUIRED");
        var data=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/"+schema
                +"?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=8000&serverTimezone=UTC",
                user,privateEnv("QF_REDIS_AGENT_DB_PASSWORD"));
        data.setDriverClassName("com.mysql.cj.jdbc.Driver");
        var db=new JdbcTemplate(data);var tx=new TransactionTemplate(new DataSourceTransactionManager(data));
        var identity=db.queryForMap("SELECT @@server_uuid AS uuid,@@port AS port,@@bind_address AS bind_address,@@datadir AS datadir,DATABASE() AS db,CURRENT_USER() AS actor,CURRENT_ROLE() AS role,VERSION() AS version");
        require(mysql.path("uuid").asText().equals(String.valueOf(identity.get("uuid")))
                && port==((Number)identity.get("port")).intValue() && "127.0.0.1".equals(identity.get("bind_address"))
                && schema.equals(identity.get("db")) && (user+"@127.0.0.1").equals(identity.get("actor"))
                && "NONE".equals(identity.get("role")) && "8.0.46".equals(identity.get("version")),"ACTUAL_AGENT_DB_IDENTITY");
        require(Path.of(mysql.path("dataDir").asText()).toAbsolutePath().normalize().equals(
                Path.of(identity.get("datadir").toString()).toAbsolutePath().normalize()),"ACTUAL_AGENT_DATADIR_PIN");
        equal(78,db.queryForObject("SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success=1",Integer.class),"AGENT_SCHEMA_V78");
        equal("ACTIVE",db.queryForObject("SELECT status FROM p0_credit_cutover_state WHERE id=1",String.class),"AGENT_FENCED_WRITER_ACTIVE");
        equal(3,db.queryForObject("SELECT protocol FROM p0_credit_writer_policy WHERE id=1",Integer.class),"AGENT_PROTOCOL_THREE");
        for(int i=0;i<2;i++) {
            equal(1,db.queryForObject("SELECT COUNT(*) FROM agent_conversation WHERE id=? AND creator_id=?",Integer.class,conversations[i],owners[i]),"EXTERNALLY_CREATED_AGENT_CONVERSATION");
            equal(0,db.queryForObject("SELECT COUNT(*) FROM agent_request_admission WHERE conversation_id=?",Integer.class,conversations[i]),"FRESH_CONVERSATION_NO_RETRY");
        }
        var fenced=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        Map<String,List<Map<String,Object>>> oldLedger=new LinkedHashMap<>();Map<String,Long> balances=new LinkedHashMap<>();
        for(String owner:owners) {
            oldLedger.put(owner,db.queryForList("SELECT entry_type,reference_id,amount FROM credit_ledger WHERE owner_id=? ORDER BY entry_type,reference_id",owner));
            balances.put(owner,fenced.balance(owner));
        }
        String firstKey=UUID.randomUUID().toString(),secondKey=UUID.randomUUID().toString(),failureKey=UUID.randomUUID().toString();
        Files.writeString(output.resolveSibling(output.getFileName().toString()+".agent-intent.json"),JSON.writeValueAsString(Map.of(
                "candidateCommit",candidateCommit,"descriptorSha256",hash(descriptor),"owners",List.of(owners),"conversations",List.of(conversations),
                "requestKeys",List.of(firstKey,secondKey,failureKey))),StandardOpenOption.CREATE_NEW);
        // A deliberately tighter Redis gate proves rejection reaches Redis, not just the DB cap.
        var durableLimits=new AgentAdmission.Limits(64,8,600,60,1000000000L,100000000L,1024,Duration.ofSeconds(60));
        var redisLimits=new AgentAdmission.Limits(1,1,60,60,1000000000L,100000000L,1024,Duration.ofSeconds(60));
        var durableA=new JdbcAgentAdmission(db,tx,durableLimits,ZoneOffset.UTC).withCredits(fenced);
        var durableB=new JdbcAgentAdmission(db,tx,durableLimits,ZoneOffset.UTC).withCredits(fenced);
        var left=new RedisAgentAdmission(durableA,first,redisLimits,"qingfeng");
        var right=new RedisAgentAdmission(durableB,second,redisLimits,"qingfeng");
        String text="Synthetic Redis admission probe; no model or tool call.";
        var ticket=left.acquire(owners[0],conversations[0],firstKey,text,"en");
        equal("RESERVED",db.queryForObject("SELECT state FROM agent_request_admission WHERE id=?",String.class,ticket.id()),"DB_RESERVATION_COMMITTED");
        equal("AGENT_TURN_IN_PROGRESS",expect(DomainException.class,()->right.acquire(owners[0],conversations[0],firstKey,text,"en")).code(),"ACTIVE_SAME_REQUEST_NOT_REEXECUTED");
        equal("AGENT_BUSY",expect(DomainException.class,()->right.acquire(owners[1],conversations[1],secondKey,text,"en")).code(),"SHARED_REDIS_SLOT_DENIED");
        equal(0,db.queryForObject("SELECT COUNT(*) FROM agent_request_admission WHERE conversation_id=? AND request_key=?",Integer.class,conversations[1],secondKey),"REDIS_DENIAL_ABANDONS_DB_TICKET");
        left.start(ticket);right.heartbeat(ticket);right.finish(ticket,true);
        equal("DONE",db.queryForObject("SELECT state FROM agent_request_admission WHERE id=?",String.class,ticket.id()),"ACTUAL_DB_COMPLETION");
        require(left.acquire(owners[0],conversations[0],firstKey,text,"en").replay(),"COMPLETED_SAME_REQUEST_REPLAYS");
        equal("REQUEST_KEY_CONFLICT",expect(DomainException.class,()->left.acquire(owners[0],conversations[0],firstKey,text+" changed","en")).code(),"CHANGED_REQUEST_PAYLOAD_REJECTED");
        var next=right.acquire(owners[1],conversations[1],secondKey,text,"en");
        right.start(next);left.heartbeat(next);left.finish(next,true);
        Node bad=node(username,password+"!","agent-negative-auth");
        var denied=new RedisAgentAdmission(durableB,bad.redis,redisLimits,"qingfeng");
        equal("AGENT_ADMISSION_UNAVAILABLE",expect(DomainException.class,()->denied.acquire(owners[1],conversations[1],failureKey,text,"en")).code(),"REDIS_AUTH_FAILURE_FAILS_CLOSED");
        equal(0,db.queryForObject("SELECT COUNT(*) FROM agent_request_admission WHERE conversation_id=? AND request_key=?",Integer.class,conversations[1],failureKey),"AUTH_FAILURE_ABANDONS_DB_TICKET");
        for(String owner:owners) {
            equal(oldLedger.get(owner),db.queryForList("SELECT entry_type,reference_id,amount FROM credit_ledger WHERE owner_id=? ORDER BY entry_type,reference_id",owner),"NO_NEW_CREDIT_DEBIT_OR_REFUND");
            equal(balances.get(owner),fenced.balance(owner),"ACCOUNT_BALANCE_UNCHANGED");
        }
        report.put("agentAdmission",Map.of("actualMySql",true,"actualRedis",true,"actualFencedLedgerBound",true,
                "durableGlobalLimit",64,"testOnlyRedisGlobalLimit",1,"retainedCompletedDbTickets",2,
                "externalModelOrToolCalls",0,"paidChatPackPathTested",false,"fullAgentHttpSseTested",false,
                "descriptorSha256",hash(descriptor)));
    }

    private Node node(String username,String password,String label) {
        Node node=new Node(); nodes.add(node); // Register before any resource allocation.
        node.resources=DefaultClientResources.builder().ioThreadPoolSize(2).computationThreadPoolSize(2).build();
        SslOptions ssl=SslOptions.builder().jdkSslProvider().trustManager(trust)
                .protocols("TLSv1.2","TLSv1.3").handshakeTimeout(Duration.ofSeconds(2)).build();
        ClientOptions options=ClientOptions.builder().autoReconnect(false).requestQueueSize(64)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .protocolVersion(ProtocolVersion.RESP2).maintNotificationsConfig(MaintNotificationsConfig.disabled())
                .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofSeconds(2)).build())
                .timeoutOptions(TimeoutOptions.enabled(Duration.ofSeconds(2))).sslOptions(ssl).build();
        LettuceClientConfiguration client=LettuceClientConfiguration.builder().useSsl().verifyPeer(SslVerifyMode.FULL).and()
                .clientResources(node.resources).clientOptions(options).clientName(namespace+"-"+label)
                .commandTimeout(Duration.ofSeconds(2)).shutdownQuietPeriod(Duration.ZERO)
                .shutdownTimeout(Duration.ofSeconds(3)).build();
        RedisStandaloneConfiguration server=new RedisStandaloneConfiguration(HOST,redisPort);
        server.setDatabase(0); server.setUsername(username); server.setPassword(RedisPassword.of(password));
        node.factory=new LettuceConnectionFactory(server,client);
        node.factory.setEagerInitialization(false); node.factory.afterPropertiesSet(); node.factory.start();
        node.redis=new StringRedisTemplate(node.factory); node.redis.afterPropertiesSet();
        return node;
    }

    private static final class Node {
        DefaultClientResources resources; LettuceConnectionFactory factory; StringRedisTemplate redis;
    }

    private void nativeClaims() throws Exception {
        String binding=binding(); byte[] payload=bytes("native-flow");
        var claim=a.take(binding); require(claim.original()==null,"NEW_CLAIM_EMPTY");
        expect(SharedLoginState.Busy.class, () -> b.take(binding)); claim.ensureOwned();
        claim.finish(payload,System.currentTimeMillis()+60000);
        expect(SharedLoginState.Unavailable.class,claim::ensureOwned);
        String pending="qingfeng:{native-login:"+binding+"}:pending";
        encrypted(first.opsForValue().get(pending),payload); ttl(first,pending,60000,10000);
        List<Integer> result=race(8,i -> {
            SharedLoginState.Claim got;
            try { got=(i%2==0?a:b).take(binding); }
            catch (SharedLoginState.Busy busy) { return 0; }
            try { if (got.original()==null) return 0; equalBytes(payload,got.original(),"ORIGINAL_NATIVE_BYTES"); return 1; }
            finally { got.finish(null,0); }
        });
        equal(1,result.stream().mapToInt(Integer::intValue).sum(),"ONE_NATIVE_PAYLOAD_CONSUMER");
        var empty=b.take(binding); require(empty.original()==null,"NATIVE_NOT_REPLAYED"); empty.finish(null,0);
    }

    private void wrongKeyAndBinding() {
        byte[] raw=Base64.getDecoder().decode(aesKey); raw[0]^=1;
        String wrong=Base64.getEncoder().encodeToString(raw); Arrays.fill(raw,(byte)0);
        var wrongStore=new SharedLoginState(second,wrong);
        String one=binding(), two=binding(); byte[] payload=bytes("cipher-binding");
        var initial=a.take(one); initial.finish(payload,System.currentTimeMillis()+60000);
        String key1="qingfeng:{native-login:"+one+"}:pending",key2="qingfeng:{native-login:"+two+"}:pending";
        String ciphertext=first.opsForValue().get(key1); require(ciphertext!=null,"ENVELOPE_EXISTS");
        second.opsForValue().set(key2,ciphertext,Duration.ofSeconds(60));
        expect(SharedLoginState.Unavailable.class, () -> b.take(two));
        expect(SharedLoginState.Unavailable.class, () -> wrongStore.take(one));
        var consumed=a.take(one); require(consumed.original()==null,"WRONG_KEY_FAIL_CLOSED_CONSUMPTION"); consumed.finish(null,0);
        String owner=fresh("yt-wrong-key"); a.saveYoutubeConnection(owner,payload);
        expect(SharedLoginState.Unavailable.class, () -> wrongStore.readYoutubeConnection(owner));
        equalBytes(payload,b.readYoutubeConnection(owner),"READ_ONLY_BAD_KEY_DOES_NOT_ERASE_CREDENTIAL");
    }

    private void oauthCallbacks() throws Exception {
        var repoA=new RedisOAuthAuthorizationRequests(a,ISSUER,CLIENT,STARTED);
        var repoB=new RedisOAuthAuthorizationRequests(b,ISSUER,CLIENT,STARTED);
        String token=fresh("session"), state=fresh("state"), verifier=fresh("pkce");
        var auth=OAuth2AuthorizationRequest.authorizationCode().authorizationUri(ISSUER+"/auth")
                .clientId(CLIENT).redirectUri("https://app.redis-fixture.invalid/callback").scopes(Set.of("openid","profile"))
                .state(state).additionalParameters(v->{v.put("code_challenge","synthetic-challenge");v.put("code_challenge_method","S256");})
                .attributes(v->{v.put(STARTED,Instant.now().getEpochSecond());v.put("registration_id","fixture");v.put("code_verifier",verifier);}).build();
        var request=request(token,state); var response=response(); repoA.saveAuthorizationRequest(auth,request,response);
        require(repoB.loadAuthorizationRequest(request(fresh("other-session"),state))==null,"WRONG_SESSION_NO_CONSUMPTION");
        require(repoB.removeAuthorizationRequest(request(token,fresh("wrong-state")),response)==null,"WRONG_NONCE_NO_CONSUMPTION");
        require(new RedisOAuthAuthorizationRequests(b,ISSUER,"different-client",STARTED).loadAuthorizationRequest(request)==null,
                "DIFFERENT_PROVIDER_CLIENT_REJECTED");
        var loaded=repoB.loadAuthorizationRequest(request); require(loaded!=null,"OTHER_CONNECTION_LOADS_OAUTH");
        equal(auth.getAuthorizationRequestUri(),loaded.getAuthorizationRequestUri(),"OAUTH_URI_RESTORED");
        equal(verifier,loaded.getAttribute("code_verifier"),"PKCE_RESTORED");
        List<Integer> taken=race(8,i -> (i%2==0?repoA:repoB).removeAuthorizationRequest(request(token,state),response())==null?0:1);
        equal(1,taken.stream().mapToInt(Integer::intValue).sum(),"ONE_OAUTH_CALLBACK_CONSUMER");
        require(repoA.loadAuthorizationRequest(request)==null,"OAUTH_REPEAT_EMPTY");
        repoA.saveAuthorizationRequest(auth,request,response);
        byte[] key=Base64.getDecoder().decode(aesKey); key[1]^=1;
        var bad=new RedisOAuthAuthorizationRequests(new SharedLoginState(second,Base64.getEncoder().encodeToString(key)),ISSUER,CLIENT,STARTED);
        Arrays.fill(key,(byte)0); expect(SharedLoginState.Unavailable.class, () -> bad.loadAuthorizationRequest(request));
        require(repoB.removeAuthorizationRequest(request,response)!=null,"LEGITIMATE_CALLBACK_SURVIVES_BAD_KEY_READ");
    }

    private void purposeIsolation() {
        String subject=fresh("guest"), nonce=fresh("nonce"); byte[] payload=bytes("guest-association");
        a.save(SharedLoginState.Purpose.GUEST_ASSOCIATION,subject,nonce,payload,System.currentTimeMillis()+60000);
        require(b.find(SharedLoginState.Purpose.OAUTH_CALLBACK,subject,nonce,true)==null,"PURPOSES_ISOLATED");
        require(b.find(SharedLoginState.Purpose.GUEST_ASSOCIATION,subject,fresh("bad-nonce"),true)==null,"WRONG_GUEST_NONCE");
        equalBytes(payload,b.find(SharedLoginState.Purpose.GUEST_ASSOCIATION,subject,nonce,false),"GUEST_CROSS_CONNECTION_READ");
        equalBytes(payload,b.find(SharedLoginState.Purpose.GUEST_ASSOCIATION,subject,nonce,true),"GUEST_CONSUMED");
        require(a.find(SharedLoginState.Purpose.GUEST_ASSOCIATION,subject,nonce,true)==null,"GUEST_REPEAT_EMPTY");
    }

    private void invites() throws Exception {
        var x=new RedisLoginAdmission(first,aesKey); var y=new RedisLoginAdmission(second,aesKey);
        long before=redisMillis(); long left=60000-Math.floorMod(before,60000);
        if (left<3500) Thread.sleep(left+25);
        long minute=Math.floorDiv(redisMillis(),60000);
        String ip=fresh("invite-ip"), browser=fresh("browser");
        require(x.allowInvite(ip,3,browser,2,true),"INVITE_FIRST");
        require(y.allowInvite(ip,3,browser,2,true),"INVITE_SECOND_OTHER_CLIENT");
        require(!x.allowInvite(ip,3,browser,2,false),"BROWSER_LIMIT_SHARED");
        require(y.allowInvite(ip,3,fresh("new-browser"),2,true),"OTHER_BROWSER_USES_LAST_IP_SLOT");
        require(!y.allowInvite(ip,3,false),"IP_LIMIT_SHARED");
        String racing=fresh("race-ip");
        List<Boolean> results=race(8,i -> (i%2==0?x:y).allowInvite(racing,3,true));
        equal(3L,results.stream().filter(Boolean.TRUE::equals).count(),"INVITE_CONCURRENT_CAP");
        equal(minute,Math.floorDiv(redisMillis(),60000),"INVITE_CASE_MUST_NOT_CROSS_REDIS_MINUTE");
    }

    private void sms() {
        var x=new RedisLoginAdmission(first,aesKey); var y=new RedisLoginAdmission(second,aesKey);
        String phone=fresh("synthetic-phone"), receipt=fresh("receipt"), ip=fresh("ip-tag");
        var hold=x.reserveSms(phone,receipt,ip,10000,10000); require(hold!=null,"SMS_RESERVED");
        smsFailure(503, () -> y.reserveSms(phone,receipt,ip,10000,10000));
        hold.finish(true); require(y.reserveSms(phone,receipt,ip,10000,10000)==null,"SENT_RECEIPT_NOT_REDELIVERED");
        smsFailure(429, () -> y.reserveSms(phone,fresh("other-receipt"),ip,10000,10000));
        String other=fresh("synthetic-phone"), uncertain=fresh("unknown-receipt");
        y.reserveSms(other,uncertain,ip,10000,10000).finish(false);
        smsFailure(503, () -> x.reserveSms(other,uncertain,ip,10000,10000));
        smsFailure(503, () -> hold.finish(false));
    }

    private void nativeBudget() throws Exception {
        var x=new RedisNativeLoginBudget(first); var y=new RedisNativeLoginBudget(second);
        var shared=new NativeLoginRateLimiter.Rule(fresh("shared-budget"),2,10000);
        var fresh=new NativeLoginRateLimiter.Rule(fresh("atomic-new-bucket"),1,10000);
        equal(0L,x.reserve(List.of(shared),32768),"BUDGET_FIRST");
        equal(0L,y.reserve(List.of(shared),32768),"BUDGET_SHARED_SECOND");
        require(x.reserve(List.of(shared,fresh),32768)>0,"BUDGET_OVER_LIMIT");
        equal(0L,y.reserve(List.of(fresh),32768),"REJECTED_MULTI_RULE_RESERVATION_CONSUMES_NONE");
        var concurrent=new NativeLoginRateLimiter.Rule(fresh("racing-budget"),3,10000);
        List<Long> results=race(8,i -> (i%2==0?x:y).reserve(List.of(concurrent),32768));
        equal(3L,results.stream().filter(v->v==0).count(),"NATIVE_BUDGET_CONCURRENT_CAP");
        require(results.stream().allMatch(v->v>=0),"UNEXPECTED_REDIS_RESULT_NOT_ACCEPTED");
        var policy=new LoginTrafficPolicy(100,100,100,100,100,10000,10000);
        var nativeA=NativeLoginRateLimiter.shared(policy,first); var nativeB=NativeLoginRateLimiter.shared(policy,second);
        String recipient=fresh("recipient")+"@example.invalid",ip=fresh("native-ip");
        nativeA.acquire(ip,recipient,true);
        expect(NativeLoginRateLimiter.Limited.class, () -> nativeB.acquire(ip,recipient.toUpperCase(Locale.ROOT),true));
        for (int i=0;i<15;i++) (i%2==0?nativeA:nativeB).acquire(ip,recipient,false);
        expect(NativeLoginRateLimiter.Limited.class, () -> nativeB.acquire(ip,recipient,false));
    }

    private void youtubeRetention() throws Exception {
        String owner=fresh("youtube-owner"); byte[] credentials=bytes("synthetic-youtube-token");
        a.saveYoutubeConnection(owner,credentials);
        String connectionKey="qingfeng:youtube:connection:"+SharedLoginState.fingerprint(owner);
        long initial=ttl(first,connectionKey,Duration.ofDays(30).toMillis(),10000);
        encrypted(first.opsForValue().get(connectionKey),credentials);
        equalBytes(credentials,b.readYoutubeConnection(owner),"YOUTUBE_CREDENTIAL_CROSS_CONNECTION");
        require(b.readYoutubeConnection(fresh("other-owner"))==null,"YOUTUBE_WRONG_OWNER_EMPTY");
        long later=ttl(second,connectionKey,Duration.ofDays(30).toMillis(),10000);
        require(later<=initial,"CREDENTIAL_READ_MUST_NOT_SHORTEN_TO_FLOW_TTL_OR_EXTEND_EXPIRY");
        // Do not even create the default system/environment property sources.
        var env=new StandardEnvironment() {
            @Override protected void customizePropertySources(MutablePropertySources properties) {
                properties.addFirst(new MapPropertySource("synthetic",Map.of(
                        "qingfeng.sharing.youtube.client-id","synthetic.invalid",
                        "qingfeng.sharing.youtube.client-secret","synthetic-not-a-credential")));
            }
        };
        YoutubePublisher publisher=new YoutubePublisher(b,second,JSON,env,"https://app.redis-fixture.invalid/api/app/youtube/callback");
        try {
            String work=fresh("work"), asset=fresh("asset"), video=fresh("video"), channel=fresh("channel");
            String key=youtubeUploadKey(owner,work,asset,video,channel);
            String pending="PENDING:"+(System.currentTimeMillis()-Duration.ofMinutes(4).toMillis());
            require(Boolean.TRUE.equals(first.opsForValue().setIfAbsent(key,pending,Duration.ofDays(7))),"FRESH_SYNTHETIC_UPLOAD_RECEIPT");
            long start=ttl(first,key,Duration.ofDays(7).toMillis(),10000);
            equal("UNKNOWN",publisher.uploadStatus(owner,work,asset,video,channel).state(),"STALE_PENDING_READS_UNKNOWN");
            equal("UNKNOWN",publisher.uploadStatus(owner,work,asset,video,channel).state(),"UNKNOWN_READ_IS_STABLE");
            equal(pending,first.opsForValue().get(key),"STATUS_READ_DOES_NOT_CLEAR_OR_REWRITE_PENDING");
            require(ttl(second,key,Duration.ofDays(7).toMillis(),10000)<=start,"UPLOAD_READ_DOES_NOT_RESET_TTL");
            equal("NEW",publisher.uploadStatus(fresh("other-owner"),work,asset,video,channel).state(),"OTHER_OWNER_NO_RECEIPT");
            report.put("youtubeReceiptProof", "SYNTHETIC_7_DAY_PENDING_SEED_PLUS_ACTUAL_UPLOADSTATUS_READ_ONLY");
            report.put("thirtyDayElapsedTimeOrSevenDayElapsedTimeNotObserved",true);
        } finally {
            Method close=YoutubePublisher.class.getDeclaredMethod("close"); close.setAccessible(true); close.invoke(publisher);
        }
        // Keep credentials and receipt intact for C's optional same-fixture readback. No FLUSH/SCAN/delete-all.
        String nonce=fresh("youtube-nonce"); a.saveYoutubeAuthorization(owner,nonce,bytes("youtube-authorization"));
        require(b.takeYoutubeAuthorization(fresh("wrong-owner"),nonce)==null,"YOUTUBE_AUTH_WRONG_OWNER");
        require(b.takeYoutubeAuthorization(owner,nonce)!=null,"YOUTUBE_AUTH_CROSS_CONNECTION");
        require(a.takeYoutubeAuthorization(owner,nonce)==null,"YOUTUBE_AUTH_REPEAT_EMPTY");
        equalBytes(credentials,b.readYoutubeConnection(owner),"TEMPORARY_FLOW_CONSUMPTION_PRESERVES_LONG_LIVED_CREDENTIAL");
    }

    private long redisMillis() {
        Long result=first.execute((RedisCallback<Long>) connection -> connection.serverCommands().time());
        require(result!=null && result>0,"REDIS_TIME_REPLY");
        return result;
    }

    private static String asText(Object value) {
        if (value instanceof byte[] bytes) return new String(bytes,StandardCharsets.US_ASCII);
        if (value instanceof String text) return text;
        throw new Rejected("UNEXPECTED_REDIS_REPLY_TYPE");
    }

    private static long ttl(StringRedisTemplate redis,String key,long expected,long tolerance) {
        Long ttl=redis.getExpire(key,TimeUnit.MILLISECONDS);
        require(ttl!=null && ttl>expected-tolerance && ttl<=expected,"TTL_NOT_EXPECTED_RETAINED_DURATION"); return ttl;
    }

    private static void encrypted(String envelope,byte[] marker) {
        require(envelope!=null,"ENCRYPTED_VALUE_REQUIRED");
        String raw=new String(Base64.getDecoder().decode(envelope),StandardCharsets.ISO_8859_1);
        require(!raw.contains(new String(marker,StandardCharsets.UTF_8)),"PLAINTEXT_MARKER_FOUND_IN_CIPHERTEXT");
    }

    private static String youtubeUploadKey(String owner,String work,String asset,String video,String channel) {
        byte[] hash=sha256(String.join("\n",owner,work,asset,video,channel).getBytes(StandardCharsets.UTF_8));
        return "qingfeng:youtube:uploads:"+Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    }

    private <T> List<T> race(int count,Indexed<T> operation) throws Exception {
        CountDownLatch start=new CountDownLatch(1); List<Future<T>> futures=new ArrayList<>();
        try {
            for (int i=0;i<count;i++) { final int index=i; futures.add(pool.submit(() -> { require(start.await(3,TimeUnit.SECONDS),"RACE_START_TIMEOUT"); return operation.call(index); })); }
            start.countDown(); List<T> values=new ArrayList<>();
            for (Future<T> future:futures) values.add(future.get(8,TimeUnit.SECONDS));
            return values;
        } finally { start.countDown(); for (Future<T> future:futures) if (!future.isDone()) future.cancel(true); }
    }

    private List<String> closeOwnedClients() {
        List<String> failures=new ArrayList<>();
        if (pool!=null) {
            pool.shutdownNow();
            try { if (!pool.awaitTermination(5,TimeUnit.SECONDS)) failures.add("RACE_THREADS_STILL_ALIVE"); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); failures.add("RACE_SHUTDOWN_INTERRUPTED"); }
        }
        for (int i=nodes.size()-1;i>=0;i--) {
            Node node=nodes.get(i);
            try { if (node.factory!=null) node.factory.destroy(); } catch (Throwable failure) { failures.add("FACTORY_CLOSE_"+failure.getClass().getSimpleName()); }
            try { if (node.resources!=null) node.resources.shutdown(0,3,TimeUnit.SECONDS).get(5,TimeUnit.SECONDS); }
            catch (Throwable failure) { failures.add("RESOURCES_CLOSE_"+failure.getClass().getSimpleName()); }
        }
        report.put("clientFactoriesAllocated",nodes.size());
        report.put("serverOwnedOrStoppedByThisProbe",false);
        return failures;
    }

    private static void tlsHandshake(TrustManagerFactory trust,String peer) throws Exception {
        SSLContext context=SSLContext.getInstance("TLS"); context.init(null,trust.getTrustManagers(),new SecureRandom());
        try (Socket raw=new Socket()) {
            raw.connect(new InetSocketAddress(HOST,redisPort),2000); raw.setSoTimeout(2000);
            try (SSLSocket socket=(SSLSocket)context.getSocketFactory().createSocket(raw,peer,redisPort,false)) {
                SSLParameters params=socket.getSSLParameters(); params.setEndpointIdentificationAlgorithm("HTTPS");
                params.setProtocols(new String[]{"TLSv1.2","TLSv1.3"}); socket.setSSLParameters(params); socket.setSoTimeout(2000);
                socket.startHandshake(); require(!socket.getSession().getProtocol().isBlank(),"TLS_SESSION_REQUIRED");
            }
        }
    }

    private void one(String name,Checked test) throws Exception {
        require(System.nanoTime()-began<LIMIT_NANOS,"PROBE_BUDGET_EXCEEDED");
        Map<String,Object> result=new LinkedHashMap<>(); result.put("name",name); result.put("startedUtc",Instant.now().toString()); cases.add(result);
        try { test.run(); result.put("status","PASS"); }
        catch (Throwable failure) { result.put("status","FAIL"); result.put("failure",safeFailure(failure)); throw failure; }
        finally { result.put("finishedUtc",Instant.now().toString()); }
    }

    private static HttpServletRequest request(String session,String state) {
        return (HttpServletRequest)java.lang.reflect.Proxy.newProxyInstance(ActualRedisLoginProbe.class.getClassLoader(),new Class<?>[]{HttpServletRequest.class},(object,method,args) -> {
            return switch(method.getName()) {
                case "getCookies" -> new Cookie[]{new Cookie("QF_SESSION",session)};
                case "getParameter" -> "state".equals(args[0])?state:null;
                case "toString" -> "Synthetic servlet request";
                case "hashCode" -> System.identityHashCode(object);
                case "equals" -> object==args[0];
                default -> throw new Rejected("UNEXPECTED_SERVLET_REQUEST_METHOD");
            };
        });
    }

    private static HttpServletResponse response() {
        return (HttpServletResponse)java.lang.reflect.Proxy.newProxyInstance(ActualRedisLoginProbe.class.getClassLoader(),new Class<?>[]{HttpServletResponse.class},(object,method,args) -> {
            if (method.getName().equals("toString")) return "Synthetic unused servlet response";
            throw new Rejected("UNEXPECTED_SERVLET_RESPONSE_METHOD");
        });
    }

    private static void smsFailure(int status,Checked operation) {
        SmsBridgeService.Failure error=expect(SmsBridgeService.Failure.class,operation);
        equal(status,error.status(),"SMS_EXPECTED_REJECTION_STATUS");
        equal(status==429?"SMS_DELIVERY_RATE_LIMITED":"SMS_DELIVERY_UNAVAILABLE",error.code(),"SMS_LIMIT_VS_UNAVAILABLE");
    }
    private static <T extends Throwable> T expect(Class<T> type,Checked action) {
        try { action.run(); }
        catch (Throwable failure) { require(type.isInstance(failure),"WRONG_EXCEPTION_TYPE_EXPECTED_"+type.getSimpleName()); return type.cast(failure); }
        throw new Rejected("MISSING_EXPECTED_"+type.getSimpleName());
    }
    private static boolean hasToken(Throwable failure,String token) {
        Set<Throwable> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause=failure;cause!=null && seen.add(cause);cause=cause.getCause())
            if (cause.getMessage()!=null && cause.getMessage().toUpperCase(Locale.ROOT).contains(token)) return true;
        return false;
    }
    private static String safeFailure(Throwable failure) {
        if (failure instanceof Rejected rejected) return rejected.code;
        if (failure instanceof ExecutionException && failure.getCause()!=null) return safeFailure(failure.getCause());
        return "UNEXPECTED_"+failure.getClass().getSimpleName(); // Never print exception messages, payloads or connection URIs.
    }
    private static void require(boolean condition,String code) { ASSERTIONS.incrementAndGet(); if (!condition) throw new Rejected(code); }
    private static void equal(Object expected,Object actual,String code) { require(Objects.equals(expected,actual),code); }
    private static void equalBytes(byte[] expected,byte[] actual,String code) { require(Arrays.equals(expected,actual),code); }
    private static String secret(String name) { String value=System.getenv(name); require(value!=null && !value.isBlank(),"MISSING_SYNTHETIC_ENV_"+name); return value; }
    private String fresh(String label) { return namespace+":"+label+":"+UUID.randomUUID(); }
    private static byte[] bytes(String purpose) { return (purpose+":"+UUID.randomUUID()).getBytes(StandardCharsets.UTF_8); }
    private static String binding() { return digest(UUID.randomUUID().toString()); }
    private static String digest(String text) { return HexFormat.of().formatHex(sha256(text.getBytes(StandardCharsets.UTF_8))); }
    private static byte[] sha256(byte[] bytes) { try { return MessageDigest.getInstance("SHA-256").digest(bytes); } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(); } }
    private static String hash(Path file) throws Exception { try (InputStream input=Files.newInputStream(file)) { return hash(input); } }
    private static String hash(InputStream input) throws Exception { MessageDigest hash=MessageDigest.getInstance("SHA-256"); byte[] buffer=new byte[65536]; for (int n;(n=input.read(buffer))!=-1;) hash.update(buffer,0,n); return HexFormat.of().formatHex(hash.digest()); }
    private static byte[] entry(ZipFile zip,String name) throws IOException { ZipEntry item=zip.getEntry(name); require(item!=null && !item.isDirectory(),"MISSING_FINAL_JAR_ENTRY"); try (InputStream input=zip.getInputStream(item)) { return input.readAllBytes(); } }
    @FunctionalInterface private interface Checked { void run() throws Exception; }
    @FunctionalInterface private interface Indexed<T> { T call(int index) throws Exception; }
    private static final class Rejected extends RuntimeException { final String code; Rejected(String code) { super(code); this.code=code; } }
}
