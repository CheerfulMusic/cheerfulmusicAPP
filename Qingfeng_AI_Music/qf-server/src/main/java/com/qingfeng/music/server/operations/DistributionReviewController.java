package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionChannels;
import com.qingfeng.music.distribution.DistributionRepository.Audit;
import com.qingfeng.music.distribution.DistributionRepository.FailedDeliveryPage;
import com.qingfeng.music.distribution.DistributionRepository.TodoCounts;
import com.qingfeng.music.distribution.DistributionRepository.QueueFilter;
import com.qingfeng.music.distribution.DistributionRepository.QueueItem;
import com.qingfeng.music.distribution.DistributionService;
import java.util.List;
import java.util.Optional;
import com.qingfeng.music.distribution.DistributionOrder.*;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.web.AudioResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Validated
@Profile({"mysql", "test"})
@ConditionalOnExpression("${qingfeng.operations.enabled:false} and (${qingfeng.distribution.enabled:false}"
        + " or ${qingfeng.distribution.preview-enabled:false} or ${qingfeng.distribution.local-acceptance.enabled:false})")
@RequestMapping({"/api/admin/distribution", "/api/admin/distribution-preview"})
public class DistributionReviewController {
    private final OpsStaff staff;
    private final DistributionService distributions;
    private final Optional<DistributionOperationsBackend> acceptance;

    private final Environment environment;

    DistributionReviewController(OpsStaff staff, Optional<DistributionService> distributions,
                                 Optional<DistributionOperationsBackend> acceptance, Environment environment) {
        this.staff = staff;
        this.acceptance = acceptance;
        this.distributions = acceptance.map(DistributionOperationsBackend::distribution).or(() -> distributions)
                .orElseThrow(() -> new IllegalStateException("Distribution operations have no configured data source"));
        this.environment = environment;
    }

    record ChannelEdit(@NotBlank String id, @NotNull Boolean enabled,
                       @NotNull @Min(1) @Max(DistributionChannels.MAX_PRICE_MINOR) Integer priceMinor,
                       @Email @Size(max = 320) String recipient) {}
    record ChannelSettings(@NotNull @PositiveOrZero Long expectedRevision,
                           @NotEmpty @Size(max = DistributionService.MAX_PLATFORMS) List<@NotNull @Valid ChannelEdit> channels) {}

    @GetMapping("/channels")
    ResponseEntity<DistributionChannels.Settings> channels(Authentication authentication) {
        requireChannelManager(authentication);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(distributions.channels().current());
    }

    @PutMapping("/channels")
    DistributionChannels.Settings saveChannels(Authentication authentication, @Valid @RequestBody ChannelSettings settings) {
        var employee = requireChannelManager(authentication);
        var channels = settings.channels().stream().map(channel -> new DistributionChannels.Channel(
                channel.id(), channel.enabled(), channel.priceMinor(), channel.recipient())).toList();
        return distributions.channels().save(settings.expectedRevision(), channels, employee.id());
    }

    private OpsStaff.Profile requireChannelManager(Authentication authentication) {
        var employee = staff.require(authentication);
        if (!distributions.channels().canManage(employee.id())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return employee;
    }

    record Decision(@PositiveOrZero long revision, @NotNull Review review, @Size(max = 300) String note) {}
    record Delivery(@PositiveOrZero long revision, @NotNull Progress progress,
                    @Size(max = 300) String note, @Size(max = 500) String url,
                    @Email @Size(max = 320) String recipient, @Size(max = 300) String receipt, Instant sentAt) {}

    record Summary(String id, String userId, String title, Integer version, Payment payment, Review review,
                   String stage, String currency, Integer totalMinor, int platformCount) {}
    record Queue(List<Summary> items, boolean hasMore) {}
    record RecordingView(String title, Integer version) {}
    record Channel(String id, Progress progress, String note, String url, String recipient) {}
    record Detail(String id, String userId, long revision, Payment payment, Review review, WorkbenchStage stage,
                  String reviewNote, RecordingView recording, Draft draft, List<Channel> platforms,
                  String audio, String cover, String evidence, List<Audit> history) {}

    @GetMapping("/todos")
    TodoCounts todos(Authentication authentication) {
        requireReviewer(authentication);
        return distributions.todoCounts();
    }

    @GetMapping("/failed-deliveries")
    FailedDeliveryPage failedDeliveries(Authentication authentication,
                                       @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        requireReviewer(authentication);
        return distributions.failedDeliveries(page);
    }

    @GetMapping("/orders")
    List<Summary> orders(Authentication authentication, @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        return queue(authentication, "", null, "", page).items();
    }

    @GetMapping("/queue")
    Queue queue(Authentication authentication,
                @RequestParam(defaultValue = "") @Size(max = 100) String q,
                @RequestParam(required = false) WorkbenchStage stage,
                @RequestParam(defaultValue = "") @Pattern(regexp = "[a-z0-9-]{0,32}") String platform,
                @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        var employee = requireReviewer(authentication);
        var result = distributions.reviewQueue(new QueueFilter(q, stage == null ? "" : stage.name(), platform), page);
        return new Queue(result.items().stream().map(item -> summary(item, employee.canViewPayments())).toList(), result.hasMore());
    }

    private static Summary summary(QueueItem item, boolean viewPayments) {
        var order = item.order();
        return new Summary(order.id(), item.owner(), item.submittedTitle() == null ? order.recording().title() : item.submittedTitle(),
                order.recording().version(), order.payment(), order.review(), item.stage(),
                viewPayments ? order.currency() : null, viewPayments ? order.totalMinor() : null, order.platforms().size());
    }

    @GetMapping("/orders/{id}")
    Detail get(Authentication authentication, @PathVariable String id) {
        requireReviewer(authentication);
        return detail(distributions.previewReviewDetail(id));
    }

    @PutMapping("/orders/{id}/review")
    Object review(Authentication authentication, @PathVariable String id, @Valid @RequestBody Decision decision) {
        var staffId = reviewActor(authentication);
        return detail(distributions.previewReview(staffId, id, decision.revision(), decision.review(), decision.note()));
    }

    @PutMapping("/orders/{id}/platforms/{platform}")
    Object delivery(Authentication authentication, @PathVariable String id, @PathVariable String platform,
                    @Valid @RequestBody Delivery delivery) {
        var staffId = reviewActor(authentication);
        return detail(distributions.previewPlatform(staffId, id, delivery.revision(), platform, delivery.progress(), delivery.note(), delivery.url(), delivery.recipient(), delivery.receipt(), delivery.sentAt()));
    }

    @GetMapping("/orders/{id}/files/{kind}")
    ResponseEntity<?> file(Authentication authentication, @PathVariable String id, @PathVariable FileKind kind,
                           @RequestParam @Positive long submission,
                           @RequestParam(defaultValue = "false") boolean download,
                           @RequestHeader(name = "Range", required = false) String range) {
        requireReviewer(authentication);
        var file = distributions.previewReviewFile(id, submission, kind);
        if (kind == FileKind.AUDIO) {
            var media = new MediaApi.Content(file.bytes().length, file.attachment().contentType(), file.attachment().name(),
                    () -> new ByteArrayInputStream(file.bytes()));
            var response = AudioResponse.from(media, download, range,
                    download ? downloadName(kind, file.attachment().contentType()) : null);
            return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                    .cacheControl(CacheControl.noStore()).body(response.getBody());
        }
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(org.springframework.http.MediaType.parseMediaType(file.attachment().contentType()))
                .header("X-Content-Type-Options", "nosniff");
        if (download || kind == FileKind.EVIDENCE) response.header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(downloadName(kind, file.attachment().contentType())).build().toString());
        return response.body(file.bytes());
    }

    private static String downloadName(FileKind kind, String contentType) {
        String extension = switch (contentType) {
            case "audio/mpeg", "audio/mp3" -> ".mp3";
            case "audio/wav", "audio/x-wav" -> ".wav";
            case "audio/mp4", "audio/x-m4a" -> ".m4a";
            case "audio/aac" -> ".aac";
            case "audio/ogg" -> ".ogg";
            case "audio/flac" -> ".flac";
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            case "application/pdf" -> ".pdf";
            default -> "";
        };
        return "release-" + kind.name().toLowerCase(java.util.Locale.ROOT) + extension;
    }

    private Detail detail(DistributionService.ReviewView view) {
        var order = view.current();
        var submitted = view.submission();
        String files = "/api/admin/distribution/orders/" + order.id() + "/files/";
        String query = submitted == null ? "" : "?submission=" + submitted.revision();
        var settings = distributions.channels().current();
        var channels = order.platforms().stream().map(platform -> new Channel(platform.id(), platform.progress(),
                platform.note(), platform.url(), settings.recipient(platform.id()).orElseGet(() -> recipient(platform.id())))).toList();
        return new Detail(order.id(), view.owner(), order.revision(), order.payment(), order.review(), order.workbenchStage(),
                order.reviewNote(), new RecordingView(order.recording().title(), order.recording().version()),
                submitted == null ? null : submitted.draft(), channels, submitted == null ? null : files + "AUDIO" + query,
                submitted == null || submitted.cover() == null ? null : files + "COVER" + query,
                submitted == null || submitted.evidence() == null ? null : files + "EVIDENCE" + query,
                distributions.reviewHistory(order));
    }

    private String recipient(String platform) {
        return environment.getProperty("qingfeng.distribution.delivery." + platform + ".recipient", "").strip();
    }

    private OpsStaff.Profile requireReviewer(Authentication authentication) {
        var employee = staff.require(authentication);
        if (!employee.canReviewDistribution()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return employee;
    }

    private String reviewActor(Authentication authentication) {
        var employee = requireReviewer(authentication);
        acceptance.ifPresent(local -> local.rememberOperator(employee.id(), employee.name()));
        return employee.id();
    }
}
