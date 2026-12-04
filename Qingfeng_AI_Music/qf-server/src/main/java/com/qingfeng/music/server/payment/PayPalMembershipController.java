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
    @PostMapping("/api/app/paypal/membership/stop-renewal")
    public Map<String,Object> stop(@AuthenticationPrincipal CreatorPrincipal owner) {service.stop(owner);return view.membership(owner);}
}
