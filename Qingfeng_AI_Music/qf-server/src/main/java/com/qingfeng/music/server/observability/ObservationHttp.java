package com.qingfeng.music.server.observability;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.Flow;

/** Bounds both the complete response body and its lifetime, including stalled chunked responses. */
final class ObservationHttp {
    private ObservationHttp() {}

    static CompletableFuture<HttpResponse<byte[]>> send(HttpClient client, HttpRequest request,
                                                       int maximumBytes, Duration deadline) {
        var exchange = client.sendAsync(request, ignored -> new LimitedBody(maximumBytes));
        // A streaming InputStream completes at the headers. This body completes only at EOF.
        // Keep the original future so a deadline cancels the actual exchange as well.
        var bounded = exchange.copy().orTimeout(deadline.toMillis(), TimeUnit.MILLISECONDS);
        bounded.whenComplete((response, failure) -> {
            if (failure != null && !exchange.isDone()) exchange.cancel(true);
        });
        return bounded;
    }

    static <T> T await(CompletableFuture<T> response) throws InterruptedException {
        try {
            return response.get();
        } catch (InterruptedException interrupted) {
            response.cancel(true);
            throw interrupted;
        } catch (ExecutionException failure) {
            throw new IllegalStateException("Observation response unavailable", failure.getCause());
        }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int maximum;
        private final ByteArrayOutputStream bytes;
        private final CompletableFuture<byte[]> complete = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedBody(int maximum) {
            this.maximum = maximum;
            this.bytes = new ByteArrayOutputStream(Math.min(maximum, 8192));
        }

        @Override public CompletionStage<byte[]> getBody() { return complete; }
        @Override public void onSubscribe(Flow.Subscription value) {
            if (subscription != null) { value.cancel(); return; }
            subscription = value;
            value.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if (complete.isDone()) return;
            for (var buffer : buffers) {
                if (buffer.remaining() > maximum - bytes.size()) {
                    subscription.cancel();
                    complete.completeExceptionally(new IllegalStateException("Observation response exceeds limit"));
                    return;
                }
                var part = new byte[buffer.remaining()];
                buffer.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable failure) { complete.completeExceptionally(failure); }
        @Override public void onComplete() { complete.complete(bytes.toByteArray()); }
    }
}
