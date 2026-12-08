package com.qingfeng.music.server.security;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LogtoDirectoryTest {
    @Test void onlyCompleteExactManagementResultsCanAuthorizeRouting() throws IOException {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
        var result=new AtomicReference<>(new Result(200,"0","[]"));
        var reads=new AtomicInteger();
        server.createContext("/oidc/token",request->reply(request,new Result(200,null,
            """
            {"access_token":"local-fixture","token_type":"Bearer","expires_in":3600}
            """)));
        server.createContext("/api/users",request->{
            reads.incrementAndGet();
            String query=request.getRequestURI().getRawQuery();
            boolean email=query.contains("search.primaryEmail=someone%40example.test")&&query.contains("mode.primaryEmail=exact");
            boolean social=query.contains("identityType=social&identityProvider=google&identityId=google-fixture-id");
            if(!"Bearer local-fixture".equals(request.getRequestHeaders().getFirst("Authorization"))||!(email||social)){
                reply(request,new Result(400,null,"{}"));
                return;
            }
            reply(request,result.get());
        });
        server.start();
        try {
            URI base=URI.create("http://127.0.0.1:"+server.getAddress().getPort());
            var directory=new LogtoDirectory(base,"https://default.logto.app/api","test-client","test-only");
            var contact=LogtoAccountRouter.Locator.of("email","someone@example.test");
            assertEquals(LogtoAccountRouter.Lookup.complete(Set.of()),directory.lookup(contact));
            result.set(new Result(200,"1","""
                [{"id":"old-subject","primaryEmail":"Someone@example.test"}]
                """));
            assertEquals(LogtoAccountRouter.Lookup.complete(Set.of("old-subject")),directory.lookup(contact));
            assertEquals(LogtoAccountRouter.GoogleLinkStatus.UNKNOWN,directory.googleLinkStatus(contact,"old-subject","google-fixture-id"));
            result.set(new Result(200,"1","""
                [{"id":"old-subject","primaryEmail":"Someone@example.test","identities":{}}]
                """));
            assertEquals(LogtoAccountRouter.GoogleLinkStatus.EMPTY,directory.googleLinkStatus(contact,"old-subject","google-fixture-id"));
            assertEquals(LogtoAccountRouter.GoogleLinkStatus.CONFLICT,directory.googleLinkStatus(contact,"different-owner","google-fixture-id"));
            result.set(new Result(200,"1","""
                [{"id":"old-subject","primaryEmail":"Someone@example.test","identities":{"google":{"userId":"google-fixture-id"}}}]
                """));
            assertEquals(LogtoAccountRouter.GoogleLinkStatus.LINKED,directory.googleLinkStatus(contact,"old-subject","google-fixture-id"));
            assertEquals(LogtoAccountRouter.GoogleLinkStatus.CONFLICT,directory.googleLinkStatus(contact,"old-subject","changed-google"));
            result.set(new Result(200,"1","""
                [{"id":"old-subject","primaryEmail":"Someone@example.test","identities":{"Google":{"userId":"google-fixture-id"}}}]
                """));
            assertEquals(LogtoAccountRouter.GoogleLinkStatus.CONFLICT,directory.googleLinkStatus(contact,"old-subject","google-fixture-id"));
            assertEquals(LogtoAccountRouter.Lookup.unknown(),directory.google("google-fixture-id"));
            result.set(new Result(200,"1","""
                [{"id":"old-social-subject","primaryEmail":null,"identities":{"google":{"userId":"google-fixture-id"}}}]
                """));
            assertEquals(LogtoAccountRouter.Lookup.complete(Set.of("old-social-subject")),directory.google("google-fixture-id"));
            result.set(new Result(200,"2","[]"));
            assertEquals(LogtoAccountRouter.Lookup.unknown(),directory.lookup(contact));
            assertEquals(LogtoAccountRouter.GoogleLinkStatus.UNKNOWN,directory.googleLinkStatus(contact,"old-subject","google-fixture-id"));
            result.set(new Result(200,null,"[]"));
            assertEquals(LogtoAccountRouter.Lookup.unknown(),directory.lookup(contact));
            result.set(new Result(403,null,"{}"));
            assertEquals(LogtoAccountRouter.Lookup.unknown(),directory.lookup(contact));
            result.set(new Result(429,null,"{}"));
            assertEquals(LogtoAccountRouter.Lookup.unknown(),directory.lookup(contact));
            int limitedReads=reads.get();
            assertEquals(LogtoAccountRouter.Lookup.unknown(),directory.lookup(contact));
            assertEquals(limitedReads,reads.get());
        } finally {
            server.stop(0);
        }
    }

    private record Result(int status,String total,String body) {}

    private static void reply(HttpExchange request,Result result)throws IOException {
        if(result.total()!=null)request.getResponseHeaders().add("Total-Number",result.total());
        var body=result.body().getBytes(StandardCharsets.UTF_8);
        request.sendResponseHeaders(result.status(),body.length);
        try(var response=request.getResponseBody()){response.write(body);}
    }
}
