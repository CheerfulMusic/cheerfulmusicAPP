package com.qingfeng.music.server.web.app;

import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.payment.DistributionPayments;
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

    public DistributionController(DistributionService service, Optional<DistributionPayments> payments) {
        this.service = service;
        this.payments = payments;
    }

    public record NewOrder(@NotBlank @Size(max = 64) String workId, @NotBlank @Size(max = 64) String assetId,
                           @NotEmpty @Size(max = DistributionService.MAX_PLATFORMS) List<@NotBlank String> platforms,
                           @Pattern(regexp = "[0-9a-fA-F-]{36}") @NotNull String requestKey,
                           @NotBlank @Size(max = 40) String termsVersion, @PositiveOrZero Long catalogRevision) {}
    public record EditDraft(@PositiveOrZero long revision, @NotNull Draft draft) {}
    public record Submit(@PositiveOrZero long revision) {}

    @GetMapping("/catalog")
    public ResponseEntity<DistributionService.Catalog> catalog() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.catalog());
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
        return payments.isPresent() ? payments.get().refresh(creator.id(), id) : service.get(creator.id(), id);
    }

    @PostMapping("/orders/{id}/checkout")
    public DistributionPayments.Checkout checkout(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id) {
        return payments.orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND)).checkout(creator.id(), id);
    }

    @PostMapping("/orders/{id}/simulate-payment")
    public DistributionOrder pay(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id) {
        return service.simulatePayment(creator.id(), id);
    }

    @PostMapping("/orders/{id}/cancel-payment")
    public DistributionOrder cancel(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id) {
        return service.cancelPayment(creator.id(), id);
    }

    @PutMapping("/orders/{id}/draft")
    public DistributionOrder save(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                  @RequestBody @Valid EditDraft request) {
        return service.save(creator.id(), id, request.revision(), request.draft());
    }

    @PostMapping("/orders/{id}/submit")
    public DistributionOrder submit(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                    @RequestBody @Valid Submit request) {
        return service.submit(creator.id(), id, request.revision());
    }

    @PostMapping(path = "/orders/{id}/files/{kind}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public DistributionOrder upload(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String id,
                                    @PathVariable FileKind kind, @RequestParam @Min(0) long revision,
                                    @RequestParam MultipartFile file) throws IOException {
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
