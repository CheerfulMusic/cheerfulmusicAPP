package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.models.ImageModerationResponse;
import com.aliyun.green20220302.models.ImageModerationResponseBody;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyData;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyDataExt;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyDataExtTextInImage;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyDataExtTextInImageOcrResult;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyDataResult;
import com.qingfeng.music.common.exception.DomainException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;
import static com.qingfeng.music.server.moderation.ImageModerationGateway.Status.*;

class AliyunImageModerationTest {
    @Test void mapsAlibabaRiskLevelsAndDoesNotAllowUnknownOrFailedResponses() {
        assertEquals(APPROVED, AliyunImageModeration.result(response(200, 200, "none"), true).status());
        assertEquals(PENDING, AliyunImageModeration.result(response(200, 200, "low"), true).status());
        assertEquals(PENDING, AliyunImageModeration.result(response(200, 200, "medium"), true).status());
        assertEquals(REJECTED, AliyunImageModeration.result(response(200, 200, "high"), true).status());
        assertEquals("request", AliyunImageModeration.result(response(200, 200, "medium"), true).requestId());
        assertThrows(DomainException.class, () -> AliyunImageModeration.result(response(200, 500, "none"), true));
        assertThrows(DomainException.class, () -> AliyunImageModeration.result(response(429, 200, "none"), true));
        assertThrows(DomainException.class, () -> AliyunImageModeration.result(response(200, 200, null), true));
        assertThrows(DomainException.class, () -> AliyunImageModeration.result(response(200, 200, "unknown"), true));
    }

    @ParameterizedTest
    @CsvSource({"成人色情视频,ocr_pornography", "在 线 赌博,ocr_gambling", "毒品出售,ocr_drugs"})
    void rejectsExplicitPromotionsWhenAlibabaReportsNoRisk(String text, String label) {
        var response = ocrResponse("none", text);
        var result = AliyunImageModeration.result(response, true);
        assertEquals(REJECTED, result.status());
        assertEquals(label, result.labels());
        assertEquals(APPROVED, AliyunImageModeration.result(response, false).status());
    }

    @Test void routesAmbiguousTextAndPreventionPostersToReviewWithoutMaskingOtherRisks() {
        assertEquals(PENDING, AliyunImageModeration.result(ocrResponse("none", "海洛因"), true).status());
        assertEquals(PENDING, AliyunImageModeration.result(ocrResponse("none", "禁毒宣传", "警惕毒品出售"), true).status());
        assertEquals(REJECTED, AliyunImageModeration.result(ocrResponse("none", "禁毒宣传", "在", "线赌博"), true).status());
        assertEquals(REJECTED, AliyunImageModeration.result(ocrResponse("high", "扫黄公告"), true).status());
        assertEquals(APPROVED, AliyunImageModeration.result(ocrResponse("none", "夏天的音乐节"), true).status());
    }

    @Test void retainsTargetedProviderLabelsForReviewEvenWithNoOverallRisk() {
        var response = response(200, 200, "none");
        response.getBody().getData().setResult(List.of(new ImageModerationResponseBodyDataResult().setLabel("contraband_gamble_tii")));
        assertEquals(PENDING, AliyunImageModeration.result(response, true).status());
    }

    private static ImageModerationResponse ocrResponse(String risk, String... lines) {
        var response = response(200, 200, risk);
        var recognized = Arrays.stream(lines)
                .map(text -> new ImageModerationResponseBodyDataExtTextInImageOcrResult().setText(text)).toList();
        response.getBody().getData().setExt(new ImageModerationResponseBodyDataExt().setTextInImage(
                new ImageModerationResponseBodyDataExtTextInImage().setOcrResult(recognized)));
        return response;
    }

    private static ImageModerationResponse response(int http, int code, String risk) {
        return new ImageModerationResponse().setStatusCode(http).setBody(new ImageModerationResponseBody()
                .setCode(code).setRequestId("request")
                .setData(new ImageModerationResponseBodyData().setRiskLevel(risk)));
    }
}
