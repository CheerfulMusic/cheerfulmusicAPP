package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.models.ImageModerationResponse;
import com.aliyun.green20220302.models.ImageModerationResponseBody;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyData;
import com.qingfeng.music.common.exception.DomainException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static com.qingfeng.music.server.moderation.ImageModerationGateway.Status.*;

class AliyunImageModerationTest {
    @Test void mapsAlibabaRiskLevelsAndDoesNotAllowUnknownOrFailedResponses() {
        assertEquals(APPROVED, AliyunImageModeration.result(response(200, 200, "none")).status());
        assertEquals(PENDING, AliyunImageModeration.result(response(200, 200, "low")).status());
        assertEquals(PENDING, AliyunImageModeration.result(response(200, 200, "medium")).status());
        assertEquals(REJECTED, AliyunImageModeration.result(response(200, 200, "high")).status());
        assertEquals("request", AliyunImageModeration.result(response(200, 200, "medium")).requestId());
        assertThrows(DomainException.class, () -> AliyunImageModeration.result(response(200, 500, "none")));
        assertThrows(DomainException.class, () -> AliyunImageModeration.result(response(429, 200, "none")));
        assertThrows(DomainException.class, () -> AliyunImageModeration.result(response(200, 200, null)));
        assertThrows(DomainException.class, () -> AliyunImageModeration.result(response(200, 200, "unknown")));
    }

    private static ImageModerationResponse response(int http, int code, String risk) {
        return new ImageModerationResponse().setStatusCode(http).setBody(new ImageModerationResponseBody()
                .setCode(code).setRequestId("request")
                .setData(new ImageModerationResponseBodyData().setRiskLevel(risk)));
    }
}
