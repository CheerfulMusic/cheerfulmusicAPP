package com.qingfeng.music.server.payment;

import com.qingfeng.music.server.security.CreatorPrincipal;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile({"mysql","test"})
public class PayPalMembershipController {
    private final PayPalMemberships service;
    private final StripePaymentController view;
    public PayPalMembershipController(PayPalMemberships service,StripePaymentController view) {this.service=service;this.view=view;}
    public record CheckoutRequest(String plan) {}
    @PostMapping("/api/app/paypal/membership/checkout")
    public Map<String,String> checkout(@AuthenticationPrincipal CreatorPrincipal owner,@RequestBody CheckoutRequest request) {return service.create(owner,request.plan());}
    @PostMapping("/api/app/paypal/membership/checkout/{id}/cancel")
    public Map<String,Object> cancel(@AuthenticationPrincipal CreatorPrincipal owner,@PathVariable java.util.UUID id) {
        boolean cancelled=service.cancel(owner,id.toString());return Map.of("cancelled",cancelled,"membership",view.membership(owner));
    }
    @PostMapping("/api/app/paypal/membership/checkout/{id}/refresh")
    public Map<String,Object> refresh(@AuthenticationPrincipal CreatorPrincipal owner,@PathVariable java.util.UUID id) {
        service.checkCheckout(owner,id.toString());return view.membership(owner);
    }
    @PostMapping("/api/app/paypal/membership/checkout/{id}/resume")
    public Map<String,String> resume(@AuthenticationPrincipal CreatorPrincipal owner,@PathVariable java.util.UUID id) {
        return service.resumeCheckout(owner,id.toString());
    }
    @PostMapping("/api/app/paypal/membership/checkout/{id}/complete")
    public Map<String,Object> complete(@AuthenticationPrincipal CreatorPrincipal owner,@PathVariable java.util.UUID id) {
        service.completeCheckout(owner,id.toString());return view.membership(owner);
    }
    public record RenewalRequest(String plan,String paidUntil) {}
    @PostMapping("/api/app/paypal/membership/resume-renewal")
    public Map<String,String> resumeRenewal(@AuthenticationPrincipal CreatorPrincipal owner,@RequestBody RenewalRequest request) {
        return service.resumeRenewal(owner,request.plan(),request.paidUntil());
    }
    @PostMapping("/api/app/paypal/membership/stop-renewal")
    public Map<String,Object> stop(@AuthenticationPrincipal CreatorPrincipal owner) {service.stop(owner);return view.membership(owner);}
}
