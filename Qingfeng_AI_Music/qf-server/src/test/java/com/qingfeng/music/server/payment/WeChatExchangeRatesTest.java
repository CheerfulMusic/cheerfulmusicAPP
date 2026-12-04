package com.qingfeng.music.server.payment;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
class WeChatExchangeRatesTest {
    ObjectMapper json=new ObjectMapper();Instant now=Instant.parse("2026-12-04T12:00:00Z");
    @Test void validatesRateAgeBaseAndCurrencyBeforeRoundingToCnyCents() {
        var data=json.readTree("{\"result\":\"success\",\"base_code\":\"USD\",\"time_last_update_unix\":"+now.minusSeconds(60).getEpochSecond()+",\"rates\":{\"CNY\":7.12345678}}");
        var rate=WeChatExchangeRates.parse(data,now);assertEquals(7052,rate.convert(990));
        assertThrows(RuntimeException.class,()->WeChatExchangeRates.parse(data,now.plusSeconds(172800)));
        assertThrows(RuntimeException.class,()->WeChatExchangeRates.parse(data,now.minusSeconds(3600)));
        ((tools.jackson.databind.node.ObjectNode)data).put("base_code","GBP");assertThrows(RuntimeException.class,()->WeChatExchangeRates.parse(data,now));
    }
}
