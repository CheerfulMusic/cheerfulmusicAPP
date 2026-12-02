package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.Client;
import com.aliyun.green20220302.models.TextModerationRequest;
import com.aliyun.green20220302.models.TextModerationResponse;
import com.aliyun.teaopenapi.models.Config;
import com.aliyun.teautil.models.RuntimeOptions;
import com.qingfeng.music.common.exception.DomainException;
import java.util.Map;
import java.util.Objects;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
class AliyunTextModeration {
    private static final String PREFIX = "qingfeng.text-review.aliyun.";
    private static final String IMAGE_PREFIX = "qingfeng.image-review.aliyun.";
    private final Client client;
    private final ObjectMapper json;

    AliyunTextModeration(Environment env, ObjectMapper json) {
        this.json = json;
        if (!env.getProperty("qingfeng.text-review.enabled", Boolean.class, false)) {
            client = null;
            return;
        }
        String key = env.getProperty(PREFIX + "access-key-id", env.getProperty(IMAGE_PREFIX + "access-key-id", ""));
        String secret = env.getProperty(PREFIX + "access-key-secret", env.getProperty(IMAGE_PREFIX + "access-key-secret", ""));
        if (key.isBlank() || secret.isBlank()) {
            client = null;
            return;
        }
        try {
            client = new Client(new Config().setAccessKeyId(key).setAccessKeySecret(secret)
                    .setEndpoint(env.getProperty(PREFIX + "endpoint",
                            env.getProperty(IMAGE_PREFIX + "endpoint", "green-cip.cn-shanghai.aliyuncs.com")))
                    .setProtocol("HTTPS").setConnectTimeout(2500).setReadTimeout(5500));
        } catch (Exception failure) {
            throw new IllegalStateException("阿里云文本审核客户端配置无效");
        }
    }

    Decision check(TextReviewWorkflow.Kind kind, String text) {
        if (client == null) throw unavailable();
        try {
            var request = new TextModerationRequest()
                    .setService(kind == TextReviewWorkflow.Kind.ARTIST_NAME ? "nickname_detection" : "comment_detection")
                    .setServiceParameters(json.writeValueAsString(Map.of("content", text)));
            return classify(client.textModerationWithOptions(request, new RuntimeOptions()), json);
        } catch (Exception failure) {
            LoggerFactory.getLogger(getClass()).warn("Alibaba text moderation unavailable ({})",
                    failure.getClass().getSimpleName());
            throw unavailable();
        }
    }

    static Decision classify(TextModerationResponse response, ObjectMapper json) {
        var body = response == null ? null : response.getBody();
        if (response == null || !Objects.equals(response.getStatusCode(), 200) || body == null
                || !Objects.equals(body.getCode(), 200) || body.getData() == null) throw unavailable();
        var data = body.getData();
        String labels = Objects.toString(data.getLabels(), "").strip();
        String reason = data.getReason();
        // These two services send explicit empty strings for a completed check with no findings.
        if ("".equals(data.getLabels()) && "".equals(reason)
                && "OK".equals(body.getMessage()) && body.getRequestId() != null && !body.getRequestId().isBlank()
                && Objects.toString(data.getDescriptions(), "").isBlank()
                && Objects.toString(data.getManualTaskId(), "").isBlank()
                && (data.getExt() == null || data.getExt().getLlmContent() == null)) {
            return new Decision(TextReviewWorkflow.Status.APPROVED, body.getRequestId(), labels);
        }
        String risk = reason == null || reason.isBlank() ? "" : json.readTree(reason).path("riskLevel").asText("");
        var status = switch (risk) {
            case "high" -> TextReviewWorkflow.Status.REJECTED;
            case "medium", "low" -> TextReviewWorkflow.Status.PENDING;
            case "", "none" -> labels.equals("normal") || risk.equals("none") && labels.isEmpty()
                    ? TextReviewWorkflow.Status.APPROVED : TextReviewWorkflow.Status.PENDING;
            default -> TextReviewWorkflow.Status.PENDING;
        };
        return new Decision(status, body.getRequestId(), labels);
    }

    record Decision(TextReviewWorkflow.Status status, String requestId, String labels) {}

    static DomainException unavailable() {
        return new DomainException("TEXT_REVIEW_UNAVAILABLE", "内容审核暂不可用，请稍后重试。");
    }
}
