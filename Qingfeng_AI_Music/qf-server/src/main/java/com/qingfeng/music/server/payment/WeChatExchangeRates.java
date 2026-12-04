package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Daily commercial reference rate; never presented as the wallet/provider's guaranteed FX rate. */
@Component @Profile({"mysql","test"})
class WeChatExchangeRates {
    static final String SOURCE="https://www.exchangerate-api.com";
    record Rate(BigDecimal value, Instant updatedAt) {
        long convert(long usdMinor) {
            return BigDecimal.valueOf(usdMinor).multiply(value).setScale(0,RoundingMode.HALF_UP).longValueExact();
        }
    }
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private volatile Rate cached;
    private Instant retryAt=Instant.EPOCH;
    WeChatExchangeRates(ObjectMapper json) { this.json=json; }
    synchronized Rate current() {
        Instant now=Instant.now();
        if(cached!=null && now.isBefore(retryAt) && fresh(cached,now))return cached;
        if(now.isBefore(retryAt))throw unavailable();
        retryAt=now.plusSeconds(3600);
        try {
            var request=HttpRequest.newBuilder(URI.create("https://open.er-api.com/v6/latest/USD"))
                .timeout(Duration.ofSeconds(7)).GET().build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var body=response.body()) {
                if(response.statusCode()!=200)throw unavailable();
                byte[] bytes=body.readNBytes(65537);
                if(bytes.length>65536)throw unavailable();
                cached=parse(json.readTree(bytes),now);
            }
            return cached;
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();throw unavailable();
        } catch(Exception failed) {
            if(cached!=null && fresh(cached,now))return cached;
            throw unavailable();
        }
    }
    static Rate parse(JsonNode data,Instant now) {
        if(!"success".equals(data.path("result").asString()) || !"USD".equals(data.path("base_code").asString())
            || !data.path("rates").path("CNY").isNumber() || !data.path("time_last_update_unix").isIntegralNumber())throw unavailable();
        var value=new BigDecimal(data.path("rates").path("CNY").toString()).setScale(8,RoundingMode.HALF_UP);
        var rate=new Rate(value,Instant.ofEpochSecond(data.path("time_last_update_unix").asLong()));
        if(value.compareTo(new BigDecimal("0.1"))<0 || value.compareTo(new BigDecimal("100"))>0 || !fresh(rate,now))throw unavailable();
        return rate;
    }
    private static boolean fresh(Rate rate,Instant now) {
        return !rate.updatedAt().isAfter(now.plusSeconds(300)) && rate.updatedAt().isAfter(now.minus(Duration.ofHours(48)));
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"人民币报价暂不可用，请稍后重试 / CNY quote unavailable");
    }
}
