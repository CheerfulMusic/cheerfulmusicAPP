package com.qingfeng.music.server.payment;

import com.qingfeng.music.server.security.ApiRateLimitFilter;
import jakarta.servlet.http.HttpServletRequest;

import com.qingfeng.music.server.security.CreatorPrincipal;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile({"mysql","test"})
public class PayPalPaymentController {
    private final PayPalPaymentService service;
    public PayPalPaymentController(PayPalPaymentService service){this.service=service;}
    public record OrderRequest(String packageId,String periodRef){ public OrderRequest(String packageId){this(packageId,null);} }
    @ExceptionHandler(PayPalCheckoutGateway.AmountLimit.class)
    @ResponseStatus(org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT)
    Map<String,String> amountLimit() {
        return Map.of("code","PAYPAL_AMOUNT_LIMIT","message","金额超过 PayPal 本次交易限额。");
    }
    public record RecoveryRequest(String paypalOrderId){}
    @GetMapping("/api/app/paypal/catalog") public Map<String,Object> catalog(@AuthenticationPrincipal CreatorPrincipal principal){return service.catalog(principal);}
    @GetMapping("/api/app/paypal/sdk-config") public Map<String,Object> sdkConfig(){return service.sdkConfig();}
    @PostMapping("/api/app/paypal/orders") public Map<String,Object> create(@AuthenticationPrincipal CreatorPrincipal principal,@RequestBody OrderRequest req){return service.create(principal.id(),req.packageId(),req.periodRef());}
    @GetMapping("/api/app/paypal/orders") public Map<String,Object> orders(@AuthenticationPrincipal CreatorPrincipal principal,@RequestParam(defaultValue="0") int page){return service.orders(principal.id(),page);}
    public Map<String,Object> orders(CreatorPrincipal principal){return service.orders(principal.id());}
    @GetMapping("/api/app/paypal/orders/{id}") public Map<String,Object> order(@AuthenticationPrincipal CreatorPrincipal principal,@PathVariable String id){return service.order(principal.id(),id);}
    @PostMapping("/api/app/paypal/orders/{id}/close") public Map<String,Object> close(@AuthenticationPrincipal CreatorPrincipal principal,@PathVariable String id){return service.close(principal.id(),id);}
    @PostMapping("/api/app/paypal/orders/{id}/resume") public Map<String,Object> resume(@AuthenticationPrincipal CreatorPrincipal principal,@PathVariable String id){return service.resume(principal.id(),id);}
    @PostMapping("/api/app/paypal/orders/{id}/recover") public Map<String,Object> recover(@AuthenticationPrincipal CreatorPrincipal principal,@PathVariable String id,@RequestBody RecoveryRequest request){return service.recover(principal.id(),id,request.paypalOrderId());}
    @PostMapping("/api/app/paypal/orders/{id}/capture") public Map<String,Object> capture(@AuthenticationPrincipal CreatorPrincipal principal,@PathVariable String id){return service.capture(principal.id(),id);}
    @PostMapping("/api/public/paypal/webhook") public void webhook(@RequestHeader(value="PAYPAL-AUTH-ALGO",required=false) String algo,@RequestHeader(value="PAYPAL-CERT-URL",required=false) String cert,@RequestHeader(value="PAYPAL-TRANSMISSION-ID",required=false) String transmission,@RequestHeader(value="PAYPAL-TRANSMISSION-SIG",required=false) String signature,@RequestHeader(value="PAYPAL-TRANSMISSION-TIME",required=false) String time,@RequestBody byte[] body,HttpServletRequest request){service.webhook(new PayPalCheckoutGateway.WebhookHeaders(algo,cert,transmission,signature,time),body,()->ApiRateLimitFilter.admitVerifiedWebhook(request));}
}
