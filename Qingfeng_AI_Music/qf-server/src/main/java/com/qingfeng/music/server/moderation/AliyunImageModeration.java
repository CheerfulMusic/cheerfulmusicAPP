package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.Client;
import com.aliyun.green20220302.models.DescribeUploadTokenResponseBody.DescribeUploadTokenResponseBodyData;
import com.aliyun.green20220302.models.ImageModerationRequest;
import com.aliyun.green20220302.models.ImageModerationResponse;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyData;
import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.OSSClientBuilder;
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
            LoggerFactory.getLogger(getClass()).warn("Alibaba image moderation unavailable ({})", error.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private Result moderate(String service, String bucket, String object, boolean enhanced) throws Exception {
        var parameters = new HashMap<>(Map.of(
                "ossBucketName", bucket, "ossObjectName", object, "dataId", UUID.randomUUID().toString()));
        if (enhanced) parameters.put("infoType", "textInImage");
        var request = new ImageModerationRequest().setService(service)
                .setServiceParameters(json.writeValueAsString(parameters));
        return result(client.imageModerationWithOptions(request, new RuntimeOptions()), enhanced);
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
}
