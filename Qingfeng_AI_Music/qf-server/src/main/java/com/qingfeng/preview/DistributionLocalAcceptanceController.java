package com.qingfeng.preview;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.server.payment.DistributionCheckoutAttempts;
import com.qingfeng.music.server.payment.DistributionLocalAcceptance;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.app.DistributionController;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

// Outside the production scan. Explicit application fixture registration supplies the isolated services.
@RestController
@RequestMapping("/api/app/distribution-acceptance")
class DistributionLocalAcceptanceController extends DistributionController {
    private final DistributionLocalAcceptance acceptance;

    DistributionLocalAcceptanceController(DistributionLocalAcceptance acceptance) {
        super(acceptance.distribution(), Optional.of(acceptance.payments()), Optional.of(acceptance.attempts()), Optional.empty());
        this.acceptance = acceptance;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Boolean>> acceptance() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("localAcceptance", true));
    }

    @Override
    @PostMapping("/orders")
    public DistributionOrder create(@AuthenticationPrincipal CreatorPrincipal creator, @RequestBody @Valid NewOrder request) {
        acceptance.registerCreator(creator.id());
        return super.create(creator, request);
    }

    @Override
    @PostMapping("/orders/{id}/checkout")
    public DistributionCheckoutAttempts.Checkout checkout(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                                           @RequestParam(defaultValue = "false") boolean wechatQr,
                                                           @RequestBody @Valid CheckoutRequest request) {
        if (request == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return acceptance.complete(creator.id(), id, request.method(), request.amountMinor());
    }

    @Override
    @GetMapping("/orders/{id}")
    public DistributionOrder get(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id) {
        return acceptance.distribution().get(creator.id(), id);
    }

    @Override
    @GetMapping("/orders/{id}/payment")
    public ResponseEntity<DistributionCheckoutAttempts.Checkout> payment(@AuthenticationPrincipal CreatorPrincipal creator,
                                                                          @PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(acceptance.readPayment(creator.id(), id));
    }
}
