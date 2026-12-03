package com.qingfeng.music.server.web.app;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.payment.DistributionPayments;
import com.qingfeng.music.server.payment.DistributionCheckoutAttempts;
import com.qingfeng.music.server.moderation.ImageModerationWorkflow;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import com.qingfeng.music.server.web.AudioResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import static com.qingfeng.music.distribution.DistributionOrder.*;

@RestController
@Profile({"mysql", "test"})
@ConditionalOnExpression("${qingfeng.distribution.enabled:false} or ${qingfeng.distribution.preview-enabled:false}")
@Validated
@RequestMapping("/api/app/distribution")
public class DistributionController {
    private final DistributionService service;

    private final Optional<DistributionPayments> payments;
    private final Optional<DistributionCheckoutAttempts> attempts;
    private final Optional<ImageModerationWorkflow> images;

    public DistributionController(DistributionService service, Optional<DistributionPayments> payments,
                                  Optional<DistributionCheckoutAttempts> attempts, Optional<ImageModerationWorkflow> images) {
        this.service = service;
        this.payments = payments;
        this.attempts = attempts;
        this.images = images;
    }

    public record NewOrder(@NotBlank @Size(max = 64) String workId, @NotBlank @Size(max = 64) String assetId,
                           @NotEmpty @Size(max = DistributionService.MAX_PLATFORMS) List<@NotBlank String> platforms,
                           @Pattern(regexp = "[0-9a-fA-F-]{36}") @NotNull String requestKey,
                           @NotBlank @Size(max = 40) String termsVersion, @PositiveOrZero Long catalogRevision) {}
    public record EditDraft(@PositiveOrZero long revision, @NotNull Draft draft) {}
    public record Submit(@PositiveOrZero long revision) {}

    public record CheckoutRequest(@NotBlank @Size(max = 20) String method, @Positive long amountMinor) {}
    public record AttemptRequest(@NotNull @Pattern(regexp = "[0-9a-f]{32}") String attemptId) {}

    @ModelAttribute
    public void requirePilotAccount(@AuthenticationPrincipal CreatorPrincipal creator) {
        payments.ifPresent(payment -> payment.requirePilotOwner(creator == null ? null : creator.id()));
    }

    @GetMapping("/payment-options")
    public ResponseEntity<?> paymentOptions(@AuthenticationPrincipal CreatorPrincipal creator,
                                            @RequestParam @Size(min = 1, max = DistributionService.MAX_PLATFORMS) List<String> platforms) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(attempts
                .map(checkout -> java.util.Map.of("multichannel", true, "options", checkout.options(creator == null ? null : creator.id(), platforms)))
                .orElseGet(() -> java.util.Map.of("multichannel", false, "options", List.of())));
    }

    @GetMapping("/catalog")
    public ResponseEntity<DistributionService.Catalog> catalog() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payments.map(DistributionPayments::catalog).orElseGet(service::catalog));
    }

    @GetMapping("/songs")
    public DistributionService.Songs songs(@AuthenticationPrincipal CreatorPrincipal creator,
            @RequestParam(required = false) @Size(max = 64) String workId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page) {
        return service.songs(creator.id(), workId, page);
    }

    @PostMapping("/orders")
    public DistributionOrder create(@AuthenticationPrincipal CreatorPrincipal creator, @RequestBody @Valid NewOrder request) {
        if (payments.isPresent())
            return payments.get().create(creator.id(), request.requestKey(), request.workId(), request.assetId(),
                    request.platforms(), request.termsVersion(), request.catalogRevision());
        return service.create(creator.id(), request.requestKey(), request.workId(), request.assetId(),
                request.platforms(), request.termsVersion(), request.catalogRevision());
    }

    @GetMapping("/orders")
    public List<DistributionOrder> list(@AuthenticationPrincipal CreatorPrincipal creator,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page) {
        return service.list(creator.id(), page);
    }

    @GetMapping("/orders/{id}")
    public DistributionOrder get(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id) {
        if (attempts.isPresent()) return attempts.get().read(creator.id(), id).order();
        return payments.isPresent() ? payments.get().refresh(creator.id(), id) : service.get(creator.id(), id);
    }

    @PostMapping("/orders/{id}/checkout")
    public Object checkout(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                           @RequestParam(defaultValue = "false") boolean wechatQr,
                           @RequestBody(required = false) @Valid CheckoutRequest request) {
        if (attempts.isPresent()) {
            var order = service.get(creator.id(), id);
            return attempts.get().checkout(creator.id(), id, request == null ? "WECHAT_PAY" : request.method(),
                    request == null ? order.totalMinor() : request.amountMinor(), wechatQr);
        }
        if (request != null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return payments.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)).checkout(creator.id(), id, wechatQr);
    }

    @GetMapping("/orders/{id}/payment")
    public ResponseEntity<DistributionCheckoutAttempts.Checkout> payment(@AuthenticationPrincipal CreatorPrincipal creator,
                                                                         @PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(checkoutAttempts().read(creator.id(), id));
    }

    @PostMapping("/orders/{id}/checkout/capture")
    public DistributionCheckoutAttempts.Checkout capture(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                                          @RequestBody @Valid AttemptRequest request) {
        return checkoutAttempts().capture(creator.id(), id, request.attemptId());
    }

    @PostMapping("/orders/{id}/checkout/close")
    public DistributionCheckoutAttempts.Checkout close(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                                        @RequestBody @Valid AttemptRequest request) {
        return checkoutAttempts().close(creator.id(), id, request.attemptId());
    }

    private DistributionCheckoutAttempts checkoutAttempts() {
        return attempts.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PostMapping("/orders/{id}/simulate-payment")
    public DistributionOrder pay(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id) {
        return service.simulatePayment(creator.id(), id);
    }

    @PostMapping("/orders/{id}/cancel-payment")
    public DistributionOrder cancel(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id) {
        return payments.isPresent() ? payments.get().cancelOrder(creator.id(), id) : service.cancelPayment(creator.id(), id);
    }

    @PutMapping("/orders/{id}/draft")
    public DistributionOrder save(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                  @RequestBody @Valid EditDraft request) {
        return service.save(creator.id(), id, request.revision(), request.draft());
    }

    @PostMapping("/orders/{id}/submit")
    public DistributionOrder submit(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                    @RequestBody @Valid Submit request) {
        return images.map(review -> review.submitDistribution(service, creator.id(), id, request.revision()))
                .orElseGet(() -> service.submit(creator.id(), id, request.revision()));
    }

    @PostMapping(path = "/orders/{id}/files/{kind}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public DistributionOrder upload(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                    @PathVariable FileKind kind, @RequestParam @Min(0) long revision,
                                    @RequestParam MultipartFile file,
                                    @RequestParam(required = false) Integer cropX,
                                    @RequestParam(required = false) Integer cropY,
                                    @RequestParam(required = false) Integer cropSize) throws IOException {
        if (kind == FileKind.COVER) {
            if (file.getSize() > com.qingfeng.music.distribution.DistributionArtwork.MAX_BYTES)
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "发行封面最大 20 MB");
            boolean hasCrop = cropX != null || cropY != null || cropSize != null;
            if (hasCrop && (cropX == null || cropY == null || cropSize == null))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供完整的裁剪范围");
            var crop = hasCrop ? new com.qingfeng.music.distribution.DistributionArtwork.Crop(cropX, cropY, cropSize) : null;
            try (var input = file.getInputStream()) {
                var prepared = service.prepareCoverUpload(creator.id(), id, revision, input, crop);
                if (images.isPresent()) return images.get().uploadPreparedDistributionCover(service, creator.id(), id, revision, prepared);
                return service.uploadPreparedCover(creator.id(), id, revision, new ByteArrayInputStream(prepared.bytes()));
            }
        }
        try (var stream = file.getInputStream()) { return service.upload(creator.id(), id, revision, kind, stream); }
    }

    @GetMapping("/orders/{id}/files/{kind}")
    public ResponseEntity<?> file(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                  @PathVariable FileKind kind, @RequestHeader(required = false, name = "Range") String range) {
        var binary = service.file(creator.id(), id, kind);
        var metadata = binary.attachment();
        if (kind == FileKind.AUDIO) {
            ResponseEntity<Resource> response = AudioResponse.from(new MediaApi.Content(binary.bytes().length, metadata.contentType(),
                    metadata.name(), () -> new ByteArrayInputStream(binary.bytes())), false, range, null);
            return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                    .cacheControl(CacheControl.noStore()).body(response.getBody());
        }
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(metadata.contentType())).header("X-Content-Type-Options", "nosniff");
        if (kind == FileKind.EVIDENCE) response.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + metadata.name() + "\"");
        return response.body(binary.bytes());
    }
}
