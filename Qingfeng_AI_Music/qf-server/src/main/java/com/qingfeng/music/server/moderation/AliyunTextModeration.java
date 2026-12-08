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

    @org.springframework.beans.factory.annotation.Autowired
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

    AliyunTextModeration(Client client, ObjectMapper json) { this.client = client; this.json = json; }

    Decision check(TextReviewWorkflow.Kind kind, String text) {
        // The API accepts at most 600 characters. Albums keep their existing 1,200-character limit.
        // Overlap catches risk phrases that straddle chunks; never approve a partially checked candidate.
        if (text.length() <= 600) return checkPart(kind, text);
        var labels = new java.util.LinkedHashSet<String>();
        Decision combined = null;
        for (int start = 0; start < text.length();) {
            int end = Math.min(text.length(), start + 500);
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            var result = checkPart(kind, text.substring(start, end));
            if (result.status() == TextReviewWorkflow.Status.REJECTED || result.status() == TextReviewWorkflow.Status.PROCESSING) return result;
            if (result.labels() != null && !result.labels().isBlank()) labels.add(result.labels());
            if (combined == null || result.status() == TextReviewWorkflow.Status.PENDING) combined = result;
            if (end == text.length()) break;
            start = end - 100;
            if (Character.isLowSurrogate(text.charAt(start))) start--;
        }
        return new Decision(combined.status(), combined.requestId(), String.join(",", labels));
    }

    private Decision checkPart(TextReviewWorkflow.Kind kind, String text) {
        if (client == null) return failed("CONFIGURATION", false);
        try {
            var request = new TextModerationRequest()
                    .setService(kind == TextReviewWorkflow.Kind.ARTIST_NAME ? "nickname_detection" : "comment_detection")
                    .setServiceParameters(json.writeValueAsString(Map.of("content", text)));
            var response = client.textModerationWithOptions(request,
                    new RuntimeOptions().setAutoretry(false).setMaxAttempts(1).setConnectTimeout(2500).setReadTimeout(5500));
            if (response != null && response.getBody() != null && !Objects.equals(response.getBody().getCode(), 200)) {
                Integer code = response.getBody().getCode();
                return failed(code == null ? "EMPTY_RESPONSE" : "PROVIDER_" + code,
                        code == null || code == 403 || code == 429 || code >= 500);
            }
            return classify(response, json);
        } catch (Exception failure) {
            LoggerFactory.getLogger(getClass()).warn("Alibaba text moderation unavailable ({})",
                    failure.getClass().getSimpleName());
            String code = failure instanceof com.aliyun.tea.TeaException tea ? tea.getCode() : "UNAVAILABLE";
            return failed(code, true);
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
        if (!Objects.toString(data.getManualTaskId(), "").isBlank()
                || !Objects.toString(data.getDescriptions(), "").isBlank())
            return new Decision(TextReviewWorkflow.Status.PENDING, body.getRequestId(), labels);
        String risk;
        try {
            var details = reason == null || reason.isBlank() ? null : json.readTree(reason);
            if (details != null && !details.isObject()) return new Decision(TextReviewWorkflow.Status.PENDING, body.getRequestId(), labels);
            risk = details == null ? "" : details.path("riskLevel").asText("");
        }
        catch (RuntimeException malformed) { return new Decision(TextReviewWorkflow.Status.PENDING, body.getRequestId(), labels); }
        var status = switch (risk) {
            case "high" -> TextReviewWorkflow.Status.REJECTED;
            case "medium", "low" -> TextReviewWorkflow.Status.PENDING;
            case "", "none" -> labels.equals("normal") || risk.equals("none") && labels.isEmpty()
                    ? TextReviewWorkflow.Status.APPROVED : TextReviewWorkflow.Status.PENDING;
            default -> TextReviewWorkflow.Status.PENDING;
        };
        return new Decision(status, body.getRequestId(), labels);
    }

    static Decision failed(String code, boolean retryable) {
        String safe = code != null && code.matches("[A-Za-z0-9_.-]{1,80}") ? code : "UNAVAILABLE";
        boolean permanent = safe.matches("(?i).*(AccessDenied|InvalidAccessKey|SignatureDoesNotMatch|Forbidden|InvalidSecurityToken).*");
        return new Decision(TextReviewWorkflow.Status.PROCESSING, null, null, safe, retryable && !permanent);
    }

    record Decision(TextReviewWorkflow.Status status, String requestId, String labels, String errorCode, boolean retryable) {
        Decision(TextReviewWorkflow.Status status, String requestId, String labels) { this(status, requestId, labels, null, false); }
    }

    static DomainException unavailable() {
        return new DomainException("TEXT_REVIEW_UNAVAILABLE", "内容审核暂不可用，请稍后重试。");
    }
}
