package com.qingfeng.music.server.payment;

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

    @GetMapping("/api/app/stripe/membership")
    public Map<String,Object> membership(@AuthenticationPrincipal CreatorPrincipal creator) {
        return memberships.status(creator,payments.membershipSalesAllowed(creator));
    }

    public record SubscriptionRequest(String plan,String paymentMethod) {
        public SubscriptionRequest(String plan) { this(plan,null); }
    }
    public record UpgradeRequest(String plan, String periodRef, String fromPlan) {}

    @PostMapping("/api/app/stripe/membership/upgrade")
    public Map<String,Object> upgrade(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody UpgradeRequest request) {
        if (!payments.membershipSalesAllowed(creator))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        return memberships.upgrade(creator,request.plan(),request.periodRef(),request.fromPlan());
    }

    @PostMapping("/api/app/stripe/membership/checkout")
    public Map<String,String> subscribe(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody SubscriptionRequest request) {
        if (!payments.membershipSalesAllowed(creator))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        return memberships.create(creator,request.plan(),request.paymentMethod());
    }

    @PostMapping("/api/app/stripe/membership/stop-renewal")
    public Map<String,Object> stopRenewal(@AuthenticationPrincipal CreatorPrincipal creator) {
        memberships.cancel(creator);
        return memberships.status(creator,payments.membershipSalesAllowed(creator));
    }

    @PostMapping("/api/app/stripe/membership/checkout/{id}/cancel")
    public Map<String,Object> cancelCheckout(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable java.util.UUID id) {
        boolean cancelled=memberships.cancelCheckout(creator,id);
        return Map.of("cancelled",cancelled,"membership",memberships.status(creator,payments.membershipSalesAllowed(creator)));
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

    public Map<String,Object> catalog() { return payments.catalog(); }

    @PostMapping("/api/app/stripe/orders")
    public Map<String,Object> create(@AuthenticationPrincipal CreatorPrincipal creator,@RequestBody OrderRequest request) {
        return payments.create(creator,request.packageId(),request.paymentMethod(),request.periodRef());
    }

    @GetMapping("/api/app/stripe/orders")
    public Map<String,Object> orders(@AuthenticationPrincipal CreatorPrincipal creator) { return payments.orders(creator); }

    @GetMapping("/api/app/stripe/orders/{id}")
    public Map<String,Object> order(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String id) { return payments.order(creator,id); }

    @PostMapping("/api/app/stripe/orders/{id}/resume")
    public Map<String,Object> resume(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String id) { return payments.resume(creator,id); }

    @PostMapping("/api/app/stripe/orders/{id}/cancel")
    public Map<String,Object> cancel(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String id) { return payments.cancel(creator,id); }

    @PostMapping("/api/public/stripe/webhook")
    public Map<String,Object> webhook(@RequestHeader(value="Stripe-Signature",required=false) String signature,@RequestBody byte[] rawBody) {
        return payments.webhook(signature,rawBody);
    }
}
