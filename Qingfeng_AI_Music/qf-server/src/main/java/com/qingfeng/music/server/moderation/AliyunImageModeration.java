package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.Client;
import com.aliyun.green20220302.models.DescribeUploadTokenResponseBody.DescribeUploadTokenResponseBodyData;
import com.aliyun.green20220302.models.ImageModerationRequest;
import com.aliyun.green20220302.models.ImageModerationResponse;
import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.common.comm.Protocol;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.teaopenapi.models.Config;
import com.aliyun.teautil.models.RuntimeOptions;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import com.qingfeng.music.common.exception.DomainException;
import tools.jackson.databind.ObjectMapper;

@Component
final class AliyunImageModeration implements ImageModerationGateway {
    private static final String PREFIX = "qingfeng.image-review.aliyun.";
    private final ObjectMapper json;
    private final Client client;
    private final String avatarService;
    private final String coverService;
    private DescribeUploadTokenResponseBodyData uploadToken;

    AliyunImageModeration(Environment env, ObjectMapper json) {
        this.json = json;
        avatarService = env.getProperty(PREFIX + "avatar-service", "profilePhotoCheck");
        coverService = env.getProperty(PREFIX + "cover-service", "baselineCheck");
        String accessId = env.getProperty(PREFIX + "access-key-id", "");
        String secret = env.getProperty(PREFIX + "access-key-secret", "");
        if (accessId.isBlank() || secret.isBlank()) {
            client = null;
            return;
        }
        try {
            client = new Client(new Config().setAccessKeyId(accessId).setAccessKeySecret(secret)
                    .setEndpoint(env.getProperty(PREFIX + "endpoint", "green-cip.cn-shanghai.aliyuncs.com"))
                    .setProtocol("HTTPS").setConnectTimeout(2500).setReadTimeout(5500));
        } catch (Exception error) {
            throw new IllegalStateException("阿里云图片审核客户端配置无效");
        }
    }

    @Override
    public Result check(Kind kind, byte[] image, String mediaType) {
        if (client == null) throw unavailable();
        try {
            var token = token();
            String object = token.getFileNamePrefix() + UUID.randomUUID()
                    + ("image/png".equals(mediaType) ? ".png" : ".jpg");
            var options = new ClientBuilderConfiguration();
            options.setConnectionTimeout(2500);
            options.setSocketTimeout(5500);
            options.setMaxErrorRetry(0);
            options.setProtocol(Protocol.HTTPS);
            var oss = new OSSClientBuilder().build(token.getOssInternetEndPoint(), token.getAccessKeyId(),
                    token.getAccessKeySecret(), token.getSecurityToken(), options);
            try {
                var metadata = new ObjectMetadata();
                metadata.setContentLength(image.length);
                metadata.setContentType(mediaType);
                oss.putObject(token.getBucketName(), object, new ByteArrayInputStream(image), metadata);
            } finally {
                oss.shutdown();
            }
            var request = new ImageModerationRequest()
                    .setService(kind == Kind.PROFILE_AVATAR ? avatarService : coverService)
                    .setServiceParameters(json.writeValueAsString(Map.of(
                            "ossBucketName", token.getBucketName(), "ossObjectName", object, "dataId", UUID.randomUUID().toString())));
            return result(client.imageModerationWithOptions(request, new RuntimeOptions()));
        } catch (Exception error) {
            LoggerFactory.getLogger(getClass()).warn("Alibaba image moderation unavailable ({})", error.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private synchronized DescribeUploadTokenResponseBodyData token() throws Exception {
        if (uploadToken == null || uploadToken.getExpiration() <= Instant.now().getEpochSecond() + 60) {
            var response = client.describeUploadToken();
            if (response.getBody() == null || !Objects.equals(response.getBody().getCode(), 200)
                    || response.getBody().getData() == null || response.getBody().getData().getExpiration() == null)
                throw unavailable();
            uploadToken = response.getBody().getData();
        }
        return uploadToken;
    }

    static Result result(ImageModerationResponse response) {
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
        String labels = data.getResult() == null ? "" : data.getResult().stream()
                .map(label -> label.getLabel()).filter(Objects::nonNull).distinct().collect(Collectors.joining(", "));
        return new Result(status, body.getRequestId(), labels);
    }

    private static DomainException unavailable() {
        return new DomainException("IMAGE_REVIEW_UNAVAILABLE", "图片审核暂不可用，请稍后重试。");
    }
}
