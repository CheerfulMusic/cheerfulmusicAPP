package com.qingfeng.music.server.payment;

import com.qingfeng.music.server.security.ApiRateLimitFilter;
import jakarta.servlet.http.HttpServletRequest;

import com.qingfeng.music.server.security.CreatorPrincipal;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile({"mysql", "test"})
public class StripePaymentController {
    private final StripePaymentService payments;
    public StripePaymentController(StripePaymentService payments) { this.payments=payments; }
    @org.springframework.beans.factory.annotation.Autowired private StripeMemberships memberships;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private PayPalMemberships paypalMemberships;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private WeChatPurchases wechat;

    @org.springframework.beans.factory.annotation.Autowired(required=false) private PayPalPaymentService paypalOrders;

    @PostMapping("/api/app/membership/passes")
    public Map<String,Object> purchasePass(@AuthenticationPrincipal CreatorPrincipal creator,
                                            @RequestBody WeChatPurchases.Pass request) {
        if("paypal".equals(request.paymentMethod()) && paypalOrders!=null)return paypalOrders.createPass(creator,request);
        return payments.createPass(creator,request);
    }

    @GetMapping("/api/app/stripe/membership")
    public Map<String,Object> membership(@AuthenticationPrincipal CreatorPrincipal creator) {
        var stripe=memberships.status(creator,payments.membershipSalesAllowed(creator));
        if(paypalMemberships!=null)paypalMemberships.refresh(creator);
        var paypal=paypalMemberships==null?Map.<String,Object>of():paypalMemberships.status(creator);
        boolean selected=paypal.containsKey("status")||paypal.containsKey("paidUntil");
        var result=new java.util.LinkedHashMap<String,Object>(selected?paypal:stripe);
        // Stripe purchase readiness is independent of the currently selected subscription provider.
        for(String key:java.util.List.of("pricing","annualPricing"))
            if(stripe.containsKey(key))result.put(key,stripe.get(key));
        result.put("provider",selected?"paypal":"stripe");
        for(String key:java.util.List.of("cancelledPayPalCheckoutId","paypalRefundPending","paypalRefundReview"))
            if(paypal.containsKey(key))result.put(key,paypal.get(key));
        result.put("available",Boolean.TRUE.equals(stripe.get("available"))||Boolean.TRUE.equals(paypal.get("available")));
        var options=new java.util.ArrayList<Map<String,Object>>();
        Object raw=stripe.get("paymentMethods");
        for(String method:java.util.List.of("card","apple_pay")) {
            boolean enabled=Boolean.TRUE.equals(stripe.get("available"))&&raw instanceof java.util.List<?> list&&list.stream().anyMatch(m->m instanceof Map<?,?> item&&method.equals(item.get("id"))&&Boolean.TRUE.equals(item.get("enabled")));
            options.add(Map.of("id",method,"enabled",enabled));
        }
        options.add(Map.of("id","paypal","enabled",Boolean.TRUE.equals(paypal.get("available"))));
        boolean wechatReady=wechat!=null&&wechat.available()&&payments.membershipSalesAllowed(creator);
        options.add(Map.of("id","wechat_pay","enabled",wechatReady,"recurring",false,"chargeCurrency","CNY"));
        if(wechatReady)result.put("available",true);
        result.put("paymentMethods",options);
        result.put("annualAvailable",Boolean.TRUE.equals(stripe.get("annualAvailable"))||Boolean.TRUE.equals(paypal.get("annualAvailable")));
        result.put("annualPlans",StripeMemberships.plans(true));
        var annualOptions=new java.util.ArrayList<Map<String,Object>>();
        Object annualRaw=stripe.get("annualPaymentMethods");
        for(String method:java.util.List.of("card","apple_pay")) {
            boolean enabled=Boolean.TRUE.equals(stripe.get("annualAvailable"))&&annualRaw instanceof java.util.List<?> list&&list.stream().anyMatch(m->m instanceof Map<?,?> item&&method.equals(item.get("id"))&&Boolean.TRUE.equals(item.get("enabled")));
            annualOptions.add(Map.of("id",method,"enabled",enabled));
        }
        annualOptions.add(Map.of("id","paypal","enabled",Boolean.TRUE.equals(paypal.get("annualAvailable"))));
        result.put("annualPaymentMethods",annualOptions);
        var passMethods=new java.util.ArrayList<String>();
        if(wechatReady)passMethods.add("wechat_pay");
        if(wechat!=null && wechat.usdInstalled()) {
            for(String method:java.util.List.of("card","apple_pay"))
                if(payments.passAllowed(creator,method))passMethods.add(method);
            if(paypalOrders!=null && !paypalOrders.checkoutPaused() && paypalOrders.membershipPurchasingReady(creator))passMethods.add("paypal");
        }
        result.put("passMethods",passMethods);
        if(wechat!=null)wechat.enrich(creator.id(),result,payments.membershipSalesAllowed(creator));
        return result;
    }

    public record SubscriptionRequest(String plan,String paymentMethod) {
        public SubscriptionRequest(String plan) { this(plan,null); }
    }

    @PostMapping("/api/app/stripe/membership/pricing/check")
    public Map<String,Object> checkPricing(@AuthenticationPrincipal CreatorPrincipal creator,
                                           @RequestParam(defaultValue="false") boolean annual) {
        memberships.checkPricing(creator,payments.membershipSalesAllowed(creator),annual);
        return membership(creator);
    }

    public record CancelUpgradeRequest(String periodRef) {}

    @PostMapping("/api/app/stripe/membership/upgrade/{id}/cancel")
    public Map<String,Object> cancelUpgrade(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable java.util.UUID id,
                                           @RequestBody CancelUpgradeRequest request) {
        var result=memberships.cancelUpgrade(creator,id.toString(),request.periodRef());
        return Map.of("result",result,"membership",membership(creator));
    }
    public record UpgradeRequest(String plan, String periodRef, String fromPlan, Long amountMinor) {
        public UpgradeRequest(String plan,String periodRef,String fromPlan) { this(plan,periodRef,fromPlan,null); }
    }

    @PostMapping("/api/app/stripe/membership/upgrade/quote")
    public Map<String,Object> upgradeQuote(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody UpgradeRequest request) {
        if (!payments.membershipSalesAllowed(creator))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        return memberships.upgrade(creator,request.plan(),request.periodRef(),request.fromPlan(),null,true);
    }

    @PostMapping("/api/app/stripe/membership/upgrade")
    public Map<String,Object> upgrade(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody UpgradeRequest request) {
        if (!payments.membershipSalesAllowed(creator))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        return memberships.upgrade(creator,request.plan(),request.periodRef(),request.fromPlan(),request.amountMinor(),false);
    }

    @PostMapping("/api/app/stripe/membership/checkout")
    public Map<String,String> subscribe(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody SubscriptionRequest request) {
        return memberships.create(creator,request.plan(),request.paymentMethod(),payments.membershipSalesAllowed(creator));
    }

    @PostMapping("/api/app/stripe/membership/stop-renewal")
    public Map<String,Object> stopRenewal(@AuthenticationPrincipal CreatorPrincipal creator) {
        memberships.cancel(creator);
        return memberships.status(creator,payments.membershipSalesAllowed(creator));
    }

    @PostMapping("/api/app/stripe/membership/resume-renewal")
    public Map<String,Object> resumeRenewal(@AuthenticationPrincipal CreatorPrincipal creator) {
        if(!payments.membershipSalesAllowed(creator))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        memberships.resumeRenewal(creator);
        return memberships.status(creator,true);
    }

    @PostMapping("/api/app/stripe/membership/checkout/{id}/cancel")
    public Map<String,Object> cancelCheckout(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable java.util.UUID id) {
        boolean cancelled=memberships.cancelCheckout(creator,id);
        return Map.of("cancelled",cancelled,"membership",membership(creator));
    }

    @PostMapping("/api/app/stripe/membership/payment-page")
    public Map<String,String> paymentPage(@AuthenticationPrincipal CreatorPrincipal creator) {
        return memberships.paymentPage(creator);
    }

    public record OrderRequest(String packageId,String paymentMethod,String periodRef) {
        public OrderRequest(String packageId,String paymentMethod) { this(packageId,paymentMethod,null); }
    }

    @GetMapping("/api/app/stripe/catalog")
    public Map<String,Object> catalog(@AuthenticationPrincipal CreatorPrincipal creator) { return payments.catalog(creator); }

    public record WeChatQuoteRequest(String kind,String plan,String packageId,String periodRef) {}
    public record WeChatCheckoutRequest(String quoteId, Boolean mobileH5) {}

    @PostMapping("/api/app/wechat/quote")
    public Map<String,Object> wechatQuote(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody WeChatQuoteRequest request) {
        if(wechat==null || !payments.membershipSalesAllowed(creator))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        var result = new java.util.LinkedHashMap<>(wechat.quote(creator,request.kind(),request.plan(),request.packageId(),request.periodRef()));
        String mobileOrigin = payments.wechatH5Origin();
        if (mobileOrigin != null) {
            result.put("mobileH5Available", true);
            result.put("mobileH5Origin", mobileOrigin);
        }
        return result;
    }

    @PostMapping("/api/app/wechat/checkout")
    public Map<String,Object> wechatCheckout(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody WeChatCheckoutRequest request) {
        return payments.createWeChat(creator,request.quoteId(),Boolean.TRUE.equals(request.mobileH5()));
    }

    public Map<String,Object> catalog() { return payments.catalog(); }

    @PostMapping("/api/app/stripe/orders")
    public Map<String,Object> create(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody OrderRequest request) {
        return payments.create(creator,request.packageId(),request.paymentMethod(),request.periodRef());
    }

    @GetMapping("/api/app/stripe/orders")
    public Map<String,Object> orders(@AuthenticationPrincipal CreatorPrincipal creator,@RequestParam(defaultValue="0") int page) { return payments.orders(creator,page); }
    public Map<String,Object> orders(CreatorPrincipal creator) { return payments.orders(creator); }

    @GetMapping("/api/app/stripe/orders/{id}")
    public Map<String,Object> order(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String id) { return payments.order(creator,id); }

    @PostMapping("/api/app/stripe/orders/{id}/resume")
    public Map<String,Object> resume(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String id) { return payments.resume(creator,id); }

    @PostMapping("/api/app/stripe/orders/{id}/cancel")
    public Map<String,Object> cancel(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String id) { return payments.cancel(creator,id); }

    @PostMapping("/api/public/stripe/webhook")
    public Map<String,Object> webhook(@RequestHeader(value="Stripe-Signature",required=false) String signature,@RequestBody byte[] rawBody, HttpServletRequest request) {
        return payments.webhook(signature,rawBody,()->ApiRateLimitFilter.admitVerifiedWebhook(request));
    }
}
