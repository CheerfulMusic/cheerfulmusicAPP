package com.qingfeng.music.server.operations;

import com.qingfeng.music.operations.EditorialCatalog;
import com.qingfeng.music.operations.EditorialService;
import com.qingfeng.music.server.web.AudioResponse;
import com.qingfeng.music.server.web.RecommendationOssRedirect;
import java.time.Instant;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MultipartFile;
import com.qingfeng.music.server.payment.PaymentOperationsView;
import com.qingfeng.music.server.payment.DistributionPayments;
import com.qingfeng.music.server.payment.DistributionPaymentFinance;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Validated
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
@RequestMapping("/api/admin")
public class OperationsController {
    private final OpsStaff staff;
    private final EditorialService editorial;
    private final OperationsCatalog catalog;
    private final PaymentOperationsView payments;
    private final Optional<EditorialUploads> uploads;
    private final RecommendationOssRedirect sampleMedia;

    private final Optional<DistributionPayments> distributionPayments;
    private final ObjectProvider<DistributionOperationsBackend> acceptance;

    OperationsController(OpsStaff staff, EditorialService editorial, OperationsCatalog catalog,
                         PaymentOperationsView payments, Optional<DistributionPayments> distributionPayments,
                         ObjectProvider<DistributionOperationsBackend> acceptance,
                         Optional<EditorialUploads> uploads, RecommendationOssRedirect sampleMedia) {
        this.distributionPayments = distributionPayments;
        this.acceptance = acceptance;
        this.staff = staff;
        this.editorial = editorial;
        this.catalog = catalog;
        this.payments = payments;
        this.uploads = uploads;
        this.sampleMedia = sampleMedia;
    }

    record Session(OpsStaff.Profile employee, String csrfToken, boolean distributionAcceptance) {}
    record Save(long expectedDraftRevision, long expectedPublishedVersion, @NotNull EditorialService.Layout layout) {}
    record ImportBaseline(long expectedDraftRevision, @NotNull EditorialService.Layout layout) {}
    record Publish(long expectedDraftRevision, long expectedPublishedVersion, @NotNull UUID requestId,
                   Long targetVersion, Boolean confirmEmpty) {}
    record RepairReference(@Min(0) long expectedDraftRevision, @Min(1) long expectedPublishedVersion,
                           @NotNull UUID requestId, @NotNull @Pattern(regexp = "[a-zA-Z0-9-]{1,64}") String songId,
                           @Min(1) long fromVersion, @Min(1) long toVersion) {}
    record Problem(String message) {}

    @GetMapping("/session") Session session(Authentication authentication, CsrfToken csrf) {
        return new Session(staff.require(authentication), csrf.getToken(), acceptance.getIfAvailable() != null);
    }

    @PostMapping("/session/activity") Session activity(Authentication authentication, CsrfToken csrf) {
        return session(authentication, csrf);
    }

    @PostMapping(value="/carousel/banner-images", consumes="multipart/form-data")
    java.util.Map<String, UUID> uploadCarouselImage(Authentication authentication, @RequestParam MultipartFile file,
                                                      @RequestParam(defaultValue = "false") boolean trackCover) {
        var employee = staff.require(authentication);
        if (!employee.canEdit()) throw forbidden();
        return java.util.Map.of("id", editorial.uploadBanner(employee.id(), CarouselImage.jpeg(file, trackCover)));
    }

    @GetMapping("/carousel/banner-images/{id}")
    ResponseEntity<byte[]> carouselImage(Authentication authentication, @PathVariable UUID id) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return EditorialPublicController.imageResponse(editorial.banner(id, false)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)));
    }

    @GetMapping("/placements") List<EditorialService.Placement> placements(Authentication authentication) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return editorial.placements();
    }

    @GetMapping("/catalog/tracks") Object catalog(Authentication authentication,
            @RequestParam(defaultValue = "") @Size(max = 100) String q,
            @RequestParam(defaultValue = "") @Size(max = 80) String placement) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return catalog.search(q, placement).stream().map(OperationsCatalog::forAdmin).toList();
    }

    @PostMapping("/catalog/resolve")
    Object resolve(Authentication authentication,
            @RequestBody @Size(max = 64) List<com.qingfeng.music.operations.EditorialCatalog.TrackRef> refs) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return refs.stream().filter(ref -> ref != null && ref.source() != null && ref.id() != null && ref.id().length() <= 64)
                .flatMap(ref -> catalog.find(ref).stream()).map(OperationsCatalog::forAdmin).toList();
    }

    @GetMapping("/catalog/samples/{id}/audio")
    ResponseEntity<?> previewSampleAudio(Authentication authentication, HttpServletRequest request,
                                         @PathVariable @Pattern(regexp = "[a-z0-9-]{1,64}") String id,
                                         @RequestHeader(value = "Range", required = false) String range) throws java.io.IOException {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        String path = catalog.sampleAudioPath(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var destination = sampleMedia.destination(path, request.getMethod(), false);
        if (destination.isPresent()) return AudioResponse.redirect(destination.get());
        var file = new ClassPathResource("static" + path);
        if (!file.isReadable()) return ResponseEntity.notFound().build();
        return AudioResponse.from(new com.qingfeng.music.media.api.MediaApi.Content(
                file.contentLength(), "audio/mpeg", file.getFilename(), file::getInputStream), false, range);
    }

    @GetMapping("/catalog/samples/{id}/cover")
    ResponseEntity<?> previewSampleCover(Authentication authentication, HttpServletRequest request,
                                         @PathVariable @Pattern(regexp = "[a-z0-9-]{1,64}") String id) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        String path = catalog.sampleCoverPath(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var destination = sampleMedia.destination(path, request.getMethod(), false);
        if (destination.isPresent()) return AudioResponse.redirect(destination.get());
        var file = new ClassPathResource("static" + path);
        return file.isReadable() ? ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(file)
                : ResponseEntity.notFound().build();
    }

    @PostMapping(value = "/catalog/uploads", consumes = "multipart/form-data")
    Object uploadSong(Authentication authentication, @RequestParam UUID uploadId, @RequestParam String title,
            @RequestParam String artist, @RequestParam(defaultValue = "") String lyrics, @RequestParam MultipartFile file)
            throws java.io.IOException {
        var employee = staff.require(authentication);
        if (!employee.canEdit()) throw forbidden();
        return EditorialUploads.forAdmin(uploadLibrary().upload(uploadId, employee.id(), title, artist, lyrics, file).track());
    }

    @GetMapping("/catalog/uploads/{id}/audio")
    ResponseEntity<?> previewUpload(Authentication authentication, @PathVariable UUID id) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return uploads.flatMap(service -> service.playback(id))
                .map(com.qingfeng.music.server.web.AudioResponse::redirect)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/catalog/uploads/{id}/cover")
    ResponseEntity<?> previewUploadedCover(Authentication authentication, @PathVariable UUID id) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return uploads.flatMap(service -> service.cover(id)).map(AudioResponse::redirect)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    record LibrarySong(EditorialCatalog.Track track, long revision, Instant uploadedAt, List<EditorialService.UploadUsage> usage) {}

    @GetMapping("/catalog/library")
    EditorialUploads.LibraryPage library(Authentication authentication, @RequestParam(defaultValue = "") @Size(max = 100) String q,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return uploadLibrary().library(q, page);
    }

    @GetMapping("/catalog/library/{id}")
    LibrarySong librarySong(Authentication authentication, @PathVariable UUID id) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return librarySong(uploadLibrary().require(id));
    }

    @GetMapping("/catalog/library/{id}/storage")
    EditorialUploads.StorageStatus libraryStorage(Authentication authentication, @PathVariable UUID id) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return uploadLibrary().storage(id);
    }

    @PostMapping(value = "/catalog/library/{id}/metadata", consumes = "multipart/form-data")
    LibrarySong editLibrarySong(Authentication authentication, @PathVariable UUID id,
            @RequestParam @Min(0) long revision, @RequestParam String lyrics,
            @RequestParam(required = false) MultipartFile cover) {
        var employee = staff.require(authentication);
        if (!employee.canEdit() || !employee.canPublish()) throw forbidden();
        return librarySong(uploadLibrary().update(id, revision, lyrics, cover));
    }

    private LibrarySong librarySong(EditorialUploads.Song song) {
        return new LibrarySong(EditorialUploads.forAdmin(song.track()), song.revision(), song.uploadedAt(),
                editorial.uploadedTrackUsage(song.id()));
    }

    private EditorialUploads uploadLibrary() {
        return uploads.orElseThrow(() -> EditorialUploads.Failure.unavailable("当前后端尚未启用运营歌曲上传"));
    }

    @GetMapping("/placements/{key}/releases") Object history(Authentication authentication, @PathVariable String key,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        if (!staff.require(authentication).canViewContent()) throw forbidden();
        return editorial.history(key, page);
    }

    @PutMapping("/placements/{key}/draft") Object save(Authentication authentication, @PathVariable String key,
            @Valid @RequestBody Save request) {
        if (!staff.require(authentication).canEdit()) throw forbidden();
        return editorial.save(key, request.expectedDraftRevision(), request.expectedPublishedVersion(), request.layout());
    }

    @PostMapping("/placements/{key}/import")
    Object importBaseline(Authentication authentication, @PathVariable String key, @Valid @RequestBody ImportBaseline request) {
        var employee = staff.require(authentication);
        if (!employee.canEdit()) throw forbidden();
        return editorial.importBaseline(key, request.expectedDraftRevision(), request.layout(), employee.id());
    }

    @GetMapping("/placements/{key}/publication-check")
    EditorialService.PublicationReview checkPublication(Authentication authentication, @PathVariable String key,
            @RequestParam @Min(0) long expectedDraftRevision, @RequestParam @Min(0) long expectedPublishedVersion,
            @RequestParam(required = false) @Min(0) Long targetVersion) {
        if (!staff.require(authentication).canPublish()) throw forbidden();
        var review = editorial.checkPublication(key, expectedDraftRevision, expectedPublishedVersion, targetVersion);
        return new EditorialService.PublicationReview(review.publishedVersion(), review.targetVersion(), review.enabled(),
                review.checkedAt(), adminReview(review.invited()), adminReview(review.guest()), review.error());
    }

    @PostMapping("/placements/{key}/repair-reference")
    Object repairReference(Authentication authentication, @PathVariable String key,
                           @Valid @RequestBody RepairReference request) {
        var employee = staff.require(authentication);
        if (!employee.canEdit() || !employee.canPublish()) throw forbidden();
        return editorial.repairReference(key, request.expectedDraftRevision(), request.expectedPublishedVersion(),
                request.requestId(), employee.id(), request.songId(), request.fromVersion(), request.toVersion());
    }

    private static EditorialService.AudienceReview adminReview(EditorialService.AudienceReview audience) {
        if (audience == null) return null;
        var entries = audience.entries().stream().map(entry -> new EditorialService.ReviewEntry(entry.ref(),
                entry.title(), OperationsCatalog.adminAudio(entry.ref(), entry.audio()),
                OperationsCatalog.adminCover(entry.ref(), entry.cover()), entry.jump(),
                entry.visible())).toList();
        return new EditorialService.AudienceReview(entries, audience.fallback(), audience.empty());
    }

    @PostMapping({"/placements/{key}/publish", "/placements/{key}/restore"})
    Object publish(Authentication authentication, @PathVariable String key, @Valid @RequestBody Publish request,
                   jakarta.servlet.http.HttpServletRequest http) {
        var employee = staff.require(authentication);
        if (!employee.canPublish()) throw forbidden();
        boolean restore = http.getServletPath().endsWith("/restore");
        if (restore != (request.targetVersion() != null))
            throw EditorialService.invalid("发布操作与目标版本不匹配");
        return editorial.publish(key, request.expectedDraftRevision(), request.expectedPublishedVersion(),
                request.requestId(), employee.id(), request.targetVersion(), Boolean.TRUE.equals(request.confirmEmpty()));
    }

    @GetMapping("/payments") List<PaymentOperationsView.Order> payments(Authentication authentication,
            @RequestParam(defaultValue = "") @Size(max = 64) String q,
            @RequestParam(defaultValue = "") @Size(max = 32) String status,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        if (!staff.require(authentication).canViewPayments()) throw forbidden();
        return payments.search(q, status, page);
    }

    @GetMapping("/distribution/payments")
    List<PaymentOperationsView.Order> distributionPayments(Authentication authentication,
            @RequestParam(defaultValue = "") @Size(max = 64) String q,
            @RequestParam(defaultValue = "") @Size(max = 32) String status,
            @RequestParam(defaultValue = "") @Size(max = 32) String refund,
            @RequestParam(required = false) DistributionPayments.PaymentIssue issue,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        return requireDistributionFinance(authentication).search(q.strip(), status, refund, issue, page);
    }

    @GetMapping("/distribution/payment-todos")
    java.util.Map<DistributionPayments.PaymentIssue, Long> paymentTodos(Authentication authentication) {
        return requireDistributionFinance(authentication).todoCounts();
    }

    record RefundApplication(@NotBlank @Pattern(regexp="[a-z0-9-]{1,32}") String platform,
                             @NotBlank @Size(max=300) String reason, Boolean claimOnly) {}
    record RefundReview(@NotNull Boolean approve, @NotBlank @Size(max=300) String note,
                        @Size(max=128) @Pattern(regexp="[A-Za-z0-9_]{1,128}") String receiptId) {}
    record RefundReceipt(@Size(max=128) @Pattern(regexp="[A-Za-z0-9_]{1,128}") String receiptId, Boolean simulate) {}

    @GetMapping("/distribution/payments/{id}")
    DistributionPaymentFinance.Detail paymentDetail(Authentication auth, @PathVariable String id) {
        var employee = staff.require(auth);
        var finance = requireDistributionFinance(auth).finance();
        return finance.detail(id, employee.id(), employee.canReviewDistribution(), refundAccess(finance, auth, employee).mayReview(),
                acceptance.getIfAvailable() != null);
    }

    @PostMapping("/distribution/payments/{id}/refunds")
    DistributionPaymentFinance.Detail requestRefund(Authentication auth, @PathVariable String id,
                                                     @Valid @RequestBody RefundApplication request) {
        var employee = staff.require(auth);
        if (!employee.canReviewDistribution()) throw forbidden();
        requireDistributionFinance(auth).finance().request(id, request.platform(), request.reason(), employee.id(), Boolean.TRUE.equals(request.claimOnly()));
        return paymentDetail(auth, id);
    }

    @PutMapping("/distribution/payments/{id}/refunds/{refund}/review")
    DistributionPaymentFinance.Detail reviewRefund(Authentication auth, @PathVariable String id, @PathVariable String refund,
                                                    @Valid @RequestBody RefundReview review) {
        var employee = staff.require(auth);
        var finance = requireDistributionFinance(auth).finance();
        finance.review(id, refund, review.approve(), review.note(), refundAccess(finance, auth, employee), review.receiptId());
        return paymentDetail(auth, id);
    }

    @PutMapping("/distribution/payments/{id}/refunds/{refund}/receipt")
    DistributionPaymentFinance.Detail confirmRefund(Authentication auth, @PathVariable String id, @PathVariable String refund,
                                                     @Valid @RequestBody RefundReceipt receipt) {
        var employee = staff.require(auth);
        var finance = requireDistributionFinance(auth).finance();
        var access = refundAccess(finance, auth, employee);
        String reference = receipt.receiptId();
        if (Boolean.TRUE.equals(receipt.simulate())) {
            if (!access.localAdmin()) throw forbidden();
            var request = finance.receiptRequest(id, refund, access);
            reference = request.receiptId() == null ? acceptance.getObject().prepareRefundFixture(id, request.amountMinor()) : request.receiptId();
        }
        if (reference == null || reference.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写支付渠道的退款编号。");
        finance.confirm(id, refund, reference, access);
        return paymentDetail(auth, id);
    }

    private DistributionPaymentFinance.ReviewAccess refundAccess(DistributionPaymentFinance finance, Authentication auth,
                                                                 OpsStaff.Profile employee) {
        boolean local = localRefundAdmin(auth, employee);
        boolean mayReview = employee.rbacManaged() ? employee.canReviewRefunds() : finance.canReview(employee.id(), local);
        return new DistributionPaymentFinance.ReviewAccess(employee.id(), mayReview, local && mayReview);
    }

    private boolean localRefundAdmin(Authentication auth, OpsStaff.Profile employee) {
        return acceptance.getIfAvailable() != null && auth.getPrincipal() instanceof LocalOperationsLogin.StaffUser
                && employee.canViewPayments() && employee.canReviewDistribution() && employee.canEdit() && employee.canPublish();
    }

    private DistributionPayments requireDistributionFinance(Authentication authentication) {
        if (!staff.require(authentication).canViewPayments()) throw forbidden();
        var local = acceptance.getIfAvailable();
        if (local != null) return local.payments();
        return distributionPayments.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @ExceptionHandler(EditorialService.Rejected.class)
    org.springframework.http.ResponseEntity<Problem> rejected(EditorialService.Rejected error) {
        return org.springframework.http.ResponseEntity.status(error.conflict() ? HttpStatus.CONFLICT : HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new Problem(error.getMessage()));
    }

    @ExceptionHandler(EditorialUploads.Failure.class)
    ResponseEntity<Problem> uploadFailed(EditorialUploads.Failure error) {
        return ResponseEntity.status(error.status).body(new Problem(error.getMessage()));
    }

    private static ResponseStatusException forbidden() { return new ResponseStatusException(HttpStatus.FORBIDDEN); }
}
