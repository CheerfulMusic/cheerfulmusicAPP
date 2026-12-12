package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.net.Webhook;

/** Stripe hosted Checkout adapter. Browser redirects are never treated as proof of payment. */
@Component
@Profile({"mysql", "test"})
public final class StripeCheckoutGateway {
    private static final String STRIPE_API_VERSION = "2025-03-31.basil";
    private static final String DEFAULT_SUCCESS_URL="https://cheerfulmusic.com/recharge?checkout_session_id={CHECKOUT_SESSION_ID}";
    private static final String DEFAULT_CANCEL_URL="https://cheerfulmusic.com/recharge?checkout_cancelled=1";
    private static final Pattern RESOURCE_ID = Pattern.compile("[A-Za-z0-9_]{1,128}");
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final HttpClient http;
    private final LocalTransport localTransport;
    private volatile boolean accountVerified;
    private volatile String verifiedCountry = "";
    private volatile boolean verifiedChargesEnabled;
    private volatile long purchaseCheckedAt;
    private final java.util.function.LongSupplier monotonicClock = System::nanoTime;
    @Value("${qingfeng.stripe.environment:sandbox}") private String environment;
    @Value("${qingfeng.stripe.account-id:}") private String accountId;
    @Value("${qingfeng.stripe.api-key:}") private String apiKey;
    @Value("${qingfeng.stripe.webhook-secret:}") private String webhookSecret;
    @Value("${qingfeng.stripe.success-url:}") private String successUrl;
    @Value("${qingfeng.stripe.cancel-url:}") private String cancelUrl;
    @Value("${qingfeng.stripe.business-country:GB}") private String businessCountry;

    @org.springframework.beans.factory.annotation.Autowired
    public StripeCheckoutGateway(ObjectMapper json) { this(json, HTTP); }
    StripeCheckoutGateway(ObjectMapper json, HttpClient http) {
        this.json = json;
        this.http = java.util.Objects.requireNonNull(http);
        this.localTransport = null;
    }
    StripeCheckoutGateway(ObjectMapper json, LocalTransport localTransport, String accountId, String webhookSecret) {
        this.json = json;
        this.http = null;
        this.localTransport = java.util.Objects.requireNonNull(localTransport);
        this.environment = "sandbox";
        this.accountId = accountId;
        this.webhookSecret = webhookSecret;
        this.apiKey = "sk_test_local_release_fixture";
        this.successUrl = "";
        this.cancelUrl = "";
        this.businessCountry = "GB";
    }

    @FunctionalInterface
    interface LocalTransport {
        JsonNode send(String method, String path, Map<String, String> fields);
    }

    boolean acceptsLocalCallbacks() { return localTransport != null && configured() && !isLive(); }

    public boolean configured() {
        boolean sandbox = "sandbox".equalsIgnoreCase(environment)
            && (apiKey.startsWith("sk_test_") || apiKey.startsWith("rk_test_"));
        boolean live = "live".equalsIgnoreCase(environment)
            && (apiKey.startsWith("sk_live_") || apiKey.startsWith("rk_live_"));
        return (sandbox || live) && accountId.matches("acct_[A-Za-z0-9]{8,64}")
            && webhookSecret.startsWith("whsec_") && validReturnUrl(returnUrl(true), true)
            && validReturnUrl(returnUrl(false), false);
    }

    public boolean isLive() { return "live".equalsIgnoreCase(environment); }
    public String provider() { return isLive() ? "STRIPE_LIVE" : "STRIPE_SANDBOX"; }
    public String merchantId() { return accountId; }
    public String environment() { return environment.toLowerCase(java.util.Locale.ROOT); }

    /** Bind the configured merchant id to the account authenticated by the API secret. */
    public void verifyAccount() {
        requireConfigured();
        if (accountVerified) return;
        synchronized (this) {
            if (accountVerified) return;
            refreshAccount();
        }
    }

    private void refreshAccount() {
        JsonNode account=send("GET","/account",null,null);
        if (!accountId.equals(account.path("id").asString())) {
            accountVerified=false;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Payment merchant identity mismatch");
        }
        verifiedCountry=account.path("country").asString("").trim().toUpperCase(java.util.Locale.ROOT);
        verifiedChargesEnabled=account.path("charges_enabled").asBoolean(false);
        purchaseCheckedAt=monotonicClock.getAsLong();
        accountVerified=true;
    }

    private synchronized void refreshPurchaseCapabilityIfExpired() {
        if (monotonicClock.getAsLong()-purchaseCheckedAt >= Duration.ofSeconds(60).toNanos()) refreshAccount();
    }

    public JsonNode createSession(String orderId, String title, BigDecimal amount, String currency) {
        return createSession(orderId,title,amount,currency,"card");
    }

    public JsonNode createSession(String orderId, String title, BigDecimal amount, String currency, String checkoutMethod) {
        return createPackSession(orderId,title,amount,currency,checkoutMethod,null,0);
    }

    JsonNode createPackSession(String orderId,String title,BigDecimal amount,String currency,String checkoutMethod,
                              String period,long deadline) {
        requireConfigured();
        Map<String,String> fields=sessionFields(orderId,title,amount,currency,checkoutMethod);
        if (period != null) {
            fields.put("expires_at", Long.toString(deadline));
            fields.put("metadata[member_pack_period]",period);
            fields.put("payment_intent_data[metadata][member_pack_period]",period);
        }
        fields.put("success_url",returnUrl(true));
        fields.put("cancel_url",returnUrl(false));
        verifyNewPurchase(checkoutMethod,currency);
        return post("/checkout/sessions", fields, "checkout-session:" + orderId);
    }

    JsonNode membershipPrice(String price) {
        verifyNewPurchase("card", "USD");
        return get("/prices/" + safeId(price), null);
    }

    JsonNode membershipCheckout(String attempt, String price, long expiresAt) {
        return membershipCheckout(attempt,price,expiresAt,"card");
    }

    boolean paypalSubscriptionsSupported() {
        verifyAccount();
        if (isLive()) refreshPurchaseCapabilityIfExpired();
        return java.util.Set.of("AT","BE","BG","CH","CY","CZ","DE","DK","EE","ES","FI","FR","GB","GR",
            "HR","IE","IT","LI","LT","LU","LV","MT","NL","NO","PL","PT","RO","SE","SI","SK").contains(verifiedCountry);
    }

    JsonNode membershipCheckout(String attempt, String price, long expiresAt, String method) {
        if (!java.util.Set.of("card","apple_pay","paypal").contains(method)) throw new IllegalArgumentException("Unsupported membership method");
        verifyNewPurchase("card", "USD");
        if ("paypal".equals(method) && !paypalSubscriptionsSupported())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"PayPal subscriptions are unavailable for this merchant");
        String page = URI.create(returnUrl(true).replace("{CHECKOUT_SESSION_ID}", "session"))
                .resolve("/recharge").toString();
        var fields=new LinkedHashMap<String,String>(Map.ofEntries(
                Map.entry("mode", "subscription"), Map.entry("payment_method_types[0]", "paypal".equals(method)?"paypal":"card"),
                Map.entry("line_items[0][price]", price), Map.entry("line_items[0][quantity]", "1"),
                Map.entry("client_reference_id", attempt), Map.entry("expires_at", Long.toString(expiresAt)),
                Map.entry("metadata[qf_membership]", attempt),
                Map.entry("subscription_data[metadata][qf_membership]", attempt),
                Map.entry("success_url", page + "?membership=return"),
                Map.entry("cancel_url", page + "?membership=cancel")));
        // Preserve the old card request byte-for-byte for attempts whose response may have been lost.
        if (!"card".equals(method)) fields.put("metadata[qf_payment_method]",method);
        return post("/checkout/sessions",fields,"membership-checkout:" + attempt);
    }

    Map<String,String> membershipRequest(String attempt,String price,long expiresAt,String method) {
        String page=URI.create(returnUrl(true).replace("{CHECKOUT_SESSION_ID}","session")).resolve("/recharge").toString();
        var fields=new LinkedHashMap<String,String>();
        fields.put("mode","subscription");fields.put("payment_method_types[0]","card");
        fields.put("line_items[0][price]",price);fields.put("line_items[0][quantity]","1");
        fields.put("client_reference_id",attempt);fields.put("expires_at",Long.toString(expiresAt));
        fields.put("metadata[qf_membership]",attempt);fields.put("subscription_data[metadata][qf_membership]",attempt);
        fields.put("success_url",page+"?membership=return");fields.put("cancel_url",page+"?membership=cancel");
        if(!"card".equals(method))fields.put("metadata[qf_payment_method]",method);
        fields.put("automatic_tax[enabled]","true");fields.put("adaptive_pricing[enabled]","false");
        fields.put("billing_address_collection","required");fields.put("metadata[qf_tax_policy]",MembershipPricing.POLICY);
        fields.put("subscription_data[metadata][qf_tax_policy]",MembershipPricing.POLICY);
        return fields;
    }

    Map<String,String> packRequest(String id,String title,BigDecimal amount,String currency,String method,String period,long deadline) {
        var fields=sessionFields(id,title,amount,currency,method);
        fields.put("expires_at",Long.toString(deadline));fields.put("metadata[member_pack_period]",period);
        fields.put("payment_intent_data[metadata][member_pack_period]",period);
        fields.put("success_url",returnUrl(true));fields.put("cancel_url",returnUrl(false));
        fields.put("adaptive_pricing[enabled]","false");fields.put("line_items[0][price_data][tax_behavior]","inclusive");
        fields.put("metadata[qf_tax_policy]",MembershipPricing.POLICY);
        return fields;
    }

    JsonNode frozenCheckout(String kind,String reference,Map<String,String> fields) {
        boolean membership=StripeCheckoutRequests.MEMBERSHIP.equals(kind);
        if(!(membership||StripeCheckoutRequests.PACK.equals(kind)) || fields==null
            || !reference.equals(fields.get("client_reference_id"))
            || !(membership?"subscription":"payment").equals(fields.get("mode")))
            throw new IllegalArgumentException("Invalid frozen checkout identity");
        verifyNewPurchase(fields.get("payment_method_types[0]"),membership?"USD":fields.get("line_items[0][price_data][currency]").toUpperCase(java.util.Locale.ROOT));
        return post("/checkout/sessions",fields,(membership?"membership-checkout:":"checkout-session:")+reference);
    }

    JsonNode subscription(String id) {
        verifyAccount();
        return get("/subscriptions/" + safeId(id), null);
    }

    JsonNode setRenewal(String id, boolean enabled, long revision) {
        verifyAccount();
        return post("/subscriptions/" + safeId(id), Map.of("cancel_at_period_end", Boolean.toString(!enabled)),
            "membership-renewal:" + id + ":" + enabled + ":" + revision);
    }

    JsonNode finishRefundedCancellation(String id) {
        verifyAccount();
        String path="/subscriptions/"+safeId(id);
        if(localTransport!=null)return localTransport.send("DELETE",path,Map.of("invoice_now","false","prorate","false"));
        return send("DELETE",path,"invoice_now=false&prorate=false",null);
    }

    JsonNode previewMembershipUpgrade(String subscription, String item, String price, long start, String request) {
        verifyNewPurchase("card", "USD");
        return post("/invoices/create_preview", Map.of(
            "subscription", safeId(subscription), "subscription_details[items][0][id]", safeId(item),
            "subscription_details[items][0][price]", safeId(price),
            "subscription_details[proration_date]", Long.toString(start),
            "subscription_details[proration_behavior]", "always_invoice"), "membership-upgrade-preview:" + request);
    }

    JsonNode upgradeMembership(String subscription, String item, String price, long start, String request) {
        verifyNewPurchase("card", "USD");
        return post("/subscriptions/" + safeId(subscription), Map.of(
            "items[0][id]", safeId(item), "items[0][price]", safeId(price), "proration_date", Long.toString(start),
            "billing_cycle_anchor", "unchanged", "proration_behavior", "always_invoice",
            "payment_behavior", "pending_if_incomplete"), "membership-upgrade:" + request);
    }

    JsonNode membershipInvoices(String subscription, String after) {
        verifyAccount();
        return get("/invoices", "limit=10&status=paid&subscription=" + safeId(subscription)
                + (after == null ? "" : "&starting_after=" + safeId(after)));
    }
    JsonNode membershipOpenInvoices(String subscription,String after) {
        verifyAccount();
        return get("/invoices","limit=10&status=open&subscription="+safeId(subscription)+(after==null?"":"&starting_after="+safeId(after)));
    }

    JsonNode membershipUpgradeInvoices(String subscription,long since,String after) {
        verifyAccount();
        return get("/invoices","limit=100&subscription="+safeId(subscription)+"&created%5Bgte%5D="+since
            +(after==null?"":"&starting_after="+safeId(after)));
    }
    JsonNode voidMembershipInvoice(String invoice) {
        verifyAccount();
        return post("/invoices/"+safeId(invoice)+"/void",Map.of(),"membership-upgrade-void:"+invoice);
    }

    JsonNode paidMembershipPayments(String id) {
        verifyAccount();
        return get("/invoice_payments", "invoice=" + safeId(id) + "&status=paid&limit=2");
    }

    JsonNode paidInvoicesForIntent(String intent) {
        verifyAccount();
        return get("/invoice_payments", "payment%5Btype%5D=payment_intent&payment%5Bpayment_intent%5D="
                + safeId(intent) + "&status=paid&limit=2");
    }

    JsonNode membershipInvoice(String id) {
        verifyAccount();
        return get("/invoices/" + safeId(id), "expand%5B%5D=payments");
    }

    JsonNode createDistributionWeChatQr(String reference, long amountMinor, String currency) {
        verifyNewPurchase("wechat_pay", currency);
        return post("/payment_intents", Map.of(
                "amount", Long.toString(amountMinor), "currency", currency.toLowerCase(java.util.Locale.ROOT),
                "payment_method_types[0]", "wechat_pay", "payment_method_data[type]", "wechat_pay",
                "payment_method_options[wechat_pay][client]", "web", "confirm", "true",
                "metadata[distribution_wechat_qr]", reference), "distribution-wechat-qr:" + reference);
    }

    JsonNode cancelWeChatQr(String id) {
        verifyAccount();
        return post("/payment_intents/" + safeId(id) + "/cancel", Map.of(), "distribution-qr-cancel:" + id);
    }

    JsonNode createRechargeWeChatQr(String reference,Map<String,String> snapshot) {
        verifyNewPurchase("wechat_pay", snapshot.get("currency").toUpperCase(java.util.Locale.ROOT));
        var fields=new LinkedHashMap<>(snapshot);
        // These two fields identify the durable local request and its display deadline, not Stripe parameters.
        if(!reference.equals(fields.remove("client_reference_id")))throw new IllegalStateException("Wallet snapshot identity mismatch");
        fields.remove("qr_deadline");
        return post("/payment_intents",fields,"recharge-wechat-qr:"+reference);
    }

    JsonNode createDistributionSession(String orderId, long amountMinor, String currency) {
        return createDistributionAttempt(orderId, DistributionPayments.REFERENCE_PREFIX + orderId,
                amountMinor, currency, "wechat_pay");
    }

    JsonNode createDistributionAttempt(String orderId, String reference, long amountMinor, String currency, String method) {
        verifyNewPurchase(method, currency);
        var fields = sessionFields(reference, "Music release distribution", BigDecimal.valueOf(amountMinor, 2), currency, method);
        String origin = URI.create(returnUrl(true).replace("{CHECKOUT_SESSION_ID}", "session-placeholder"))
                .resolve("/").toString();
        String orderPage = origin + "distribution/orders/" + orderId + "/apply";
        fields.put("success_url", orderPage + "?checkout=return");
        fields.put("cancel_url", orderPage + "?checkout=cancel");
        return post("/checkout/sessions", fields, "checkout-session:" + reference);
    }

    /** Reject a definitely unsupported purchase before the caller reserves a local order. */
    public void verifyNewPurchase(String checkoutMethod,String currency) {
        if(!("card".equals(checkoutMethod)||"wechat_pay".equals(checkoutMethod))
            || !("USD".equals(currency)||("CNY".equals(currency)||"GBP".equals(currency))&&"wechat_pay".equals(checkoutMethod)))
            throw new IllegalArgumentException("Unsupported Stripe checkout method or currency");
        verifyAccount();
        if (isLive()) refreshPurchaseCapabilityIfExpired();
        // Receiving an existing payment/return remains possible when new charges are paused.
        if(isLive()&&!verifiedChargesEnabled)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"New payments are currently unavailable");
        if("wechat_pay".equals(checkoutMethod)) {
            if(!verifiedCountry.equals(businessCountry==null?"":businessCountry.trim().toUpperCase(java.util.Locale.ROOT))
                || !("CNY".equals(currency)&&java.util.Set.of("GB","US").contains(verifiedCountry)
                     || "GBP".equals(currency)&&"GB".equals(verifiedCountry)
                     || "USD".equals(currency)&&"US".equals(verifiedCountry)))
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"WeChat Pay account country or currency is not supported");
        }
    }

    /** Deterministic request from the immutable order snapshot, not today's price or browser input. */
    static Map<String,String> sessionFields(String orderId,String title,BigDecimal amount,String currency,String checkoutMethod) {
        if(!("card".equals(checkoutMethod)||"wechat_pay".equals(checkoutMethod))
            || !("USD".equals(currency)||("CNY".equals(currency)||"GBP".equals(currency))&&"wechat_pay".equals(checkoutMethod)))
            throw new IllegalArgumentException("Unsupported Stripe checkout method or currency");
        if(amount==null||amount.signum()<=0)throw new IllegalArgumentException("Invalid Stripe payment amount");
        long minor = amount.movePointRight(2).longValueExact();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("mode", "payment");
        fields.put("payment_method_types[0]", checkoutMethod);
        if("wechat_pay".equals(checkoutMethod))fields.put("payment_method_options[wechat_pay][client]","web");
        fields.put("line_items[0][quantity]", "1");
        fields.put("line_items[0][price_data][currency]", currency.toLowerCase(java.util.Locale.ROOT));
        fields.put("line_items[0][price_data][unit_amount]", Long.toString(minor));
        fields.put("line_items[0][price_data][product_data][name]", title);
        fields.put("client_reference_id", orderId);
        fields.put("metadata[order_id]", orderId);
        fields.put("payment_intent_data[metadata][order_id]", orderId);
        return fields;
    }

    public JsonNode expireSession(String sessionId) {
        verifyAccount();
        return post("/checkout/sessions/" + safeId(sessionId) + "/expire", Map.of(), "expire-session:" + sessionId);
    }

    public JsonNode retrieveSession(String sessionId) {
        verifyAccount();
        return get("/checkout/sessions/" + safeId(sessionId), "expand%5B%5D=payment_intent");
    }

    /** One bounded GET page. A caller must not infer absence until has_more is false. */
    public JsonNode sessionsCreatedBetween(InstantRange range,String startingAfter) {
        if(range==null||range.from()<0||range.until()<range.from()||range.until()-range.from()>86400)
            throw new IllegalArgumentException("Invalid Checkout reconciliation window");
        verifyAccount();
        String query="limit=100&created%5Bgte%5D="+range.from()+"&created%5Blte%5D="+range.until();
        if(startingAfter!=null&&!startingAfter.isBlank())query+="&starting_after="+safeId(startingAfter);
        return get("/checkout/sessions",query);
    }
    public record InstantRange(long from,long until) {}

    JsonNode financialPage(String stream,long start,long end,String cursor) {
        String filter = switch(stream) {
            case "refunds","disputes" -> "";
            case "events" -> "&types%5B%5D=refund.created&types%5B%5D=refund.updated&types%5B%5D=refund.failed"
                + "&types%5B%5D=charge.dispute.created&types%5B%5D=charge.dispute.updated&types%5B%5D=charge.dispute.closed"
                + "&types%5B%5D=charge.dispute.funds_reinstated&types%5B%5D=charge.dispute.funds_withdrawn";
            default -> throw new IllegalArgumentException("Unknown Stripe feed");
        };
        verifyAccount();
        return get("/"+stream,"limit=100&created%5Bgte%5D="+start+"&created%5Blte%5D="+end+filter
                +(cursor.isEmpty()?"":"&starting_after="+safeId(cursor)));
    }

    public JsonNode retrieveRefund(String refundId) { verifyAccount(); return get("/refunds/" + safeId(refundId), null); }
    public JsonNode retrieveDispute(String disputeId) {
        verifyAccount();
        // balance_transactions is already an array of objects, not an expandable list.
        return get("/disputes/" + safeId(disputeId), "expand%5B%5D=charge");
    }
    JsonNode retrievePaymentIntent(String id) {
        verifyAccount();
        return get("/payment_intents/" + safeId(id), "expand%5B%5D=latest_charge");
    }

    public JsonNode retrieveCharge(String chargeId) {
        verifyAccount();
        return get("/charges/" + safeId(chargeId), null);
    }
    public JsonNode retrieveBalanceTransaction(String transactionId) {
        verifyAccount();
        return get("/balance_transactions/" + safeId(transactionId), null);
    }
    /** Deliberately bounded: a caller must reject has_more=true, never treat a first page as complete. */
    public JsonNode refundsForCharge(String chargeId) {
        verifyAccount();
        return get("/refunds", "limit=100&charge=" + safeId(chargeId));
    }
    /** Includes every dispute state; only a complete single-dispute result is admitted by principal proof. */
    public JsonNode disputesForCharge(String chargeId) {
        verifyAccount();
        return get("/disputes", "limit=100&charge=" + safeId(chargeId));
    }

    /** Stripe's official SDK verifies the signature and timestamp against the exact request body. */
    public JsonNode verifyWebhook(byte[] rawBody, String signature) {
        requireConfigured();
        if (rawBody == null || rawBody.length == 0 || rawBody.length > 1_000_000 || signature == null || signature.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid webhook request");
        try {
            String payload = new String(rawBody, StandardCharsets.UTF_8);
            Event verified = Webhook.constructEvent(payload, signature, webhookSecret);
            JsonNode event = json.readTree(payload);
            String eventId = event.path("id").asString();
            String eventType = event.path("type").asString();
            boolean live = event.path("livemode").asBoolean(false);
            String eventAccount = event.path("account").asString("");
            if (verified == null || !eventId.matches("evt_[A-Za-z0-9]{8,128}")
                || eventType.isBlank() || live != isLive()
                || (!eventAccount.isBlank() && !accountId.equals(eventAccount)))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Stripe event account or mode mismatch");
            return event;
        } catch (SignatureVerificationException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid Stripe webhook signature");
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Stripe webhook payload");
        }
    }

    private JsonNode get(String path, String query) {
        requireConfigured();
        if (localTransport != null) return localTransport.send("GET", path, Map.of());
        return send("GET", path + (query == null ? "" : "?" + query), null, null);
    }

    private JsonNode post(String path, Map<String, String> fields, String idempotencyKey) {
        if (localTransport != null) return localTransport.send("POST", path, fields);
        String form = fields.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
            .collect(java.util.stream.Collectors.joining("&"));
        return send("POST", path, form, idempotencyKey);
    }

    private JsonNode send(String method, String path, String form, String idempotencyKey) {
        if (localTransport != null) return localTransport.send(method, path, Map.of());
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("https://api.stripe.com/v1" + path))
                .timeout(Duration.ofSeconds(25)).header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json").header("Stripe-Version",STRIPE_API_VERSION);
            if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey);
            if (form == null) request.GET();
            else request.header("Content-Type", "application/x-www-form-urlencoded")
                .method(method,HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8));
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new StripeRemoteException(response.statusCode());
            return json.readTree(response.body());
        } catch (StripeRemoteException e) {
            throw e;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new StripeRemoteException(0);
        } catch (java.io.IOException offline) {
            throw new StripeRemoteException(0);
        } catch (Exception e) {
            // Do not log headers, request body, provider response or exception message (may contain user data).
            throw new StripeRemoteException(-1);
        }
    }

    private void requireConfigured() {
        if (!configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "This payment method is not available");
    }

    private static String safeId(String id) {
        if (id == null || !RESOURCE_ID.matcher(id).matches()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid payment reference");
        return id;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String returnUrl(boolean success) {
        String configured=success?successUrl:cancelUrl;
        return configured==null||configured.isBlank()?(success?DEFAULT_SUCCESS_URL:DEFAULT_CANCEL_URL):configured;
    }

    private boolean validReturnUrl(String value, boolean success) {
        if (value == null || value.isBlank() || value.length() > 2048) return false;
        try {
            URI uri = URI.create(value.replace("{CHECKOUT_SESSION_ID}", "session-placeholder"));
            boolean placeholder = value.contains("{CHECKOUT_SESSION_ID}");
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) return false;
            String host=uri.getHost().toLowerCase(java.util.Locale.ROOT);
            boolean productionHost=host.equals("cheerfulmusic.com")||host.endsWith(".cheerfulmusic.com");
            boolean localSandbox="sandbox".equalsIgnoreCase(environment)
                && (host.equals("localhost")||host.equals("127.0.0.1"))
                && ("http".equalsIgnoreCase(uri.getScheme())||"https".equalsIgnoreCase(uri.getScheme()));
            return ("https".equalsIgnoreCase(uri.getScheme())&&productionHost||localSandbox)
                && (!success || placeholder) && (success || !placeholder);
        } catch (RuntimeException e) { return false; }
    }

    public static final class StripeRemoteException extends RuntimeException {
        private final int statusCode;
        StripeRemoteException(int statusCode) { super("Payment request failed"); this.statusCode = statusCode; }
        public int statusCode() { return statusCode; }
    }
}
