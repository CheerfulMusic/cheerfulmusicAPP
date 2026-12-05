package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Server-side Airwallex Payment Intents for WeChat Pay in a mobile browser. */
final class AirwallexWeChatH5Gateway {
    private static final String INTENTS_PATH = "/api/v1/pa/payment_intents";
    private static final String REFUNDS_PATH = "/api/v1/pa/refunds";
    private static final String CURRENCY = "CNY";
    private static final int REFUNDS_PAGE_SIZE = 100;
    private static final Pattern INTENT_ID = Pattern.compile("int_[A-Za-z0-9_-]{1,124}");
    private static final Pattern ATTEMPT_ID = Pattern.compile("att_[A-Za-z0-9_-]{1,124}");
    private static final Pattern REFUND_ID = Pattern.compile("rfd_[A-Za-z0-9_-]{1,124}");
    private static final Set<String> CAPTURED_ATTEMPT_STATES = Set.of("CAPTURE_REQUESTED", "SETTLED", "PAID");

    enum State { REQUIRES_PAYMENT_METHOD, REQUIRES_CUSTOMER_ACTION, PENDING, SUCCEEDED, CANCELLED }

    record Snapshot(String id, String orderId, long amountMinor, State state, String redirectUrl, String attemptId) {}
    record Refund(String id, long amountMinor) {}

    @FunctionalInterface
    interface Transport {
        JsonNode exchange(HttpMethod method, String path, Map<String, ?> body);
    }

    static final class ProviderException extends RuntimeException {
        ProviderException(String message) { super(message); }
    }

    private final boolean live;
    private final String accountId;
    private final Transport transport;

    AirwallexWeChatH5Gateway(boolean live, String clientId, String apiKey, String accountId) {
        this(live, accountId, isPresent(clientId) && isPresent(apiKey) && isPresent(accountId)
                ? new ScopedTransport(live, clientId, apiKey, accountId) : null);
    }

    AirwallexWeChatH5Gateway(boolean live, String accountId, Transport transport) {
        this.live = live;
        this.accountId = accountId;
        this.transport = transport;
    }

    boolean configured() { return transport != null && isPresent(accountId); }
    String accountId() { return accountId; }
    String environment() { return live ? "live" : "sandbox"; }

    Snapshot create(String orderId, long cnyMinor, String returnUrl) {
        validateOrder(orderId, cnyMinor);
        URI uri = parseUri(returnUrl);
        if (!secureWebUri(uri)) {
            throw new ProviderException("Invalid Airwallex return URL");
        }
        JsonNode object = exchange(HttpMethod.POST, INTENTS_PATH + "/create", Map.of(
                "request_id", orderId,
                "amount", BigDecimal.valueOf(cnyMinor, 2),
                "currency", CURRENCY,
                "merchant_order_id", orderId,
                "return_url", returnUrl));
        return snapshot(object, null, orderId, cnyMinor, false);
    }

    Snapshot confirm(String intentId, String orderId, long cnyMinor) {
        validateOrder(orderId, cnyMinor);
        JsonNode object = exchange(HttpMethod.POST, intentPath(intentId) + "/confirm", Map.of(
                "request_id", requestId("confirm", orderId),
                "payment_method", Map.of("type", "wechatpay", "wechatpay", Map.of("flow", "mobile_web"))));
        return snapshot(object, intentId, orderId, cnyMinor, true);
    }

    Snapshot retrieve(String intentId, String orderId, long cnyMinor) {
        validateOrder(orderId, cnyMinor);
        JsonNode object = exchange(HttpMethod.GET, intentPath(intentId), null);
        return snapshot(object, intentId, orderId, cnyMinor, false);
    }

    Snapshot cancel(String intentId, String orderId, long cnyMinor) {
        validateOrder(orderId, cnyMinor);
        JsonNode object = exchange(HttpMethod.POST, intentPath(intentId) + "/cancel", Map.of(
                "request_id", requestId("cancel", orderId)));
        return snapshot(object, intentId, orderId, cnyMinor, false);
    }

    List<Refund> refunds(Snapshot paid) {
        if (paid == null || paid.state() != State.SUCCEEDED || !matches(ATTEMPT_ID, paid.attemptId())
                || !matches(INTENT_ID, paid.id())) {
            throw new ProviderException("Missing Airwallex payment proof");
        }
        validateOrder(paid.orderId(), paid.amountMinor());
        List<Refund> settled = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        long remaining = paid.amountMinor();

        for (int page = 0; page < 20; page++) {
            String path = REFUNDS_PATH + "?payment_intent_id=" + paid.id()
                    + "&payment_attempt_id=" + paid.attemptId() + "&page_num=" + page + "&page_size=" + REFUNDS_PAGE_SIZE;
            JsonNode body = exchange(HttpMethod.GET, path, null);
            JsonNode items = body.path("items");
            JsonNode hasMore = body.path("has_more");
            if (!hasMore.isBoolean() || !items.isArray() || items.size() > REFUNDS_PAGE_SIZE
                    || (hasMore.asBoolean() && items.isEmpty())) {
                throw invalidResponse();
            }
            for (JsonNode refund : items) {
                verifyAccount(refund);
                String id = field(refund, "id");
                if (!matches(REFUND_ID, id) || !seen.add(id)
                        || !paid.id().equals(field(refund, "payment_intent_id"))
                        || !paid.attemptId().equals(field(refund, "payment_attempt_id"))
                        || !CURRENCY.equals(field(refund, "currency"))) {
                    throw invalidResponse();
                }
                switch (field(refund, "status")) {
                    case "SETTLED" -> {
                        long amount = amountMinor(refund, "amount");
                        if (amount <= 0 || amount > remaining) {
                            throw invalidResponse();
                        }
                        remaining -= amount;
                        settled.add(new Refund(id, amount));
                    }
                    case "RECEIVED", "ACCEPTED", "FAILED" -> { }
                    default -> throw invalidResponse();
                }
            }
            if (!hasMore.asBoolean()) {
                return List.copyOf(settled);
            }
        }
        throw new ProviderException("Incomplete Airwallex refund history");
    }

    static boolean trustedRedirect(String url) {
        URI uri = parseUri(url);
        return secureWebUri(uri)
                && "wx.tenpay.com".equalsIgnoreCase(uri.getHost())
                && "/cgi-bin/mmpayweb-bin/checkmweb".equals(uri.getRawPath())
                && isPresent(uri.getRawQuery());
    }

    private Snapshot snapshot(JsonNode object, String expectedId, String orderId, long amount, boolean requireRedirect) {
        String id = field(object, "id");
        if (!matches(INTENT_ID, id) || (expectedId != null && !expectedId.equals(id))
                || !orderId.equals(field(object, "merchant_order_id"))
                || !CURRENCY.equals(field(object, "currency"))
                || amountMinor(object, "amount") != amount) {
            throw invalidResponse();
        }
        verifyAccount(object);
        State state = switch (field(object, "status")) {
            case "REQUIRES_PAYMENT_METHOD" -> State.REQUIRES_PAYMENT_METHOD;
            case "REQUIRES_CUSTOMER_ACTION" -> State.REQUIRES_CUSTOMER_ACTION;
            case "PENDING", "PENDING_REVIEW", "REQUIRES_CAPTURE" -> State.PENDING;
            case "SUCCEEDED" -> State.SUCCEEDED;
            case "CANCELLED" -> State.CANCELLED;
            default -> throw invalidResponse();
        };
        String redirect = state == State.REQUIRES_CUSTOMER_ACTION ? redirect(object, requireRedirect) : null;
        String attemptId = state == State.SUCCEEDED ? capturedAttempt(object, id, orderId, amount) : null;
        return new Snapshot(id, orderId, amount, state, redirect, attemptId);
    }

    private void verifyAccount(JsonNode object) {
        // The access token is issued in this merchant's account scope. If the API also
        // reports an account identifier, it must agree with that scope.
        for (String name : List.of("connected_account_id", "account_id")) {
            JsonNode value = object.path(name);
            if (!value.isMissingNode() && !value.isNull() && !accountId.equals(field(object, name))) {
                throw invalidResponse();
            }
        }
    }

    private static String redirect(JsonNode object, boolean required) {
        JsonNode action = object.path("next_action");
        if (!required && (action.isMissingNode() || action.isNull())) {
            return null;
        }
        String url = field(action, "url");
        if (!"redirect".equals(field(action, "type")) || !"GET".equals(field(action, "method")) || !trustedRedirect(url)) {
            throw invalidResponse();
        }
        return url;
    }

    private static String capturedAttempt(JsonNode object, String id, String orderId, long amount) {
        JsonNode attempt = object.path("latest_payment_attempt");
        JsonNode method = attempt.path("payment_method");
        JsonNode attemptOrder = attempt.path("merchant_order_id");
        String attemptId = field(attempt, "id");
        if (!matches(ATTEMPT_ID, attemptId) || !id.equals(field(attempt, "payment_intent_id"))
                || (!attemptOrder.isMissingNode() && !attemptOrder.isNull() && !orderId.equals(field(attempt, "merchant_order_id")))
                || !CURRENCY.equals(field(attempt, "currency"))
                || amountMinor(object, "captured_amount") != amount || amountMinor(attempt, "captured_amount") != amount
                || !CAPTURED_ATTEMPT_STATES.contains(field(attempt, "status"))
                || !"wechatpay".equals(field(method, "type"))
                || !"mobile_web".equals(field(method.path("wechatpay"), "flow"))) {
            throw new ProviderException("Missing Airwallex WeChat H5 capture proof");
        }
        return attemptId;
    }

    private static void validateOrder(String orderId, long amount) {
        if (orderId == null || amount <= 0) {
            throw new ProviderException("Invalid Airwallex merchant order");
        }
        try {
            UUID id = UUID.fromString(orderId);
            if (!id.toString().equals(orderId) || id.version() != 4 || id.variant() != 2) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException invalid) {
            throw new ProviderException("Invalid Airwallex merchant order");
        }
    }

    private static String requestId(String operation, String orderId) {
        // Different operations share the order UUID's entropy and have separate retry keys.
        UUID hash = UUID.nameUUIDFromBytes((operation + ":" + orderId).getBytes(StandardCharsets.US_ASCII));
        long versionFour = (hash.getMostSignificantBits() & ~0xf000L) | 0x4000L;
        return new UUID(versionFour, hash.getLeastSignificantBits()).toString();
    }

    private static String intentPath(String id) {
        if (!matches(INTENT_ID, id)) {
            throw new ProviderException("Invalid Airwallex intent identifier");
        }
        return INTENTS_PATH + "/" + id;
    }

    private JsonNode exchange(HttpMethod method, String path, Map<String, ?> body) {
        if (!configured()) {
            throw new ProviderException("Airwallex WeChat H5 is not configured");
        }
        JsonNode result = transport.exchange(method, path, body);
        if (result == null || !result.isObject()) {
            throw invalidResponse();
        }
        return result;
    }

    private static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    private static String field(JsonNode object, String name) {
        JsonNode value = object.path(name);
        return value.isString() ? value.asString() : "";
    }

    private static long amountMinor(JsonNode object, String name) {
        JsonNode value = object.path(name);
        if (!value.isNumber()) {
            throw invalidResponse();
        }
        try {
            return value.decimalValue().movePointRight(2).longValueExact();
        } catch (ArithmeticException invalid) {
            throw invalidResponse();
        }
    }

    private static URI parseUri(String value) {
        if (!isPresent(value)) {
            return null;
        }
        try {
            return URI.create(value);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean secureWebUri(URI uri) {
        return uri != null && "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }

    private static ProviderException invalidResponse() {
        return new ProviderException("Unexpected Airwallex response");
    }

    static final class ScopedTransport implements Transport {
        private static final JsonMapper JSON = JsonMapper.builder()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .build();
        private static final DateTimeFormatter COMPACT_OFFSET = new DateTimeFormatterBuilder()
                .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .appendOffset("+HHMM", "Z")
                .toFormatter();
        private final RestClient http;
        private final String clientId;
        private final String apiKey;
        private final String accountId;
        private AccessToken cached;

        ScopedTransport(boolean live, String clientId, String apiKey, String accountId) {
            this(requestBuilder(live), clientId, apiKey, accountId);
        }

        ScopedTransport(RestClient.Builder builder, String clientId, String apiKey, String accountId) {
            this.http = builder
                    .defaultStatusHandler(status -> status.is3xxRedirection(), (request, response) -> {
                        throw new ProviderException("Unexpected Airwallex HTTP redirect");
                    })
                    .build();
            this.clientId = clientId;
            this.apiKey = apiKey;
            this.accountId = accountId;
        }

        private static RestClient.Builder requestBuilder(boolean live) {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
            requests.setReadTimeout(Duration.ofSeconds(10));
            return RestClient.builder()
                    .baseUrl(live ? "https://api.airwallex.com" : "https://api.sandbox.airwallex.com")
                    .requestFactory(requests);
        }

        @Override
        public JsonNode exchange(HttpMethod method, String path, Map<String, ?> body) {
            AccessToken token = null;
            try {
                token = accessToken();
                String bearer = token.value();
                RestClient.RequestBodySpec request = http.method(method).uri(path)
                        .headers(headers -> headers.setBearerAuth(bearer))
                        .accept(MediaType.APPLICATION_JSON);
                if (body != null) {
                    request.contentType(MediaType.APPLICATION_JSON).body(body);
                }
                return readBody(request.retrieve());
            } catch (RestClientResponseException failure) {
                int status = failure.getStatusCode().value();
                if (status == 401) {
                    forget(token);
                }
                throw new ProviderException("Airwallex request failed (HTTP " + status + ")");
            } catch (RestClientException | JacksonException | IllegalArgumentException failure) {
                // Keep upstream bodies, headers, URLs and credentials out of application errors.
                throw new ProviderException("Airwallex request failed");
            }
        }

        private synchronized AccessToken accessToken() {
            if (cached != null && cached.expiresAt().isAfter(Instant.now().plusSeconds(30))) {
                return cached;
            }
            JsonNode response = readBody(http.post().uri("/api/v1/authentication/login")
                    .header("x-client-id", clientId)
                    .header("x-api-key", apiKey)
                    .header("x-login-as", accountId)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve());
            String bearer = field(response, "token");
            Instant expiresAt = parseExpiry(field(response, "expires_at"));
            if (bearer.isBlank() || !expiresAt.isAfter(Instant.now())) {
                throw new ProviderException("Invalid Airwallex access token");
            }
            cached = new AccessToken(bearer, expiresAt);
            return cached;
        }

        private synchronized void forget(AccessToken rejected) {
            if (cached == rejected) {
                cached = null;
            }
        }

        private static Instant parseExpiry(String value) {
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (DateTimeParseException standardOffsetMissing) {
                try {
                    return OffsetDateTime.parse(value, COMPACT_OFFSET).toInstant();
                } catch (DateTimeParseException invalid) {
                    throw new ProviderException("Invalid Airwallex access token expiry");
                }
            }
        }

        private static JsonNode readBody(RestClient.ResponseSpec response) {
            String body = response.body(String.class);
            if (body == null) {
                throw invalidResponse();
            }
            return JSON.readTree(body);
        }

        private record AccessToken(String value, Instant expiresAt) {}
    }
}
