package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.*;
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
    private final HttpClient http;
    private final Clock clock;
    private final URI endpoint;
    private final Duration timeout;
    private volatile Rate cached;
    private Instant retryAt=Instant.EPOCH;
    private CompletableFuture<Rate> inFlight;
    @org.springframework.beans.factory.annotation.Autowired
    WeChatExchangeRates(ObjectMapper json) {
        this(json,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build(),Clock.systemUTC(),
            URI.create("https://open.er-api.com/v6/latest/USD"),Duration.ofSeconds(7));
    }
    WeChatExchangeRates(ObjectMapper json,HttpClient http,Clock clock,URI endpoint,Duration timeout) {
        this.json=json;this.http=http;this.clock=clock;this.endpoint=endpoint;this.timeout=timeout;
    }
    Rate current() {
        CompletableFuture<Rate> pending;boolean start=false;Rate fallback;
        synchronized(this) {
            Instant now=clock.instant();
            fallback=cached!=null && fresh(cached,now)?cached:null;
            if(now.isBefore(retryAt)) {if(fallback!=null)return fallback;throw unavailable();}
            pending=inFlight;
            if(pending==null) {pending=new CompletableFuture<>();inFlight=pending;start=true;}
        }
        // Neither the provider nor waiting for the shared response holds the quote monitor.
        if(start)refresh(pending);
        if(fallback!=null)return fallback;
        try { return pending.get(); }
        catch(InterruptedException interrupted) {Thread.currentThread().interrupt();throw unavailable();}
        catch(ExecutionException failed) {throw unavailable();}
    }
    private void refresh(CompletableFuture<Rate> result) {
        result.whenComplete((rate,failure)->{
            synchronized(this) {
                if(inFlight!=result)return;
                if(failure==null)cached=rate;
                retryAt=clock.instant().plusSeconds(failure==null?3600:30);
                inFlight=null;
            }
        });
        // This deadline covers headers AND the entire body, including a stalled final byte.
        result.orTimeout(timeout.toMillis(),TimeUnit.MILLISECONDS);
        try {
            var request=HttpRequest.newBuilder(endpoint).timeout(timeout).GET().build();
            var exchange=http.sendAsync(request,info->{
                if(info.statusCode()!=200)throw unavailable();
                return new LimitedBody();
            });
            result.whenComplete((rate,failure)->{if(failure!=null)exchange.cancel(true);});
            exchange.whenComplete((response,failure)->{
                if(failure!=null)result.completeExceptionally(failure);
                else try {result.complete(parse(json.readTree(response.body()),clock.instant()));}
                catch(RuntimeException invalid) {result.completeExceptionally(invalid);}
            });
        } catch(RuntimeException failed) {result.completeExceptionally(failed);}
    }
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody(){return body;}
        public void onSubscribe(Flow.Subscription value){subscription=value;value.request(1);}
        public void onNext(List<ByteBuffer> buffers) {
            for(var buffer:buffers) {
                if(buffer.remaining()>65536-bytes.size()) {
                    subscription.cancel();body.completeExceptionally(unavailable());return;
                }
                byte[] chunk=new byte[buffer.remaining()];buffer.get(chunk);bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        public void onError(Throwable failure){body.completeExceptionally(failure);}
        public void onComplete(){body.complete(bytes.toByteArray());}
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
