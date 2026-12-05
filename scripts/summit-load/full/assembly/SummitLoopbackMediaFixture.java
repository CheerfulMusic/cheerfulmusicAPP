package isolated.summit;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.common.auth.DefaultCredentialProvider;
import com.aliyun.oss.common.comm.SignVersion;
import com.qingfeng.music.infrastructure.storage.LocalMediaFileStore;
import com.qingfeng.music.infrastructure.storage.OssMediaFileStore;
import com.qingfeng.music.infrastructure.storage.RoutingMediaFileStore;
import com.qingfeng.music.media.application.MediaFileStore;
import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

/** Compile and load separately for the three owned synthetic processes only. */
@Configuration(proxyBeanMethods = false)
public class SummitLoopbackMediaFixture {
    private static final String ENDPOINT = "http://127.0.0.1:" + loopbackPort("QF_TEST_OSS_PORT");
    private static final String CDN = "https://127.0.0.1:" + loopbackPort("QF_TEST_CDN_PORT");
    private static final String AUDIO_PREFIX = "qingfeng/audio/";
    private static final Pattern TOKEN = Pattern.compile("SYNTHETIC_ONLY_[A-Za-z0-9_-]{16,96}");
    private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]");
    private static final List<String> OSS_SUFFIXES =
        List.of("bucket", "endpoint", "region", "access-key-id", "access-key-secret");

    private static int loopbackPort(String name) {
        int port = Integer.parseInt(input(name));
        require(port >= 49152 && port <= 65535, "fixture_high_port_required");
        return port;
    }

    @Bean(destroyMethod = "shutdown")
    public OSS summitLoopbackOssClient(Environment env) {
        require("127.0.0.1".equals(env.getProperty("server.address")), "fixture_loopback_only");
        require("local".equals(env.getProperty("qingfeng.media.storage")), "product_storage_must_stay_local");
        require(env.getProperty("spring.datasource.url", "").startsWith("jdbc:mysql://127.0.0.1:"),
            "fixture_database_must_be_loopback");
        require(env.getProperty("qingfeng.credits.writer-fence.enabled", Boolean.class, false),
            "fixture_writer_fence_required");
        require(ENDPOINT.equals(input("QF_TEST_OSS_LOOPBACK_ENDPOINT")), "fixture_oss_endpoint");
        require(CDN.equals(input("QF_TEST_CDN_HTTPS_ORIGIN")) && CDN.equals(env.getProperty("qingfeng.cdn.domain"))
            && env.getProperty("qingfeng.cdn.enabled", Boolean.class, false), "fixture_cdn_origin");
        require(AUDIO_PREFIX.equals(env.getProperty("qingfeng.oss.prefix")), "fixture_audio_prefix");

        for (String suffix : OSS_SUFFIXES) {
            String alias = "OSS_" + suffix.replace('-', '_').toUpperCase(Locale.ROOT);
            require(env.getProperty("qingfeng.oss." + suffix, "").isBlank()
                && env.getProperty(alias, "").isBlank()
                && inherited("QINGFENG_" + alias).isBlank(), "inherited_oss_configuration");
        }
        for (String name : List.of("ALIBABA_CLOUD_ACCESS_KEY_ID", "ALIBABA_CLOUD_ACCESS_KEY_SECRET",
                "ALIBABA_CLOUD_SECURITY_TOKEN", "ALICLOUD_ACCESS_KEY", "ALICLOUD_SECRET_KEY"))
            require(inherited(name).isBlank(), "inherited_cloud_credentials");

        var selector = ProxySelector.getDefault();
        var routes = selector == null ? List.of(Proxy.NO_PROXY) : selector.select(URI.create(ENDPOINT));
        require(routes.size() == 1 && routes.get(0).type() == Proxy.Type.DIRECT, "fixture_sdk_direct_loopback");

        String key = token("QF_TEST_OSS_ACCESS_ID");
        String secret = token("QF_TEST_OSS_ACCESS_SECRET");
        String cdnKey = token("QF_TEST_CDN_SIGNING_KEY");
        require(!key.equals(secret) && !key.equals(cdnKey) && !secret.equals(cdnKey)
            && cdnKey.equals(env.getProperty("qingfeng.cdn.key-primary")), "fixture_keys_are_distinct");
        require(BUCKET.matcher(input("QF_TEST_OSS_BUCKET")).matches(), "fixture_bucket_shape");

        var config = new ClientBuilderConfiguration();
        config.setSignatureVersion(SignVersion.V1);
        config.setSLDEnabled(true);
        config.setConnectionTimeout(1500);
        config.setSocketTimeout(5000);
        config.setMaxErrorRetry(0);
        return OSSClientBuilder.create().endpoint(ENDPOINT)
            .credentialsProvider(new DefaultCredentialProvider(key, secret))
            .clientConfiguration(config).build();
    }

    @Bean
    @Primary
    public MediaFileStore summitLoopbackMediaFileStore(
            @Qualifier("summitLoopbackOssClient") OSS sdk, Environment env) throws IOException {
        Path inputRun = Path.of(input("QF_TEST_FIXTURE_RUN_DIR"));
        require(inputRun.isAbsolute(), "fixture_absolute_run_root");
        Path run = inputRun.toRealPath();
        Path media = directory(run, env.getRequiredProperty("qingfeng.media.directory"));
        Path stage = directory(run, env.getRequiredProperty("qingfeng.media.staging-directory"));
        require(!media.equals(stage), "fixture_separate_staging");
        var local = new LocalMediaFileStore(media);
        var staging = new LocalMediaFileStore(stage);
        var remote = new OssMediaFileStore(sdk, input("QF_TEST_OSS_BUCKET"), AUDIO_PREFIX, staging, 0, true);
        return new RoutingMediaFileStore(local, remote, true, false);
    }

    private static Path directory(Path run, String reference) throws IOException {
        Path input = Path.of(reference);
        require(input.isAbsolute(), "fixture_absolute_directory_required");
        Path result = input.toRealPath();
        require(result.startsWith(run) && !result.equals(run) && Files.isDirectory(result), "fixture_directory_escape");
        return result;
    }

    private static String inherited(String name) {
        return System.getenv().getOrDefault(name, "");
    }

    private static String input(String name) {
        String value = inherited(name);
        require(!value.isBlank(), "missing_" + name);
        return value;
    }

    private static String token(String name) {
        String value = input(name);
        require(TOKEN.matcher(value).matches(), "synthetic_token_required_" + name);
        return value;
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }
}
