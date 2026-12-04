package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.common.concurrent.LyricsRequestBudget;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.Flow;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class LyricsHttpTransport {
    private static final System.Logger LOG = System.getLogger(LyricsHttpTransport.class.getName());
    private LyricsHttpTransport() {}

    static HttpClient.Builder configureProxy(HttpClient.Builder builder, String proxyUrl, String provider) {
        if (proxyUrl.isBlank()) return builder;
        String error = provider + " lyrics proxy must be http://host:port";
        final URI proxy;
        try {
            proxy = URI.create(proxyUrl.trim());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(error);
        }
        if (!"http".equalsIgnoreCase(proxy.getScheme()) || proxy.getHost() == null ||
                proxy.getPort() < 1 || proxy.getPort() > 65535 || proxy.getUserInfo() != null ||
                !proxy.getPath().isEmpty() || proxy.getQuery() != null || proxy.getFragment() != null)
            throw new IllegalArgumentException(error);
        return builder.proxy(ProxySelector.of(new InetSocketAddress(proxy.getHost(), proxy.getPort())));
    }

    static LyricsWireJournal.Reply post(HttpClient client, URI endpoint, String key, String json)
            throws IOException, InterruptedException {
        return post(client, endpoint, key, json, Duration.ofSeconds(90));
    }

    static LyricsWireJournal.Reply post(HttpClient client, URI endpoint, String key, String json, Duration maximum)
            throws IOException, InterruptedException {
        return post(client, endpoint, key, json, maximum, null);
    }

    static LyricsWireJournal.Reply post(HttpClient client, URI endpoint, String key, String json, Duration maximum, String userAgent)
            throws IOException, InterruptedException {
        return post(client,endpoint,key,json,maximum,userAgent,false);
    }

    static LyricsWireJournal.Reply post(HttpClient client, URI endpoint, String key, String json, Duration maximum,
                                      String userAgent, boolean reportConnectTimeout) throws IOException, InterruptedException {
        if (maximum.isZero() || maximum.isNegative()) throw new java.net.http.HttpTimeoutException("Lyrics transport budget exhausted");
        long deadline = LyricsRequestBudget.deadline(
            com.qingfeng.music.common.concurrent.AgentRequestScope.timeout(maximum));
        var journal = AiModelUsage.lyricsJournal();
        if (journal != null) return journal.exchange(endpoint,json,()->transmit(client,endpoint,key,json,
            LyricsRequestBudget.capDeadline(deadline),userAgent,true,reportConnectTimeout));
        return transmit(client,endpoint,key,json,deadline,userAgent,false,reportConnectTimeout);
    }

    private static LyricsWireJournal.Reply transmit(HttpClient client, URI endpoint, String key, String json,
                                                    long deadline, String userAgent, boolean journaled, boolean reportConnectTimeout)
            throws IOException, InterruptedException {
        String wireBody = LimitedSupplierSpend.wireText(endpoint, json);
        for (int attempt = 0; ; attempt++) {
            com.qingfeng.music.common.concurrent.AgentRequestScope.check();
            if (System.nanoTime() >= deadline) throw new java.net.http.HttpTimeoutException("Lyrics transport budget exhausted");
            var bodyStarted = new AtomicBoolean();
            var delegate = HttpRequest.BodyPublishers.ofString(wireBody);
            var body = new HttpRequest.BodyPublisher() {
                @Override public long contentLength() { return delegate.contentLength(); }
                @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                    bodyStarted.set(true);
                    delegate.subscribe(subscriber);
                }
            };
            var request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())))
                .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                .POST(body);
            if (userAgent != null) request.header("User-Agent", userAgent);
            try {
                LimitedSupplierSpend.text(endpoint, wireBody);
                var tokens = journaled ? null : AiModelUsage.before(endpoint, wireBody);
                var outgoing = request.build();
                long observation = com.qingfeng.music.common.observability.ProviderObservation.start();
                boolean observedSuccess = false;
                HttpResponse<String> response;
                try {
                    response = AiModelUsage.active() || LyricsRequestBudget.boundsResponseBody() ? ProviderHttp.read(client, outgoing, deadline)
                        : client.send(outgoing, HttpResponse.BodyHandlers.ofString());
                    observedSuccess = response.statusCode() / 100 == 2;
                } finally {
                    com.qingfeng.music.common.observability.ProviderObservation.finish(com.qingfeng.music.common.observability.ProviderObservation.Operation.LYRICS_HTTP, observation, observedSuccess);
                }
                if (tokens != null && response.statusCode() / 100 == 2) AiModelUsage.reported(tokens, response.body());
                return new LyricsWireJournal.Reply(response.statusCode(),response.body(),
                    response.headers().firstValue("x-request-id").orElse(""),
                    RetryAfter.parse(response.headers().firstValue("Retry-After").orElse(""),java.time.Instant.now()));
            } catch (ConnectException | HttpConnectTimeoutException | UnknownHostException connectionFailure) {
                logFailure(endpoint, attempt, bodyStarted.get(), connectionFailure);
                // Once the transport has requested the body, acceptance is uncertain even if reconnecting failed.
                if (bodyStarted.get()) throw connectionFailure;
                if (reportConnectTimeout && connectionFailure instanceof HttpConnectTimeoutException)
                    throw new DomainException("LYRICS_PROVIDER_CONNECT_TIMEOUT","连接歌词服务超时，创作描述已保留。");
                if (journaled || attempt != 0) throw connectFailed();
                pauseBeforeRetry(deadline);
            } catch (IOException transportFailure) {
                logFailure(endpoint, attempt, bodyStarted.get(), transportFailure);
                throw transportFailure;
            }
        }
    }

    static void pauseBeforeRetry(long deadline) throws InterruptedException {
        long pause = TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextInt(150, 351));
        TimeUnit.NANOSECONDS.sleep(Math.min(pause, deadline - System.nanoTime()));
    }

    static DomainException connectFailed() {
        return new DomainException("LYRICS_PROVIDER_CONNECT_FAILED", "暂时连不上歌词服务，创作描述已保留，可以稍后重试。");
    }

    static DomainException rateLimited() {
        return new DomainException("AI_PROVIDER_RATE_LIMITED", "模型服务当前额度已满，请稍后重试。");
    }

    private static void logFailure(URI endpoint, int attempt, boolean bodyStarted, IOException failure) {
        Throwable cause = failure;
        // Log exception types only: messages and stack traces can contain keys, URLs or user material.
        for (int depth = 0; depth < 8 && cause.getCause() != null && cause.getCause() != cause; depth++)
            cause = cause.getCause();
        LOG.log(System.Logger.Level.WARNING,
            "Lyrics transport failure: host={0}, attempt={1}, bodyStarted={2}, type={3}, causeType={4}",
            endpoint.getHost(), attempt + 1, bodyStarted, failure.getClass().getSimpleName(), cause.getClass().getSimpleName());
    }
}
