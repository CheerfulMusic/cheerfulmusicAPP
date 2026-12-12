package com.qingfeng.music.server.payment;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/** PayPal Orders v2 adapter. Not registered as a bean until the application flow is wired and verified. */
public final class PayPalCheckoutGateway {
    public enum Environment { SANDBOX, LIVE }
    public record Created(String orderId, String approvalUrl) {}
    public record CheckoutView(Snapshot snapshot, String approvalUrl) {}
    public record Snapshot(String orderId, String reference, String orderStatus, String payeeId,
                           String captureId, String captureStatus, BigDecimal amount, String currency) {}
    public record WebhookHeaders(String authAlgo, String certUrl, String transmissionId,
                                 String transmissionSig, String transmissionTime) {}
    public static final class CreationRejected extends RuntimeException {}
    static final class AmountLimit extends RuntimeException {}
    @org.springframework.web.bind.annotation.ResponseStatus(value=org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,reason="支付通道繁忙，请稍后再试")
    public static final class ProviderBusy extends RuntimeException {}
    static final class ProviderHttpException extends RuntimeException {
        final int status;
        private final boolean invalidOrderResource;

        ProviderHttpException(int status) {
            this(status, false);
        }

        private ProviderHttpException(int status, boolean invalidOrderResource) {
            super("PayPal HTTP failure");
            this.status = status;
            this.invalidOrderResource = invalidOrderResource;
        }

        boolean invalidOrderResource() { return invalidOrderResource; }

        static ProviderHttpException fromResponse(String method, String path, int status, String responseBody) {
            if (status == 404 && "GET".equals(method) && path.matches("/v2/checkout/orders/" + ORDER_ID)
                    && responseBody != null && responseBody.length() <= 16384) {
                try {
                    JsonNode body = ERROR_READER.readTree(responseBody);
                    if (body != null && "RESOURCE_NOT_FOUND".equals(body.path("name").asString(""))
                            && body.path("details").isArray()) {
                        for (JsonNode detail : body.path("details")) {
                            if ("INVALID_RESOURCE_ID".equals(detail.path("issue").asString(""))) {
                                return new ProviderHttpException(status, true);
                            }
                        }
                    }
                } catch (JacksonException ignored) {
                    // Keep only the HTTP status when the error envelope cannot be trusted.
                }
            }
            return new ProviderHttpException(status);
        }
    }
    interface Transport { JsonNode send(String method, String path, Map<String,String> headers, String body); }
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectReader ERROR_READER = JSON.reader().with(
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String ORDER_ID = "[A-Za-z0-9]{1,32}";
    private final Environment environment;
    private final String merchantId;
    private final String webhookId;
    private final Transport transport;
    private final boolean localPopup;

    public PayPalCheckoutGateway(Environment environment, String clientId, String secret, String merchantId, String webhookId) {
        this(environment,clientId,secret,merchantId,webhookId,false);
    }
    public PayPalCheckoutGateway(Environment environment, String clientId, String secret, String merchantId, String webhookId, boolean localPopup) {
        this(environment, merchantId, webhookId, new HttpTransport(environment,clientId,secret), localPopup);
    }
    PayPalCheckoutGateway(Environment environment, String merchantId, String webhookId, Transport transport) {
        this(environment,merchantId,webhookId,transport,false);
    }
    PayPalCheckoutGateway(Environment environment, String merchantId, String webhookId, Transport transport, boolean localPopup) {
        if(environment==null || merchantId==null || merchantId.isBlank() || webhookId==null || (!localPopup && webhookId.isBlank()) || (localPopup && environment!=Environment.LIVE)) throw new IllegalArgumentException("Missing PayPal configuration");
        this.environment=environment; this.merchantId=merchantId; this.webhookId=webhookId; this.transport=transport; this.localPopup=localPopup;
    }
    public Created create(String reference,String title,BigDecimal amount,String currency,String returnUrl,String cancelUrl) {
        requireReference(reference);
        if(title==null || title.isBlank() || amount==null || amount.signum()<=0 || amount.scale()>2 || !"USD".equals(currency)) throw new IllegalArgumentException("Invalid order");
        if (amount.compareTo(PayPalMoney.MAX_ORDER)>0) throw new AmountLimit();
        requireReturnUrl(returnUrl); requireReturnUrl(cancelUrl);
        var purchase=Map.of("reference_id",reference,"custom_id",reference,"description",title,
                "amount",Map.of("currency_code",currency,"value",amount.setScale(2).toPlainString()));
        Map<String,Object> body=localPopup ? Map.of("intent","CAPTURE","purchase_units",List.of(purchase))
            : Map.of("intent","CAPTURE","purchase_units",List.of(purchase),"payment_source",Map.of("paypal",Map.of("experience_context",Map.of("return_url",returnUrl,"cancel_url",cancelUrl,"user_action","PAY_NOW"))));
        JsonNode order;
        try{order=transport.send("POST","/v2/checkout/orders",Map.of("PayPal-Request-Id",reference,"Prefer","return=representation"),JSON.writeValueAsString(body));}
        catch(ProviderHttpException failure){if(List.of(400,401,403,404,422).contains(failure.status))throw new CreationRejected();throw failure;}
        String id=order.path("id").asString(); requireOrderId(id);
        String approval=approvalUrl(order);
        return new Created(id,approval);
    }
    private String approvalUrl(JsonNode order) {
        String approval="";
        for(JsonNode link:order.path("links")) if("payer-action".equals(link.path("rel").asString()) || "approve".equals(link.path("rel").asString())) { approval=link.path("href").asString(); break; }
        URI uri=URI.create(approval); String host=uri.getHost();
        String expected=environment==Environment.SANDBOX?"www.sandbox.paypal.com":"www.paypal.com";
        if(!"https".equalsIgnoreCase(uri.getScheme()) || !expected.equalsIgnoreCase(host) || uri.getUserInfo()!=null || (uri.getPort()!=-1 && uri.getPort()!=443)) throw new IllegalStateException("Invalid PayPal approval URL");
        return approval;
    }
    public Snapshot retrieve(String orderId) { requireOrderId(orderId); return snapshot(transport.send("GET","/v2/checkout/orders/"+orderId,Map.of(),null),orderId); }

    JsonNode membershipPlan(String id) { requireMembershipId(id,"P-"); return transport.send("GET","/v1/billing/plans/"+id,Map.of(),null); }
    JsonNode createMembership(String reference,String plan,String returnPage) {
        return createMembership(reference,plan,returnPage,false);
    }
    JsonNode createMembership(String reference,String plan,String returnPage,boolean merchantActivation) {
        return createMembership(reference,plan,returnPage,merchantActivation,null);
    }
    JsonNode createMembership(String reference,String plan,String returnPage,boolean merchantActivation,java.time.Instant startsAt) {
        requireReference(reference);requireMembershipId(plan,"P-");requireReturnUrl(returnPage);
        String suffix=merchantActivation?"&membership_checkout="+reference:"";
        var body=new java.util.LinkedHashMap<String,Object>();
        body.put("plan_id",plan);
        body.put("custom_id",reference);
        if(startsAt!=null)body.put("start_time",startsAt.toString());
        body.put("application_context",Map.of(
            "shipping_preference","NO_SHIPPING","user_action",merchantActivation?"CONTINUE":"SUBSCRIBE_NOW",
            "return_url",returnPage+"?membership=return"+suffix,"cancel_url",returnPage+"?membership=cancel"+suffix));
        return transport.send("POST","/v1/billing/subscriptions",Map.of("PayPal-Request-Id","member-"+reference,"Prefer","return=representation"),JSON.writeValueAsString(body));
    }
    JsonNode membership(String id) { requireMembershipId(id,"I-");return transport.send("GET","/v1/billing/subscriptions/"+id+"?fields=plan",Map.of(),null); }
    void cancelMembership(String id) { requireMembershipId(id,"I-");transport.send("POST","/v1/billing/subscriptions/"+id+"/cancel",Map.of(),"{\"reason\":\"Customer requested cancellation\"}"); }
    void activateMembership(String id) {requireMembershipId(id,"I-");transport.send("POST","/v1/billing/subscriptions/"+id+"/activate",Map.of(),"{\"reason\":\"Buyer confirmed subscription purchase\"}");}
    JsonNode refundMembershipSale(String sale,String requestId) {
        requireOrderId(sale);requireReference(requestId);
        return transport.send("POST","/v1/payments/sale/"+sale+"/refund",Map.of("PayPal-Request-Id",requestId),"{}");
    }
    JsonNode membershipTransactions(String id,java.time.Instant start,java.time.Instant end) {
        requireMembershipId(id,"I-");
        return transport.send("GET","/v1/billing/subscriptions/"+id+"/transactions?start_time="+java.net.URLEncoder.encode(start.toString(),StandardCharsets.UTF_8)
            +"&end_time="+java.net.URLEncoder.encode(end.toString(),StandardCharsets.UTF_8),Map.of(),null);
    }
    JsonNode membershipSale(String id) { requireOrderId(id);return transport.send("GET","/v1/payments/sale/"+id,Map.of(),null); }
    JsonNode membershipRefund(String id) { requireOrderId(id);return transport.send("GET","/v1/payments/refund/"+id,Map.of(),null); }
    String membershipApproval(JsonNode subscription) { return approvalUrl(subscription); }
    private static void requireMembershipId(String id,String prefix) {
        if(id==null || !id.matches(java.util.regex.Pattern.quote(prefix)+"[A-Z0-9]{1,125}"))throw new IllegalArgumentException("Invalid PayPal membership identifier");
    }
    /** Read-only authoritative resources for risk correlation; never follows a URL from an event. */
    public JsonNode retrieveCapture(String captureId){requireOrderId(captureId);return transport.send("GET","/v2/payments/captures/"+captureId,Map.of(),null);}
    public JsonNode retrieveRefund(String refundId){requireOrderId(refundId);return transport.send("GET","/v2/payments/refunds/"+refundId,Map.of(),null);}
    public JsonNode retrieveDispute(String disputeId){if(disputeId==null||!disputeId.matches("[A-Za-z0-9-]{1,128}"))throw new IllegalArgumentException("Invalid dispute ID");return transport.send("GET","/v1/customer/disputes/"+disputeId,Map.of(),null);}
    /** Uses this gateway's authenticated merchant/environment; a webhook cannot supply a destination URL. */
    public JsonNode financialReport(java.time.Instant start,java.time.Instant end){return reporting().read(start,end);}
    JsonNode refundReport(java.time.Instant start,java.time.Instant end){return reporting().refunds(start,end);}
    JsonNode disputeUpdates(long start,long end,String token){
        var format=new java.time.format.DateTimeFormatterBuilder().appendInstant(3).toFormatter();
        String query="?page_size=50&update_time_after="+format.format(java.time.Instant.ofEpochSecond(start))
                +"&update_time_before="+format.format(java.time.Instant.ofEpochSecond(end));
        if(!token.isEmpty())query+="&next_page_token="+java.net.URLEncoder.encode(token,java.nio.charset.StandardCharsets.UTF_8);
        return transport.send("GET","/v1/customer/disputes"+query,Map.of(),null);
    }
    public JsonNode disputesForCapture(String capture){requireOrderId(capture);return reporting().disputes(capture);}
    private PayPalReportingGateway reporting(){return new PayPalReportingGateway(merchantId,path->transport.send("GET",path,Map.of(),null));}
    public CheckoutView retrieveCheckout(String orderId) {
        requireOrderId(orderId);
        JsonNode order=transport.send("GET","/v2/checkout/orders/"+orderId,Map.of(),null);
        Snapshot state=snapshot(order,orderId);
        String status=state.orderStatus();
        return new CheckoutView(state, ("CREATED".equals(status)||"PAYER_ACTION_REQUIRED".equals(status)) ? approvalUrl(order) : "");
    }
    public Snapshot capture(String orderId,String requestId) {
        requireOrderId(orderId); requireReference(requestId);
        return snapshot(transport.send("POST","/v2/checkout/orders/"+orderId+"/capture",Map.of("PayPal-Request-Id",requestId,"Prefer","return=representation"),"{}"),orderId);
    }
    /** Validate signature by PayPal's verification API; no remote certificate URLs are fetched locally. */
    public boolean verifyWebhook(WebhookHeaders h,byte[] rawBody) {
        if(webhookId.isBlank() || h==null || !valid(h.authAlgo()) || !valid(h.certUrl()) || !valid(h.transmissionId()) || !valid(h.transmissionSig()) || !valid(h.transmissionTime()) || rawBody==null || rawBody.length>262144) return false;
        JsonNode event=JSON.readTree(rawBody);
        var payload=Map.of("auth_algo",h.authAlgo(),"cert_url",h.certUrl(),"transmission_id",h.transmissionId(),"transmission_sig",h.transmissionSig(),"transmission_time",h.transmissionTime(),"webhook_id",webhookId,"webhook_event",event);
        return "SUCCESS".equals(transport.send("POST","/v1/notifications/verify-webhook-signature",Map.of(),JSON.writeValueAsString(payload)).path("verification_status").asString());
    }
    private Snapshot snapshot(JsonNode order,String expectedId) {
        if(!expectedId.equals(order.path("id").asString()) || order.path("purchase_units").size()!=1) throw new IllegalStateException("Invalid PayPal order");
        JsonNode unit=order.path("purchase_units").get(0), captures=unit.path("payments").path("captures");
        if(!merchantId.equals(unit.path("payee").path("merchant_id").asString())) throw new IllegalStateException("Unexpected PayPal merchant");
        if(captures.size()>1) throw new IllegalStateException("Multiple captures are not supported");
        JsonNode capture=captures.size()==1?captures.get(0):null;
        String currency=capture==null?unit.path("amount").path("currency_code").asString():capture.path("amount").path("currency_code").asString();
        String amount=capture==null?unit.path("amount").path("value").asString():capture.path("amount").path("value").asString();
        if(!List.of("GBP","USD").contains(currency)) throw new IllegalStateException("Invalid PayPal amount");
        return new Snapshot(expectedId,unit.path("custom_id").asString(),order.path("status").asString(),merchantId,capture==null?"":capture.path("id").asString(),capture==null?"":capture.path("status").asString(),PayPalMoney.read(amount,false),currency);
    }
    private static boolean valid(String s){return s!=null && !s.isBlank() && s.length()<=4096;}
    private static void requireReference(String s){if(s==null || !s.matches("[A-Za-z0-9_-]{1,38}"))throw new IllegalArgumentException("Invalid request reference");}
    private static void requireOrderId(String s){if(s==null || !s.matches(ORDER_ID))throw new IllegalArgumentException("Invalid PayPal order ID");}
    private void requireReturnUrl(String s){
        URI u=URI.create(s);
        boolean production="https".equalsIgnoreCase(u.getScheme()) && "cheerfulmusic.com".equalsIgnoreCase(u.getHost()) && (u.getPort()==-1 || u.getPort()==443);
        boolean local=localPopup && "http".equals(u.getScheme()) && "127.0.0.1".equals(u.getHost()) && u.getPort()==5173 && "/account".equals(u.getPath());
        if(!(production || local) || u.getUserInfo()!=null || u.getFragment()!=null) throw new IllegalArgumentException("Invalid return URL");
    }

    static final class HttpTransport implements Transport {
        private static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        interface Exchange { JsonNode request(String method,String path,Map<String,String> headers,String body); }
        private record Token(String value,long until){}
        private final String base, basic;
        private final Clock clock;
        private final Exchange exchange;
        private final java.util.concurrent.Semaphore permits=new java.util.concurrent.Semaphore(32);
        private final java.util.concurrent.Semaphore webhookVerificationPermits = new java.util.concurrent.Semaphore(8);
        private volatile Token token;
        HttpTransport(Environment environment,String clientId,String secret){
            this(environment,clientId,secret,Clock.systemUTC(),null);
        }
        HttpTransport(Environment environment,String clientId,String secret,Clock clock,Exchange exchange){
            if(environment==null || clientId==null || clientId.isBlank() || secret==null || secret.isBlank()) throw new IllegalArgumentException("Missing PayPal credentials");
            base=environment==Environment.SANDBOX?"https://api-m.sandbox.paypal.com":"https://api-m.paypal.com";
            basic=Base64.getEncoder().encodeToString((clientId+":"+secret).getBytes(StandardCharsets.UTF_8));
            this.clock=clock;this.exchange=exchange==null?this::request:exchange;
        }
        public JsonNode send(String method,String path,Map<String,String> headers,String body){
            // Bound waiting for both OAuth single-flight and provider HTTP; reject before any remote call.
            boolean verification = "/v1/notifications/verify-webhook-signature".equals(path);
            if (verification && !webhookVerificationPermits.tryAcquire()) throw new ProviderBusy();
            try {
                if (!permits.tryAcquire()) throw new ProviderBusy();
                try { return sendAdmitted(method,path,headers,body); }
                finally { permits.release(); }
            } finally {
                if (verification) webhookVerificationPermits.release();
            }
        }
        private JsonNode sendAdmitted(String method,String path,Map<String,String> headers,String body){
            for(int attempt=0;attempt<2;attempt++){
                Token current=accessToken();
                var auth=new java.util.HashMap<>(headers);auth.put("Authorization","Bearer "+current.value());auth.put("Content-Type","application/json");
                try{return exchange.request(method,path,auth,body);}
                catch(ProviderHttpException failed){
                    if(failed.status!=401||attempt!=0)throw failed;
                    synchronized(this){if(token==current)token=null;}
                }
            }
            throw new IllegalStateException("PayPal authorization failed");
        }
        private Token accessToken(){
            Token current=token;if(current!=null&&clock.millis()<current.until())return current;
            synchronized(this){
                current=token;if(current!=null&&clock.millis()<current.until())return current;
                JsonNode response=exchange.request("POST","/v1/oauth2/token",Map.of("Authorization","Basic "+basic,"Content-Type","application/x-www-form-urlencoded"),"grant_type=client_credentials");
                String access=response.path("access_token").asString();long seconds=response.path("expires_in").asLong(0);
                if(access.isBlank()||seconds<=0)throw new IllegalStateException("PayPal authorization failed");
                long lifetime=Math.max(1,Math.min(seconds,86400)-Math.min(60,seconds/10));
                token=new Token(access,clock.millis()+lifetime*1000);return token;
            }
        }
        static boolean amountLimit(String response) {
            try {
                for (JsonNode detail:JSON.readTree(response).path("details")) {
                    String issue=detail.path("issue").asString("");
                    if (java.util.Set.of("MAX_VALUE_EXCEEDED","TRANSACTION_LIMIT_EXCEEDED","TRANSACTION_RECEIVING_LIMIT_EXCEEDED").contains(issue)) return true;
                }
            } catch (RuntimeException malformed) { return false; }
            return false;
        }
        private JsonNode request(String method,String path,Map<String,String> headers,String body){
            try {
                var request=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(25));headers.forEach(request::header);
                request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));
                var response=CLIENT.send(request.build(),HttpResponse.BodyHandlers.ofString());
                if(response.statusCode()<200 || response.statusCode()>=300) {
                    if (response.statusCode()==422 && response.body().length()<=65536 &&
                            ("POST".equals(method) && (path.equals("/v2/checkout/orders") || path.matches("/v2/checkout/orders/[A-Za-z0-9]+/capture"))) &&
                            amountLimit(response.body())) throw new AmountLimit();
                    throw ProviderHttpException.fromResponse(method,path,response.statusCode(),response.body());
                }
                return response.body().isBlank()?JSON.createObjectNode():JSON.readTree(response.body());
            } catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("PayPal request interrupted",e);}catch(IOException e){throw new IllegalStateException("PayPal request failed",e);}
        }
    }
}
