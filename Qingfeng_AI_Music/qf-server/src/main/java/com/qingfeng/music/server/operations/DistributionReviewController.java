package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionArtwork;
import com.qingfeng.music.distribution.DistributionChannels;
import com.qingfeng.music.distribution.DistributionService.ArtworkSource;
import com.qingfeng.music.distribution.DistributionRepository.Audit;
import com.qingfeng.music.distribution.DistributionRepository.Binary;
import com.qingfeng.music.distribution.DistributionRepository.FailedDeliveryPage;
import com.qingfeng.music.distribution.DistributionRepository.TodoCounts;
import com.qingfeng.music.distribution.DistributionRepository.QueueFilter;
import com.qingfeng.music.distribution.DistributionRepository.QueueItem;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.distribution.DistributionReview;
import com.qingfeng.music.distribution.DistributionReview.Check;
import com.qingfeng.music.distribution.DistributionReview.ReturnReason;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipOutputStream;
import com.qingfeng.music.distribution.DistributionOrder.*;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.web.AudioResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.ObjectMapper;

@RestController
@Validated
@Profile({"mysql", "test"})
@ConditionalOnExpression("${qingfeng.operations.enabled:false} and (${qingfeng.distribution.enabled:false}"
        + " or ${qingfeng.distribution.review-enabled:false} or ${qingfeng.distribution.preview-enabled:false}"
        + " or ${qingfeng.distribution.local-acceptance.enabled:false})")
@RequestMapping({"/api/admin/distribution", "/api/admin/distribution-preview"})
public class DistributionReviewController {
    private final OpsStaff staff;
    private final DistributionService distributions;
    private final Optional<DistributionOperationsBackend> acceptance;

    private final Environment environment;
    private final ObjectMapper json;
    private final DistributionAudioDownloads audioDownloads;
    private final DistributionTimedLyrics timedLyrics;

    DistributionReviewController(OpsStaff staff, Optional<DistributionService> distributions,
                                 Optional<DistributionOperationsBackend> acceptance, Environment environment, ObjectMapper json,
                                 com.qingfeng.music.lyrics.playback.PlaybackLyricsRepository timelines,
                                 com.qingfeng.music.server.lyrics.LyricsPreparation preparation) {
        this.staff = staff;
        this.acceptance = acceptance;
        this.distributions = acceptance.map(DistributionOperationsBackend::distribution).or(() -> distributions)
                .orElseThrow(() -> new IllegalStateException("Distribution operations have no configured data source"));
        this.environment = environment;
        this.json = json;
        this.audioDownloads = new DistributionAudioDownloads(
                java.nio.file.Path.of(environment.getProperty("qingfeng.media.staging-directory", "./data/staging")),
                environment.getProperty("qingfeng.video.ffmpeg", "ffmpeg"));
        boolean prepareEnabled = !environment.acceptsProfiles(org.springframework.core.env.Profiles.of("sg-reader"))
                && environment.getProperty("qingfeng.lyrics.timing.enabled", Boolean.class, true)
                && environment.getProperty("qingfeng.lyrics.preparation.enabled", Boolean.class, false)
                && environment.getProperty("qingfeng.lyrics.preparation.scheduler-enabled", Boolean.class, false);
        this.timedLyrics = new DistributionTimedLyrics(timelines, preparation, prepareEnabled);
    }

    record ChannelEdit(@NotBlank String id, @NotNull Boolean enabled,
                       @NotNull @Min(1) @Max(DistributionChannels.MAX_PRICE_MINOR) Integer priceMinor,
                       @Email @Size(max = 320) String recipient,
                       @Min(1) @Max(DistributionChannels.MAX_PRICE_MINOR) Integer usdPriceMinor) {}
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
                channel.id(), channel.enabled(), channel.priceMinor(), channel.recipient(), channel.usdPriceMinor())).toList();
        return distributions.channels().save(settings.expectedRevision(), channels, employee.id());
    }

    private OpsStaff.Profile requireChannelManager(Authentication authentication) {
        var employee = staff.require(authentication);
        if (!(employee.rbacManaged() ? employee.canManageChannels() : distributions.channels().canManage(employee.id()))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return employee;
    }

    record Decision(@PositiveOrZero long revision, @NotNull Review review, @Size(max = 300) String note,
                    @Size(max = 5) List<@NotNull Check> checks,
                    @Size(max = 7) List<@NotNull ReturnReason> returnReasons,
                    @Size(max = 1000) String internalNote) {}
    record Delivery(@PositiveOrZero long revision, @NotNull Progress progress,
                    @Size(max = 300) String note, @Size(max = 500) String url,
                    @Email @Size(max = 320) String recipient, @Size(max = 300) String receipt, Instant sentAt,
                    @Size(max = 1000) String internalNote, DistributionReview.Failure failure) {}
    record Receipt(@PositiveOrZero long revision, @NotBlank @Size(max = 300) String receipt,
                   @Size(max = 1000) String internalNote) {}

    record Summary(String id, String userId, String title, Integer version, Payment payment, Review review,
                   String stage, String currency, Integer totalMinor, int platformCount, boolean artworkPending) {}
    record Queue(List<Summary> items, boolean hasMore) {}
    record RecordingView(String title, Integer version) {}
    record Channel(String id, Progress progress, String note, String url, String recipient, boolean refunded) {}
    record Comparison(long previousRevision, Draft previousDraft, boolean coverChanged, boolean evidenceChanged,
                      boolean previousCover, boolean previousEvidence) {}
    record Detail(String id, String userId, long revision, Payment payment, Review review, WorkbenchStage stage,
                  String reviewNote, RecordingView recording, Draft draft, List<Channel> platforms,
                  String audio, String cover, String evidence, List<Audit> history,
                  Long submissionRevision, Comparison comparison, boolean fundsForDelivery,
                  boolean artworkPending, String originalArtwork, String workArtwork, String finalArtwork,
                  String finalArtworkRights, Boolean finalArtworkAi) {}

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
                viewPayments ? order.currency() : null, viewPayments ? order.totalMinor() : null, order.platforms().size(),
                DistributionService.awaitingArtwork(order));
    }

    @GetMapping("/orders/{id}")
    Detail get(Authentication authentication, @PathVariable String id) {
        requireReviewer(authentication);
        return detail(distributions.previewReviewDetail(id));
    }

    @PutMapping("/orders/{id}/review")
    Object review(Authentication authentication, @PathVariable String id, @Valid @RequestBody Decision decision) {
        var staffId = reviewActor(authentication);
        var details = new DistributionReview.Details(decision.checks(), decision.returnReasons(), decision.internalNote(), null);
        return detail(distributions.previewReview(staffId, id, decision.revision(), decision.review(), decision.note(), details));
    }

    @PutMapping("/orders/{id}/platforms/{platform}")
    Object delivery(Authentication authentication, @PathVariable String id, @PathVariable String platform,
                    @Valid @RequestBody Delivery delivery) {
        var staffId = reviewActor(authentication);
        return detail(distributions.previewPlatform(staffId, id, delivery.revision(), platform, delivery.progress(),
                delivery.note(), delivery.url(), delivery.recipient(), delivery.receipt(), delivery.sentAt(),
                delivery.internalNote(), delivery.failure()));
    }

    @PutMapping("/orders/{id}/platforms/{platform}/receipt")
    Detail receipt(Authentication authentication, @PathVariable String id, @PathVariable String platform,
                   @Valid @RequestBody Receipt body) {
        var staffId = reviewActor(authentication);
        return detail(distributions.recordDeliveryReceipt(staffId, id, body.revision(), platform, body.receipt(), body.internalNote()));
    }

    @GetMapping("/orders/{id}/platforms/{platform}/mail-draft")
    ResponseEntity<DistributionDeliveryPackage.MailDraft> mailDraft(Authentication authentication, @PathVariable String id,
            @PathVariable String platform, @RequestParam @Positive long submission) {
        requireReviewer(authentication);
        var materials = distributions.deliveryMaterials(id, platform, submission);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(DistributionDeliveryPackage.mail(materials, configuredRecipient(platform)));
    }

    @GetMapping("/orders/{id}/platforms/{platform}/package")
    ResponseEntity<StreamingResponseBody> deliveryPackage(Authentication authentication, @PathVariable String id,
            @PathVariable String platform, @RequestParam @Positive long submission,
            @RequestParam(defaultValue = "false") boolean includeEvidence) {
        requireReviewer(authentication);
        var materials = distributions.deliveryMaterials(id, platform, submission);
        var audio = distributions.deliveryFile(materials, FileKind.AUDIO)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "送审录音不可用"));
        var cover = distributions.deliveryFile(materials, FileKind.COVER);
        var evidence = includeEvidence ? distributions.deliveryFile(materials, FileKind.EVIDENCE) : Optional.<Binary>empty();
        byte[] metadata = json.writeValueAsBytes(DistributionDeliveryPackage.metadata(materials));
        byte[] mail = DistributionDeliveryPackage.mailFile(DistributionDeliveryPackage.mail(materials, configuredRecipient(platform)));
        StreamingResponseBody body = output -> {
            try (var zip = new ZipOutputStream(output)) {
                DistributionDeliveryPackage.writeEntry(zip, "metadata.json", metadata);
                DistributionDeliveryPackage.writeEntry(zip, "mail-draft.txt", mail);
                DistributionDeliveryPackage.writeEntry(zip, downloadName(FileKind.AUDIO, audio.attachment().contentType()), audio.bytes());
                if (cover.isPresent()) {
                    var file = cover.get();
                    DistributionDeliveryPackage.writeEntry(zip, downloadName(FileKind.COVER, file.attachment().contentType()), file.bytes());
                }
                if (evidence.isPresent()) {
                    var file = evidence.get();
                    DistributionDeliveryPackage.writeEntry(zip, downloadName(FileKind.EVIDENCE, file.attachment().contentType()), file.bytes());
                }
            }
        };
        String name = "release-" + platform + "-" + id + "-v" + submission + ".zip";
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .body(body);
    }

    @GetMapping("/orders/{id}/artwork/{source}")
    ResponseEntity<?> artwork(Authentication authentication, @PathVariable String id,
                             @PathVariable ArtworkSource source, @RequestParam @Positive long submission,
                             @RequestParam(defaultValue = "false") boolean download) {
        requireReviewer(authentication);
        return fileResponse(FileKind.COVER, distributions.reviewArtwork(id, submission, source), download, null);
    }

    @PostMapping(path = "/orders/{id}/artwork", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Detail confirmArtwork(Authentication authentication, @PathVariable String id,
                          @RequestParam @PositiveOrZero long revision, @RequestParam @Positive long submission,
                          @RequestParam ArtworkSource source, @RequestParam @Pattern(regexp = "owned|licensed") String rights,
                          @RequestParam boolean ai, @RequestParam(required = false) MultipartFile file,
                          @RequestParam(required = false) Integer cropX, @RequestParam(required = false) Integer cropY,
                          @RequestParam(required = false) Integer cropSize) throws IOException {
        var staffId = reviewActor(authentication);
        var crop = cropX == null && cropY == null && cropSize == null ? null : new DistributionArtwork.Crop(
                cropX == null ? -1 : cropX, cropY == null ? -1 : cropY, cropSize == null ? 0 : cropSize);
        try (var input = file == null ? null : file.getInputStream()) {
            return detail(distributions.confirmArtwork(staffId, id, revision, submission, source, rights, ai, input, crop));
        }
    }

    @GetMapping("/orders/{id}/files/{kind}")
    ResponseEntity<?> file(Authentication authentication, @PathVariable String id, @PathVariable FileKind kind,
                           @RequestParam @Positive long submission,
                           @RequestParam(defaultValue = "false") boolean download,
                           @RequestParam(required = false) String format,
                           @RequestHeader(name = "Range", required = false) String range) {
        requireReviewer(authentication);
        if (format != null && (!download || kind != FileKind.AUDIO || !List.of("wav", "mp3").contains(format)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅录音下载支持 WAV 或 MP3 格式");
        var file = distributions.previewReviewFile(id, submission, kind);
        if (format != null) {
            var converted = audioDownloads.convert(file, format);
            return AudioResponse.from(converted, true, range, converted.filename());
        }
        return fileResponse(kind, file, download, range);
    }

    record LyricsDetail(String status, boolean canPrepare, String downloadUrl) {}

    @GetMapping("/orders/{id}/lyrics")
    ResponseEntity<?> lyrics(Authentication authentication, @PathVariable String id,
                             @RequestParam @Positive long submission,
                             @RequestParam(defaultValue = "false") boolean download) {
        requireReviewer(authentication);
        var submitted = lyricsSubmission(id, submission);
        if (download) {
            byte[] text = timedLyrics.text(submitted.recording());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .contentType(new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8))
                    .contentLength(text.length).header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(DistributionTimedLyrics.filename(submitted), java.nio.charset.StandardCharsets.UTF_8).build().toString())
                    .body(text);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(lyricsDetail(id, submission, timedLyrics.get(submitted.recording())));
    }

    @PostMapping("/orders/{id}/lyrics/prepare")
    ResponseEntity<LyricsDetail> prepareLyrics(Authentication authentication, @PathVariable String id,
                                               @RequestParam @Positive long submission) {
        requireReviewer(authentication);
        var submitted = lyricsSubmission(id, submission);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(lyricsDetail(id, submission, timedLyrics.prepare(submitted.recording())));
    }

    private com.qingfeng.music.distribution.DistributionOrder lyricsSubmission(String id, long revision) {
        var submission = distributions.previewReviewDetail(id).submission();
        if (submission == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "发行资料尚未提交");
        if (submission.revision() != revision) throw new ResponseStatusException(HttpStatus.CONFLICT, "送审版本已更新，请重新加载申请");
        return submission;
    }

    private static LyricsDetail lyricsDetail(String id, long revision, DistributionTimedLyrics.Snapshot snapshot) {
        String url = snapshot.status().equals("READY") ? "/api/admin/distribution/orders/" + id
                + "/lyrics?submission=" + revision + "&download=true" : null;
        return new LyricsDetail(snapshot.status(), snapshot.canPrepare(), url);
    }

    @GetMapping("/orders/{id}/comparison/files/{kind}")
    ResponseEntity<?> comparisonFile(Authentication authentication, @PathVariable String id, @PathVariable FileKind kind,
                                     @RequestParam @Positive long submission) {
        requireReviewer(authentication);
        return fileResponse(kind, distributions.comparisonFile(id, submission, kind), false, null);
    }

    private static ResponseEntity<?> fileResponse(FileKind kind, Binary file, boolean download, String range) {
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
        String artwork = "/api/admin/distribution/orders/" + order.id() + "/artwork/";
        var settings = distributions.channels().current();
        var channels = order.platforms().stream().map(platform -> new Channel(platform.id(), platform.progress(),
                platform.note(), platform.url(), settings.recipient(platform.id()).orElseGet(() -> recipient(platform.id())),
                platform.refunded())).toList();
        var comparison = submitted == null ? null : distributions.previousSubmission(submitted)
                .map(previous -> new Comparison(previous.order().revision(), previous.order().draft(),
                        previous.coverChanged(), previous.evidenceChanged(),
                        previous.order().cover() != null, previous.order().evidence() != null)).orElse(null);
        return new Detail(order.id(), view.owner(), order.revision(), order.payment(), order.review(), order.workbenchStage(),
                order.reviewNote(), new RecordingView(order.recording().title(), order.recording().version()),
                submitted == null ? null : submitted.draft(), channels, submitted == null ? null : files + "AUDIO" + query,
                submitted == null || submitted.cover() == null ? null : files + "COVER" + query,
                submitted == null || submitted.evidence() == null ? null : files + "EVIDENCE" + query,
                distributions.reviewHistory(order), submitted == null ? null : submitted.revision(), comparison, order.hasFundsForDelivery(),
                view.artworkPending(), submitted == null || submitted.cover() == null ? null : artwork + "SUBMISSION" + query,
                submitted == null || order.recording().coverId() == null ? null : artwork + "WORK" + query,
                view.artworkConfirmed() ? artwork + "FINAL" + query : null,
                view.artworkConfirmed() ? order.draft().coverRights() : null,
                view.artworkConfirmed() ? order.draft().aiUses().contains("artwork") : null);
    }

    private String configuredRecipient(String platform) {
        return distributions.channels().current().recipient(platform).orElseGet(() -> recipient(platform));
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
