package com.qingfeng.music.server;

import java.io.IOException;
import java.net.http.*;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** An explicitly consenting loopback customer for business-flow and capacity fixtures. */
final class CommercialTestClient {
    private static final ObjectMapper JSON=new ObjectMapper();
    private CommercialTestClient() {}
    static HttpResponse<String> send(HttpClient client,HttpRequest request) throws IOException,InterruptedException {
        if (!"127.0.0.1".equals(request.uri().getHost())) throw new IllegalArgumentException("Loopback fixture required");
        var response=client.send(request,HttpResponse.BodyHandlers.ofString());
        if (response.statusCode()!=428) return response;
        var body=JSON.readTree(response.body());
        assertEquals("CREATION_QUOTE_REQUIRED",body.get("code").asString());
        var quote=body.get("quote");
        long total=quote.get("items").properties().stream().mapToLong(entry->entry.getValue().asLong()).sum();
        assertEquals(total,quote.get("total").asLong());
        var confirmed=HttpRequest.newBuilder(request,(header,value)->true).header("X-Creation-Confirmation",quote.get("id").asString()).build();
        return client.send(confirmed,HttpResponse.BodyHandlers.ofString());
    }
}
