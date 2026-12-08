package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.Client;
import com.aliyun.green20220302.models.DescribeUploadTokenResponseBody.DescribeUploadTokenResponseBodyData;
import com.aliyun.green20220302.models.ImageModerationRequest;
import com.aliyun.green20220302.models.ImageModerationResponse;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyData;
import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.common.comm.Protocol;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.teaopenapi.models.Config;
import com.aliyun.teautil.models.RuntimeOptions;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import com.qingfeng.music.common.exception.DomainException;
import tools.jackson.databind.ObjectMapper;

@Component
final class AliyunImageModeration implements ImageModerationGateway {
    private static final String PREFIX = "qingfeng.image-review.aliyun.";
    private static final String VISUAL_SERVICE = "baselineCheckByVL";
    private final ObjectMapper json;
    private final Client client;
    private final String avatarService;
    private final String coverService;
    private volatile DescribeUploadTokenResponseBodyData uploadToken;
    private final ReentrantLock tokenLock = new ReentrantLock();

    @FunctionalInterface interface Storage {
        OSS open(DescribeUploadTokenResponseBodyData token, ClientBuilderConfiguration options);
    }
    private final Storage storage;

    @org.springframework.beans.factory.annotation.Autowired
    AliyunImageModeration(Environment env, ObjectMapper json) {
        this(env, json, createClient(env), (token, options) -> new OSSClientBuilder().build(
                token.getOssInternetEndPoint(), token.getAccessKeyId(), token.getAccessKeySecret(), token.getSecurityToken(), options));
    }

    AliyunImageModeration(Environment env, ObjectMapper json, Client client, Storage storage) {
        this.json = json;
        this.client = client;
        this.storage = storage;
        avatarService = env.getProperty(PREFIX + "avatar-service", "profilePhotoCheck");
        coverService = env.getProperty(PREFIX + "cover-service", "baselineCheck");
    }

    private static Client createClient(Environment env) {
        String accessId = env.getProperty(PREFIX + "access-key-id", "");
        String secret = env.getProperty(PREFIX + "access-key-secret", "");
        if (accessId.isBlank() || secret.isBlank()) {
            return null;
        }
        try {
            return new Client(new Config().setAccessKeyId(accessId).setAccessKeySecret(secret)
                    .setEndpoint(env.getProperty(PREFIX + "endpoint", "green-cip.cn-shanghai.aliyuncs.com"))
                    .setProtocol("HTTPS").setConnectTimeout(2500).setReadTimeout(5500));
        } catch (Exception error) {
            throw new IllegalStateException("阿里云图片审核客户端配置无效");
        }
    }

    @Override
    public Result check(Kind kind, byte[] image, String mediaType) {
        if (client == null) {
            LoggerFactory.getLogger(getClass()).warn("Alibaba image moderation unavailable stage=configuration");
            return failed("CONFIGURATION", false);
        }
        long started = System.nanoTime();
        String stage = "upload-token";
        try {
            var token = token();
            String object = token.getFileNamePrefix() + UUID.randomUUID()
                    + ("image/png".equals(mediaType) ? ".png" : ".jpg");
            var options = new ClientBuilderConfiguration();
            options.setConnectionTimeout(2500);
            options.setSocketTimeout(5500);
            options.setConnectionRequestTimeout(2500);
            options.setRequestTimeoutEnabled(true);
            options.setRequestTimeout(10000);
            options.setMaxErrorRetry(0);
            options.setProtocol(Protocol.HTTPS);
            stage = "staging-upload";
            var oss = storage.open(token, options);
            try {
                var metadata = new ObjectMetadata();
                metadata.setContentLength(image.length);
                metadata.setContentType(mediaType);
                oss.putObject(token.getBucketName(), object, new ByteArrayInputStream(image), metadata);
            } finally {
                oss.shutdown();
            }
            stage = "moderation";
            String service = kind == Kind.PROFILE_AVATAR ? avatarService : coverService;
            if (kind == Kind.DISTRIBUTION_COVER) {
                return moderate(service, token.getBucketName(), object, false);
            }
            // The visual model does not return OCR. Retain the standard service's OCR even when the model is configured as primary.
            String textService = VISUAL_SERVICE.equals(service)
                    ? (kind == Kind.PROFILE_AVATAR ? "profilePhotoCheck" : "baselineCheck") : service;
            var primary = moderate(textService, token.getBucketName(), object, true);
            if (primary.status() == Status.REJECTED) return primary;
            var visual = moderate(VISUAL_SERVICE, token.getBucketName(), object, true);
            return visual.status() == Status.REJECTED || primary.status() == Status.APPROVED ? visual : primary;
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            // Expired temporary credentials and transient upload failures must not poison later attempts.
            if (stage.equals("staging-upload")) uploadToken = null;
            LoggerFactory.getLogger(getClass()).warn(
                    "Alibaba image moderation unavailable stage={} elapsedMs={} error={} code={}",
                    stage, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error.getClass().getSimpleName(), providerCode(error));
            String code = error instanceof Failure known ? known.code : providerCode(error);
            return failed(code, !(error instanceof Failure known) || known.retryable);
        }
    }

    private Result moderate(String service, String bucket, String object, boolean enhanced) throws Exception {
        var parameters = new HashMap<>(Map.of(
                "ossBucketName", bucket, "ossObjectName", object, "dataId", UUID.randomUUID().toString()));
        if (enhanced) parameters.put("infoType", "textInImage");
        var request = new ImageModerationRequest().setService(service)
                .setServiceParameters(json.writeValueAsString(parameters));
        var response = client.imageModerationWithOptions(request, runtime());
        if (response.getBody() == null || !Objects.equals(response.getStatusCode(), 200)
                || !Objects.equals(response.getBody().getCode(), 200) || response.getBody().getData() == null) {
            LoggerFactory.getLogger(getClass()).warn("Alibaba image moderation response stage=moderation httpStatus={} providerCode={}",
                    response.getStatusCode(), response.getBody() == null ? null : response.getBody().getCode());
            throw failure(response.getBody() == null ? null : response.getBody().getCode());
        }
        return result(response, enhanced);
    }

    private DescribeUploadTokenResponseBodyData token() throws Exception {
        var cached = uploadToken;
        if (valid(cached)) return cached;
        if (!tokenLock.tryLock(1, TimeUnit.SECONDS)) throw unavailable();
        try {
            if (valid(uploadToken)) return uploadToken;
            var response = client.describeUploadTokenWithOptions(runtime());
            if (response.getBody() == null || !Objects.equals(response.getStatusCode(), 200)
                    || !Objects.equals(response.getBody().getCode(), 200)
                    || response.getBody().getData() == null || response.getBody().getData().getExpiration() == null) {
                LoggerFactory.getLogger(getClass()).warn("Alibaba image moderation response stage=upload-token httpStatus={} providerCode={}",
                        response.getStatusCode(), response.getBody() == null ? null : response.getBody().getCode());
                throw failure(response.getBody() == null ? null : response.getBody().getCode());
            }
            uploadToken = response.getBody().getData();
            return uploadToken;
        } finally {
            tokenLock.unlock();
        }
    }

    private static boolean valid(DescribeUploadTokenResponseBodyData token) {
        return token != null && token.getExpiration() > Instant.now().getEpochSecond() + 60;
    }

    private static RuntimeOptions runtime() {
        return new RuntimeOptions().setConnectTimeout(2500).setReadTimeout(5500).setAutoretry(false).setMaxAttempts(1);
    }

    private static String providerCode(Exception error) {
        // SDK exception messages can include signed URLs and credentials. Log only an allowlisted error code.
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 4; depth++, cause = cause.getCause()) {
            String code = cause instanceof OSSException oss ? oss.getErrorCode() : null;
            if (cause instanceof com.aliyun.tea.TeaException tea) code = tea.getCode();
            if (code != null && code.matches("[A-Za-z0-9_.-]{1,80}")) return code;
        }
        return "unavailable";
    }

    static Result result(ImageModerationResponse response, boolean enhanced) {
        var body = response.getBody();
        if (!Objects.equals(response.getStatusCode(), 200) || body == null
                || !Objects.equals(body.getCode(), 200) || body.getData() == null) throw unavailable();
        var data = body.getData();
        var status = switch (Objects.toString(data.getRiskLevel(), "")) {
            case "none" -> Status.APPROVED;
            case "low", "medium" -> Status.PENDING;
            case "high" -> Status.REJECTED;
            default -> throw unavailable();
        };
        var labels = new LinkedHashSet<String>();
        if (data.getResult() != null) {
            for (var match : data.getResult()) {
                if (match != null && match.getLabel() != null) labels.add(match.getLabel());
            }
        }
        if (enhanced && status != Status.REJECTED) {
            if (status == Status.APPROVED && labels.stream().anyMatch(AliyunImageModeration::targetedLabel)) {
                status = Status.PENDING;
            }
            var text = ImageReviewTextPolicy.evaluate(recognizedText(data));
            if (text.status() == Status.REJECTED || status == Status.APPROVED) status = text.status();
            labels.addAll(text.labels());
        }
        return new Result(status, body.getRequestId(), String.join(", ", labels));
    }

    private static boolean targetedLabel(String label) {
        return label.startsWith("pornographic") || label.startsWith("contraband_gamble")
                || label.startsWith("contraband_drug");
    }

    private static String recognizedText(ImageModerationResponseBodyData data) {
        var ext = data.getExt();
        var text = ext == null ? null : ext.getTextInImage();
        if (text == null || text.getOcrResult() == null) return "";
        var joined = new StringBuilder();
        for (var line : text.getOcrResult()) {
            if (line != null && line.getText() != null) joined.append(line.getText()).append('\n');
        }
        return joined.toString();
    }

    private static DomainException unavailable() {
        return new DomainException("IMAGE_REVIEW_UNAVAILABLE", "图片审核暂不可用，请稍后重试。");
    }

    private static Result failed(String code, boolean retryable) {
        String safe = code != null && code.matches("[A-Za-z0-9_.-]{1,80}") ? code : "UNAVAILABLE";
        boolean permanent = safe.matches("(?i).*(AccessDenied|InvalidAccessKey|SignatureDoesNotMatch|Forbidden|InvalidSecurityToken).*");
        return new Result(Status.PROCESSING, null, "审核服务暂时异常", safe, retryable && !permanent);
    }

    private static Failure failure(Integer code) {
        return new Failure(code == null ? "EMPTY_RESPONSE" : "PROVIDER_" + code,
                code == null || code == 403 || code == 404 || code == 405 || code >= 500);
    }

    private static final class Failure extends RuntimeException {
        final String code;
        final boolean retryable;
        Failure(String code, boolean retryable) { this.code = code; this.retryable = retryable; }
    }
}
