package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.models.ImageModerationResponse;
import com.aliyun.green20220302.models.ImageModerationResponseBody;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyData;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyDataExt;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyDataExtTextInImage;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyDataExtTextInImageOcrResult;
import com.aliyun.green20220302.models.ImageModerationResponseBody.ImageModerationResponseBodyDataResult;
import com.aliyun.green20220302.Client;
import com.aliyun.green20220302.models.DescribeUploadTokenResponse;
import com.aliyun.green20220302.models.DescribeUploadTokenResponseBody;
import com.aliyun.green20220302.models.DescribeUploadTokenResponseBody.DescribeUploadTokenResponseBodyData;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.teautil.models.RuntimeOptions;
import java.io.InputStream;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;
import com.qingfeng.music.common.exception.DomainException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static com.qingfeng.music.server.moderation.ImageModerationGateway.Status.*;

class AliyunImageModerationTest {
    @Test void tokenUploadAndModerationHaveExplicitTimeoutsWithoutSdkRetries() throws Exception {
        var client = mock(Client.class);
        var oss = mock(OSS.class);
        var config = new AtomicReference<ClientBuilderConfiguration>();
        when(client.describeUploadTokenWithOptions(any())).thenReturn(token());
        when(client.imageModerationWithOptions(any(), any())).thenReturn(response(200, 200, "none"));
        var gateway = new AliyunImageModeration(new MockEnvironment(), new ObjectMapper(), client, (token, options) -> {
            config.set(options);
            return oss;
        });
        assertEquals(APPROVED, gateway.check(ImageModerationGateway.Kind.DISTRIBUTION_COVER, new byte[]{1}, "image/jpeg").status());
        assertEquals(APPROVED, gateway.check(ImageModerationGateway.Kind.DISTRIBUTION_COVER, new byte[]{1}, "image/jpeg").status());
        var tokenOptions = ArgumentCaptor.forClass(RuntimeOptions.class);
        verify(client).describeUploadTokenWithOptions(tokenOptions.capture());
        assertOptions(tokenOptions.getValue());
        var scanOptions = ArgumentCaptor.forClass(RuntimeOptions.class);
        verify(client, times(2)).imageModerationWithOptions(any(), scanOptions.capture());
        scanOptions.getAllValues().forEach(AliyunImageModerationTest::assertOptions);
        assertEquals(2500, config.get().getConnectionRequestTimeout());
        assertTrue(config.get().isRequestTimeoutEnabled());
        assertEquals(10000, config.get().getRequestTimeout());
        assertEquals(0, config.get().getMaxErrorRetry());
        verify(oss, times(2)).shutdown();
    }

    @Test void failedStagingUploadRefreshesTemporaryCredentialsBeforeTheNextAttempt() throws Exception {
        var client = mock(Client.class);
        var oss = mock(OSS.class);
        when(client.describeUploadTokenWithOptions(any())).thenReturn(token());
        when(client.imageModerationWithOptions(any(), any())).thenReturn(response(200, 200, "none"));
        var expired = mock(OSSException.class);
        when(expired.getErrorCode()).thenReturn("SecurityTokenExpired");
        when(expired.getMessage()).thenReturn("sensitive signed URL must not reach callers");
        when(oss.putObject(anyString(), anyString(), any(InputStream.class), any(ObjectMetadata.class)))
                .thenThrow(expired).thenReturn(null);
        var gateway = new AliyunImageModeration(new MockEnvironment(), new ObjectMapper(), client, (token, options) -> oss);
        var error = gateway.check(ImageModerationGateway.Kind.DISTRIBUTION_COVER, new byte[]{1}, "image/jpeg");
        assertEquals(PROCESSING, error.status());
        assertEquals("SecurityTokenExpired", error.errorCode());
        assertTrue(error.retryable());
        assertFalse(error.labels().contains("signed URL"));
        assertEquals(APPROVED, gateway.check(ImageModerationGateway.Kind.DISTRIBUTION_COVER, new byte[]{1}, "image/jpeg").status());
        verify(client, times(2)).describeUploadTokenWithOptions(any());
        verify(oss, times(2)).shutdown();
    }

    private static void assertOptions(RuntimeOptions options) {
        assertEquals(2500, options.getConnectTimeout());
        assertEquals(5500, options.getReadTimeout());
        assertFalse(options.getAutoretry());
        assertEquals(1, options.getMaxAttempts());
    }

    @ParameterizedTest
    @CsvSource({"403,true", "405,true", "408,false", "500,true", "407,false"})
    void serviceErrorsHaveSafeRetryPolicyAndNeverBecomeContentRejection(int code, boolean retryable) throws Exception {
        var client = mock(Client.class);
        var oss = mock(OSS.class);
        when(client.describeUploadTokenWithOptions(any())).thenReturn(token());
        when(client.imageModerationWithOptions(any(), any())).thenReturn(response(200, code, "none"));
        var gateway = new AliyunImageModeration(new MockEnvironment(), new ObjectMapper(), client, (token, options) -> oss);
        var result = gateway.check(ImageModerationGateway.Kind.SONG_COVER, new byte[]{1}, "image/jpeg");
        assertEquals(PROCESSING, result.status());
        assertEquals("PROVIDER_" + code, result.errorCode());
        assertEquals(retryable, result.retryable());
    }

    private static DescribeUploadTokenResponse token() {
        var token = new DescribeUploadTokenResponseBodyData().setExpiration(Math.toIntExact(Instant.now().getEpochSecond() + 3600))
                .setBucketName("review-fixture").setFileNamePrefix("fixture/").setOssInternetEndPoint("https://fixture.invalid")
                .setAccessKeyId("fixture").setAccessKeySecret("fixture").setSecurityToken("fixture");
        return new DescribeUploadTokenResponse().setStatusCode(200)
                .setBody(new DescribeUploadTokenResponseBody().setCode(200).setData(token));
    }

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
