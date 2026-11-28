package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.observability.ProviderObservation;
import com.qingfeng.music.generation.application.port.MusicProvider;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProviderObservationTest {
    @Test void capturesOnlyFixedOperationAndOutcomeWithoutPayloadOrEndpoint() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var bytes = "{\"code\":200,\"data\":{\"taskId\":\"task\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        var events = new ArrayList<String>();
        ProviderObservation.install((operation, started, success) -> {
            assertTrue(started > 0); events.add(operation.name() + ":" + success);
        });
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/private?secret=value");
            LyricsHttpTransport.post(HttpClient.newHttpClient(), endpoint, "secret-key", "secret-lyrics");
            var provider = new KieSunoMusicProvider("secret-key", "V6", endpoint, HttpClient.newHttpClient());
            provider.submit(new MusicProvider.Request("title", "lyrics", "folk"), "local-key");
            assertEquals(List.of("LYRICS_HTTP:true", "MUSIC_HTTP:true"), events);
        } finally { ProviderObservation.clear(); server.stop(0); }
        assertEquals(0, ProviderObservation.start());
    }
    @Test void diagnosticsFailureDoesNotInterruptBusiness() {
        ProviderObservation.install((operation, started, success) -> { throw new IllegalStateException(); });
        try { var start = ProviderObservation.start(); assertDoesNotThrow(() -> ProviderObservation.finish(ProviderObservation.Operation.LYRICS_HTTP, start, false)); }
        finally { ProviderObservation.clear(); }
    }
    @Test void observesSynchronousHttpSuccessAndFailureWithoutPayload() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> { exchange.sendResponseHeaders(503, -1); exchange.close(); });
        server.start();
        var events = new ArrayList<String>();
        ProviderObservation.install((operation, started, success) -> events.add(operation.name() + ":" + success));
        try {
            var request = java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/secret")).build();
            var response = ProviderObservation.send(HttpClient.newHttpClient(), request, java.net.http.HttpResponse.BodyHandlers.ofString(), ProviderObservation.Operation.INSPIRATION_HTTP);
            assertEquals(503, response.statusCode());
            assertEquals(List.of("INSPIRATION_HTTP:false"), events);
        } finally { ProviderObservation.clear(); server.stop(0); }
    }
}
