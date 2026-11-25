package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionService;
import java.util.List;
import com.qingfeng.music.distribution.DistributionOrder.*;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.web.AudioResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.ByteArrayInputStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Validated
@Profile({"mysql", "test"})
@ConditionalOnExpression("${qingfeng.operations.enabled:false} and (${qingfeng.distribution.enabled:false} or ${qingfeng.distribution.preview-enabled:false})")
@RequestMapping({"/api/admin/distribution", "/api/admin/distribution-preview"})
public class DistributionReviewController {
    private final OpsStaff staff;
    private final DistributionService distributions;

    DistributionReviewController(OpsStaff staff, DistributionService distributions) {
        this.staff = staff;
        this.distributions = distributions;
    }

    record Decision(@PositiveOrZero long revision, @NotNull Review review, @Size(max = 300) String note) {}
    record Delivery(@PositiveOrZero long revision, @NotNull Progress progress,
                    @Size(max = 300) String note, @Size(max = 500) String url) {}

    record Summary(String id, String title, Integer version, Payment payment, Review review,
                   String currency, int totalMinor, int platformCount) {}
    record Detail(String id, long revision, Payment payment, Review review, String reviewNote, Recording recording, Draft draft,
                  List<Platform> platforms, String audio, String cover, String evidence) {}

    @GetMapping("/orders")
    List<Summary> orders(Authentication authentication, @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        requireReviewer(authentication);
        return distributions.previewReviewQueue(page).stream().map(order -> new Summary(order.id(), order.recording().title(),
                order.recording().version(), order.payment(), order.review(), order.currency(), order.totalMinor(),
                order.platforms().size())).toList();
    }

    @GetMapping("/orders/{id}")
    Detail get(Authentication authentication, @PathVariable String id) {
        requireReviewer(authentication);
        return detail(distributions.previewReviewDetail(id));
    }

    @PutMapping("/orders/{id}/review")
    Object review(Authentication authentication, @PathVariable String id, @Valid @RequestBody Decision decision) {
        var staffId = requireReviewer(authentication);
        return detail(distributions.previewReview(staffId, id, decision.revision(), decision.review(), decision.note()));
    }

    @PutMapping("/orders/{id}/platforms/{platform}")
    Object delivery(Authentication authentication, @PathVariable String id, @PathVariable String platform,
                    @Valid @RequestBody Delivery delivery) {
        var staffId = requireReviewer(authentication);
        return detail(distributions.previewPlatform(staffId, id, delivery.revision(), platform, delivery.progress(), delivery.note(), delivery.url()));
    }

    @GetMapping("/orders/{id}/files/{kind}")
    ResponseEntity<?> file(Authentication authentication, @PathVariable String id, @PathVariable FileKind kind,
                           @RequestParam @Positive long submission,
                           @RequestHeader(name = "Range", required = false) String range) {
        requireReviewer(authentication);
        var file = distributions.previewReviewFile(id, submission, kind);
        if (kind == FileKind.AUDIO) {
            var media = new MediaApi.Content(file.bytes().length, file.attachment().contentType(), file.attachment().name(),
                    () -> new ByteArrayInputStream(file.bytes()));
            var response = AudioResponse.from(media, false, range, null);
            return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                    .cacheControl(CacheControl.noStore()).body(response.getBody());
        }
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(org.springframework.http.MediaType.parseMediaType(file.attachment().contentType()))
                .header("X-Content-Type-Options", "nosniff");
        if (kind == FileKind.EVIDENCE) response.header("Content-Disposition", "attachment");
        return response.body(file.bytes());
    }

    private static Detail detail(DistributionService.ReviewView view) {
        var order = view.current();
        var submitted = view.submission();
        String files = "/api/admin/distribution-preview/orders/" + order.id() + "/files/";
        String query = "?submission=" + submitted.revision();
        return new Detail(order.id(), order.revision(), order.payment(), order.review(), order.reviewNote(), order.recording(),
                submitted.draft(), order.platforms(), files + "AUDIO" + query,
                submitted.cover() == null ? null : files + "COVER" + query,
                submitted.evidence() == null ? null : files + "EVIDENCE" + query);
    }

    private String requireReviewer(Authentication authentication) {
        var employee = staff.require(authentication);
        if (!employee.canReviewDistribution()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return employee.id();
    }
}
