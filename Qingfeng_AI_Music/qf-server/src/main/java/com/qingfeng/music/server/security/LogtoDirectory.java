package com.qingfeng.music.server.security;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Read-only Management API lookups. An incomplete response is never an empty directory result. */
public final class LogtoDirectory implements LogtoAccountRouter.Directory {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private static final int PAGE_SIZE = 20;
    private final URI endpoint;
    private final String resource;
    private final String credentials;
    private final ObjectMapper json = new ObjectMapper();
    private String token;
    private Instant refreshAt = Instant.EPOCH;
    private Instant unavailableUntil = Instant.EPOCH;

    public static LogtoAccountRouter.Directory configured(String issuer, String clientId, String secret, boolean cloud) {
        URI issuerUri=URI.create(issuer);
        if(!"/oidc".equals(issuerUri.getRawPath())||issuerUri.getRawQuery()!=null||issuerUri.getRawFragment()!=null
            ||issuerUri.getRawUserInfo()!=null)throw new IllegalStateException("Invalid Logto Management issuer");
        URI base=issuerUri.resolve("/");
        // Cloud Management uses the tenant domain even when the user-facing issuer is custom.
        if(cloud && "https://auth.cheerfulmusic.com/".equals(base.toString())) {
            base=URI.create("https://hslzwz.logto.app/");
        }
        String host = base.getHost();
        boolean localTest=!cloud&&"http".equals(base.getScheme())&&("localhost".equals(host)||"127.0.0.1".equals(host))&&base.getPort()==3001;
        if ((!localTest&&(!"https".equals(base.getScheme())||base.getPort()!=-1)) || host == null
            || clientId.isBlank() || secret.isBlank()
            || (cloud && !host.matches("[a-z0-9-]+\\.logto\\.app"))) {
            throw new IllegalStateException("Invalid Logto Management API configuration");
        }
        return new LogtoDirectory(base, cloud ? "https://"+host+"/api" : "https://default.logto.app/api", clientId, secret);
    }

    LogtoDirectory(URI endpoint, String resource, String clientId, String secret) {
        this.endpoint = endpoint;
        this.resource = resource;
        this.credentials = Base64.getEncoder().encodeToString((clientId+":"+secret).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public LogtoAccountRouter.Lookup lookup(LogtoAccountRouter.Locator key) {
        String field = key.channel().equals("phone") ? "primaryPhone" : "primaryEmail";
        String value = key.channel().equals("phone") ? key.value().substring(1) : key.value();
        return users("search."+field+"="+encode(value)+"&mode."+field+"=exact&isCaseSensitive=false",row->{
            var contact=row.path(field);
            return contact.isString()&&LogtoAccountRouter.Locator.of(key.channel(),contact.asText()).equals(key);
        });
    }

    @Override public LogtoAccountRouter.Lookup google(String subject) {
        return users("identityType=social&identityProvider=google&identityId="+encode(subject),
            row->{
                var id=row.path("identities").path("google").path("userId");
                return id.isString()&&subject.equals(id.asText());
            });
    }

    private LogtoAccountRouter.Lookup users(String filter,Predicate<JsonNode> matchesIdentity) {
        try {
            URI uri = endpoint.resolve("/api/users?page=1&page_size="+PAGE_SIZE+"&"+filter);
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3))
                .header("Authorization","Bearer "+accessToken()).header("Accept","application/json").GET().build();
            var response = HTTP.send(request,HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                if (response.statusCode() == 401) invalidate();
                if (response.statusCode() == 429 || response.statusCode() >= 500) pause();
                return LogtoAccountRouter.Lookup.unknown();
            }
            int total = response.headers().firstValue("Total-Number").filter(count -> count.matches("[0-9]{1,9}"))
                .map(Integer::parseInt).orElse(-1);
            JsonNode rows = json.readTree(response.body());
            if (total < 0 || total > PAGE_SIZE || rows == null || !rows.isArray() || rows.size() != total)
                return LogtoAccountRouter.Lookup.unknown();
            var matches = new HashSet<String>();
            for (var row : rows) {
                String id = row.path("id").asText("");
                if (!row.isObject() || !row.path("id").isString() || id.isBlank() || id.length() > 128
                    || !matchesIdentity.test(row)
                    || !matches.add(id)) return LogtoAccountRouter.Lookup.unknown();
            }
            return LogtoAccountRouter.Lookup.complete(matches);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return LogtoAccountRouter.Lookup.unknown();
        } catch (IOException | RuntimeException error) {
            return LogtoAccountRouter.Lookup.unknown();
        }
    }

    private synchronized String accessToken() throws IOException, InterruptedException {
        var now = Instant.now();
        if(now.isBefore(unavailableUntil))throw new IOException("Identity lookup temporarily unavailable");
        if(token != null && now.isBefore(refreshAt))return token;
        String form = "grant_type=client_credentials&scope=all&resource="+encode(resource);
        var request = HttpRequest.newBuilder(endpoint.resolve("/oidc/token")).timeout(Duration.ofSeconds(3))
            .header("Authorization","Basic "+credentials).header("Content-Type","application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        try {
            var response = HTTP.send(request,HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) throw new IOException("Identity lookup could not obtain a token");
            var payload = json.readTree(response.body());
            var value = payload.path("access_token");
            long lifetime = payload.path("expires_in").asLong(0);
            if (!value.isString() || value.asText().isBlank() || lifetime < 1
                || !"Bearer".equalsIgnoreCase(payload.path("token_type").asText("")))
                throw new IOException("Incomplete identity lookup token response");
            token = value.asText();
            refreshAt = Instant.now().plusSeconds(Math.max(1,Math.min(3600,lifetime) - 15));
            return token;
        } catch(IOException | RuntimeException error) {
            pause();
            throw error;
        }
    }

    private synchronized void pause() { unavailableUntil = Instant.now().plusSeconds(5); }
    private synchronized void invalidate() { token = null; }
    private static String encode(String value) { return URLEncoder.encode(value,StandardCharsets.UTF_8); }
}
