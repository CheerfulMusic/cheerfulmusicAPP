package com.qingfeng.music.infrastructure.provider;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class AiRateBudgetTest {
    @Test void shortOpenAiCallsReserveOutputCeilingForRateButKeepDailyEnvelope() {
        String body="{\"model\":\"gpt-6.2-sol\",\"max_output_tokens\":8000,\"input\":\"Reply OK\"}";
        assertEquals(8000,AiModelUsage.rateEstimate(body));
        assertTrue(AiModelUsage.estimate(body)>8000);
    }
    @Test void longInputStillReservesItsFullConservativeBound() {
        String body="{\"max_output_tokens\":8,\"input\":\""+"a".repeat(10000)+"\"}";
        assertTrue(AiModelUsage.rateEstimate(body)>10000);
        assertEquals(AiModelUsage.estimate(body)-8,AiModelUsage.rateEstimate(body));
    }
}
