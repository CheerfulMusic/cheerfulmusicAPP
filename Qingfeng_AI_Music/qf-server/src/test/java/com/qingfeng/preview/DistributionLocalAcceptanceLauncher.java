package com.qingfeng.preview;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.MusicApplication;
import com.qingfeng.music.server.payment.DistributionCheckoutAttempts;
import com.qingfeng.music.server.payment.DistributionLocalAcceptance;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.app.DistributionController;
import com.qingfeng.music.work.api.WorkApi;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** IDEA-only switch for the normal local port. The launcher is absent from the production JAR. */
public final class DistributionLocalAcceptanceLauncher {
    private DistributionLocalAcceptanceLauncher() {}

    public static void main(String[] args) {
        if (args.length != 0) throw new IllegalArgumentException("Use the existing config/local.properties.");
        new SpringApplicationBuilder(MusicApplication.class, Fixture.class).run(
                "--spring.profiles.active=mysql", "--spring.config.additional-location=file:./config/local.properties",
                "--server.address=127.0.0.1", "--server.port=8080",
                "--spring.flyway.enabled=false", "--spring.sql.init.mode=never",
                "--qingfeng.distribution.enabled=false", "--qingfeng.distribution.preview-enabled=false",
                "--qingfeng.distribution.accepting-new-payments=false", "--qingfeng.distribution.multichannel.enabled=false",
                "--qingfeng.payments.enabled=false", "--qingfeng.payment-demo.enabled=false",
                "--qingfeng.stripe.enabled=false", "--qingfeng.paypal.enabled=false",
                "--qingfeng.payment.inbox.scheduler-enabled=false",
                "--qingfeng.generation.scheduler-enabled=false", "--qingfeng.quick.scheduler-enabled=false",
                "--qingfeng.cover.ai.scheduler-enabled=false", "--qingfeng.cover.automatic.scheduler-enabled=false");
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Fixture {
        @Bean
        DistributionLocalAcceptance distributionAcceptance(WorkApi works, MediaApi media, CoverApi covers) throws Exception {
            return new DistributionLocalAcceptance(works, media, covers);
        }

        @Bean
        AcceptanceController distributionAcceptanceController(DistributionLocalAcceptance acceptance) {
            return new AcceptanceController(acceptance);
        }
    }

    // Outside the production scan. Explicit application fixture registration supplies the isolated services.
    @RestController
    @RequestMapping("/api/app/distribution-acceptance")
    static class AcceptanceController extends DistributionController {
        private final DistributionLocalAcceptance acceptance;

        AcceptanceController(DistributionLocalAcceptance acceptance) {
            super(acceptance.distribution(), Optional.of(acceptance.payments()), Optional.of(acceptance.attempts()));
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
}
