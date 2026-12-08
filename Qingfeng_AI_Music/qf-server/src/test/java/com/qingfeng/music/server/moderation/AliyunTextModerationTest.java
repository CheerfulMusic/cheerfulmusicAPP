package com.qingfeng.music.server.moderation;

import com.aliyun.green20220302.Client;
import com.aliyun.green20220302.models.TextModerationResponse;
import com.aliyun.green20220302.models.TextModerationResponseBody;
import com.aliyun.green20220302.models.TextModerationResponseBody.TextModerationResponseBodyData;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AliyunTextModerationTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test void missingConfigurationAndPermissionErrorsAreNotRepeatedOrReportedAsContentRejections() throws Exception {
        assertFalse(new AliyunTextModeration((Client)null,json).check(TextReviewWorkflow.Kind.ARTIST_BIO,"简介").retryable());
        var client=mock(Client.class);
        when(client.textModerationWithOptions(any(),any())).thenReturn(response(408,null,null));
        var result=new AliyunTextModeration(client,json).check(TextReviewWorkflow.Kind.ARTIST_BIO,"简介");
        assertEquals(TextReviewWorkflow.Status.PROCESSING,result.status()); assertFalse(result.retryable());
        assertEquals("PROVIDER_408",result.errorCode());
        assertFalse(AliyunTextModeration.failed("SignatureDoesNotMatch",true).retryable());
        assertEquals("UNAVAILABLE",AliyunTextModeration.failed("signed-url?secret=private",true).errorCode());
    }

    @Test void temporaryProviderErrorsCanRetryWithinTheWorkflowBudget() throws Exception {
        var client=mock(Client.class);
        when(client.textModerationWithOptions(any(),any())).thenReturn(response(500,null,null));
        var result=new AliyunTextModeration(client,json).check(TextReviewWorkflow.Kind.SONG_DESCRIPTION,"简介");
        assertTrue(result.retryable()); assertEquals("PROVIDER_500",result.errorCode());
    }

    @Test void manualAndMalformedReceiptsNeverBecomeAnAutomaticApproval() {
        var manual=response(200,"normal",null);
        manual.getBody().getData().setManualTaskId("requires-human");
        assertEquals(TextReviewWorkflow.Status.PENDING,AliyunTextModeration.classify(manual,json).status());
        assertEquals(TextReviewWorkflow.Status.PENDING,AliyunTextModeration.classify(response(200,"normal","[]"),json).status());
        assertEquals(TextReviewWorkflow.Status.PENDING,AliyunTextModeration.classify(response(200,"normal","not-json"),json).status());
    }

    @Test void longDescriptionsRespectTheApiLimitAndCheckRiskAcrossChunkBoundaries() throws Exception {
        var client=mock(Client.class);
        var chunks=new java.util.ArrayList<String>();
        when(client.textModerationWithOptions(any(),any())).thenAnswer(call->{
            var request=call.getArgument(0,com.aliyun.green20220302.models.TextModerationRequest.class);
            String content=json.readTree(request.getServiceParameters()).path("content").asText(); chunks.add(content);
            return content.contains("风险词") ? response(200,"political_content","{\"riskLevel\":\"high\"}") : response(200,"normal",null);
        });
        String input="甲".repeat(499)+"风险词"+"乙".repeat(698);
        assertEquals(TextReviewWorkflow.Status.REJECTED,new AliyunTextModeration(client,json).check(TextReviewWorkflow.Kind.ALBUM_DESCRIPTION,input).status());
        assertEquals(2,chunks.size()); assertTrue(chunks.stream().allMatch(part->part.length()<=600));
    }

    @Test void partialFailureDoesNotApproveALongCandidateAndUnicodePairsRemainIntact() throws Exception {
        var client=mock(Client.class);
        var chunks=new java.util.ArrayList<String>();
        when(client.textModerationWithOptions(any(),any())).thenAnswer(call->{
            var request=call.getArgument(0,com.aliyun.green20220302.models.TextModerationRequest.class);
            String part=json.readTree(request.getServiceParameters()).path("content").asText(); chunks.add(part);
            return chunks.size()==2 ? response(581,null,null) : response(200,"normal",null);
        });
        var result=new AliyunTextModeration(client,json).check(TextReviewWorkflow.Kind.ALBUM_DESCRIPTION,"🌙".repeat(550));
        assertEquals(TextReviewWorkflow.Status.PROCESSING,result.status());
        assertTrue(chunks.stream().allMatch(part->part.length()<=600 && !Character.isLowSurrogate(part.charAt(0)) && !Character.isHighSurrogate(part.charAt(part.length()-1))));
    }

    private static TextModerationResponse response(int code,String labels,String reason) {
        return new TextModerationResponse().setStatusCode(200).setBody(new TextModerationResponseBody().setCode(code).setRequestId("test-request")
                .setData(new TextModerationResponseBodyData().setLabels(labels).setReason(reason)));
    }
}
