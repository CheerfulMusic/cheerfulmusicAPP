package com.qingfeng.music.distribution;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.work.api.WorkApi;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

import static com.qingfeng.music.distribution.DistributionOrder.*;
import static com.qingfeng.music.distribution.DistributionRepository.Binary;

public final class DistributionService {
    public static final String SERVICE_AGREEMENT = "cheerful-distribution-2026-11-27";
    public static final String TERMS = "preview-" + SERVICE_AGREEMENT;
    public static final String SERVICE_AUTHORIZATION = SERVICE_AGREEMENT + "-rights";
    public static final String AUTHORIZATION = "preview-" + SERVICE_AUTHORIZATION;
    private static final int MAX_AUDIO = 20 * 1024 * 1024;
    public static final String OPERATOR_ARTWORK = "operator";
    private static final String COVER_REVIEW_REQUIRED = "COVER_REVIEW_REQUIRED";
    private static final String COVER_CONFIRMED = "COVER_CONFIRMED";
    private static final Set<String> ARTWORK_RIGHTS = Set.of("owned", "licensed");
    private static final int MAX_ATTACHMENT = 5 * 1024 * 1024;
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Set<String> AI_USES = Set.of("writing", "voice", "production", "artwork");
    public static final int MAX_PLATFORMS = 11;
    public static final List<String> PLATFORM_IDS = List.of(
            "spotify", "apple", "youtube", "amazon", "tiktok", "qq", "netease", "kugou", "kuwo", "huawei", "qishui");
    public static final List<String> DOMESTIC_PLATFORM_IDS = List.of("qq", "kugou", "kuwo", "netease", "huawei", "qishui");
    public static final List<String> OVERSEAS_PLATFORM_IDS = List.of("spotify", "apple", "youtube");
    public static final List<String> AVAILABLE_PLATFORM_IDS =
            java.util.stream.Stream.concat(DOMESTIC_PLATFORM_IDS.stream(), OVERSEAS_PLATFORM_IDS.stream()).toList();

    public static List<Offer> standardOffers() {
        // WeChat uses a CNY quote at the existing catalog conversion of about 6.71 CNY per USD.
        return AVAILABLE_PLATFORM_IDS.stream().map(id -> new Offer(id, 3_355, 500)).toList();
    }

    private final DistributionRepository repository;
    private final WorkApi works;
    private final GenerationApi generations;
    private final MediaApi media;
    private final CoverApi covers;
    private final Clock clock;
    private final Catalog baseCatalog;
    private final DistributionChannels channels;
    private final boolean simulation;

    public DistributionService(DistributionRepository repository, WorkApi works, GenerationApi generations, MediaApi media, CoverApi covers,
                               Clock clock, Catalog baseCatalog, DistributionChannels channels, boolean simulation) {
        this.repository = repository;
        this.works = works;
        this.generations = generations;
        this.media = media;
        this.covers = covers;
        this.clock = clock;
        this.simulation = simulation;
        this.baseCatalog = baseCatalog;
        this.channels = channels;
    }

    public record Offer(String id, int priceMinor, Integer usdPriceMinor) {}
    public record Catalog(String currency, List<Offer> platforms, String paymentTermsVersion, String authorizationVersion,
                          String paymentTermsUrl, String authorizationUrl, long revision) {}

    public static Catalog previewCatalog() {
        return new Catalog("CNY", standardOffers(), TERMS, AUTHORIZATION, null, null, 0);
    }

    public static Catalog usdPreviewCatalog(String testPlatform) {
        if (!OVERSEAS_PLATFORM_IDS.contains(testPlatform)) throw new IllegalArgumentException("Choose an active overseas test platform.");
        var offers = standardOffers().stream()
                .map(offer -> new Offer(offer.id(), offer.id().equals(testPlatform) ? 1 : offer.usdPriceMinor(), null)).toList();
        return new Catalog("USD", offers, TERMS, AUTHORIZATION, null, null, 0);
    }
    public record Songs(List<Recording> recordings, boolean hasMore) {}

    public Catalog catalog() {
        var settings = channels.current();
        var defaults = new HashMap<String, Offer>();
        baseCatalog.platforms().forEach(offer -> defaults.put(offer.id(), offer));
        var offers = settings.channels().stream().filter(DistributionChannels.Channel::enabled)
                .filter(channel -> defaults.containsKey(channel.id()) && AVAILABLE_PLATFORM_IDS.contains(channel.id()))
                .map(channel -> new Offer(channel.id(), channel.priceMinor(), channel.usdPriceMinor())).toList();
        return new Catalog(baseCatalog.currency(), offers, baseCatalog.paymentTermsVersion(),
                baseCatalog.authorizationVersion(), baseCatalog.paymentTermsUrl(), baseCatalog.authorizationUrl(),
                settings.revision());
    }

    public DistributionChannels channels() { return channels; }

    public Songs songs(String owner, String workId, int page) {
        List<WorkApi.Work> rows = workId == null ? works.list(owner, page) : List.of(works.get(owner, workId));
        var recordings = new ArrayList<Recording>();
        for (var work : rows) {
            var playable = media.list(owner, work.id()).stream().filter(DistributionService::eligible).toList();
            if (playable.isEmpty()) continue;
            String cover = covers.state(owner, work.id()).currentCoverId();
            var tasks = titleFallbackTasks(owner, work, playable);
            for (var asset : playable) recordings.add(recording(work, asset, cover, tasks));
        }
        return new Songs(List.copyOf(recordings), workId == null && rows.size() == 20);
    }

    public DistributionOrder create(String owner, String requestKey, String workId, String assetId,
                                    List<String> platformIds, String acceptedTerms, Long revision) {
        return create(owner, requestKey, workId, assetId, platformIds, acceptedTerms, revision, null);
    }

    public DistributionOrder create(String owner, String requestKey, String workId, String assetId,
                                    List<String> platformIds, String acceptedTerms, Long revision, Catalog quote) {
        var selected = selectedPlatforms(platformIds);
        var previous = repository.findRequest(owner, requestKey);
        if (previous.isPresent()) return sameRequest(previous.get(), workId, assetId, selected);
        var platforms = orderPlatforms(selected, acceptedTerms, revision, quote == null ? catalog() : quote);

        var work = works.get(owner, workId);
        var asset = media.get(owner, workId, assetId);
        asset.requireFinalized();
        if (!eligible(asset)) invalid("请选择已生成并可试听的歌曲版本。");
        String coverId = covers.state(owner, workId).currentCoverId();
        var files = new EnumMap<FileKind, Binary>(FileKind.class);
        files.put(FileKind.AUDIO, snapshot(media.openForSnapshot(owner, workId, assetId), MAX_AUDIO));
        if (coverId != null) files.put(FileKind.COVER, DistributionArtwork.prepare(snapshot(covers.open(owner, workId, coverId), DistributionArtwork.MAX_BYTES).bytes(), null));
        var recording = recording(work, asset, coverId, titleFallbackTasks(owner, work, List.of(asset)));
        return insertOrder(owner, requestKey, recording, platforms, acceptedTerms, selected, files);
    }

    /** The loopback fixture copies the already-authorized playback bytes into the isolated order. */
    public DistributionOrder createPreviewCopy(String owner, String requestKey, Recording recording, List<String> platformIds,
                                               String acceptedTerms, Long revision, InputStream audio, InputStream cover) throws IOException {
        if (!simulation) conflict();
        var selected = selectedPlatforms(platformIds);
        var previous = repository.findRequest(owner, requestKey);
        if (previous.isPresent()) return sameRequest(previous.get(), recording.workId(), recording.assetId(), selected);
        var platforms = orderPlatforms(selected, acceptedTerms, revision, catalog());

        var files = new EnumMap<FileKind, Binary>(FileKind.class);
        byte[] audioBytes = bounded(audio, MAX_AUDIO);
        files.put(FileKind.AUDIO, new Binary(previewAudioAttachment(audioBytes), audioBytes));
        if ((cover == null) != (recording.coverId() == null)) invalid("封面与所选录音资料不一致。");
        if (cover != null) {
            byte[] coverBytes = bounded(cover, DistributionArtwork.MAX_BYTES);
            files.put(FileKind.COVER, DistributionArtwork.prepare(coverBytes, null));
        }
        return insertOrder(owner, requestKey, recording, platforms, acceptedTerms, selected, files);
    }

    private static Set<String> selectedPlatforms(List<String> platformIds) {
        var selected = new HashSet<>(platformIds);
        if (selected.isEmpty() || selected.size() != platformIds.size()) invalid("请选择至少一个发行平台。");
        return selected;
    }

    private List<Platform> orderPlatforms(Set<String> selected, String acceptedTerms, Long revision, Catalog catalog) {
        if (catalog.revision() != (revision == null ? 0L : revision)) throw DistributionChannels.stale();
        var platforms = catalog.platforms().stream().filter(offer -> selected.contains(offer.id()))
                .map(offer -> new Platform(offer.id(), offer.priceMinor(), Progress.WAITING_REVIEW, null, null, offer.usdPriceMinor())).toList();
        if (platforms.size() != selected.size() || !catalog.paymentTermsVersion().equals(acceptedTerms)) invalid("请核对平台及服务说明。");
        return platforms;
    }

    private DistributionOrder insertOrder(String owner, String requestKey, Recording recording, List<Platform> platforms,
                                          String acceptedTerms, Set<String> selected, EnumMap<FileKind, Binary> files) {
        var now = clock.instant();
        var cover = files.get(FileKind.COVER);
        var order = new DistributionOrder(UUID.randomUUID().toString(), 0, recording,
                platforms, baseCatalog.currency(), platforms.stream().mapToInt(Platform::priceMinor).sum(), Payment.PENDING, Review.DRAFT,
                acceptedTerms, Draft.initial(recording.title()), cover == null ? null : cover.attachment(),
                null, null, List.of(new Event("CREATED", now)), now);
        return sameRequest(repository.insertOrRead(owner, requestKey, order, files), recording.workId(), recording.assetId(), selected);
    }

    public DistributionOrder get(String owner, String id) {
        return repository.find(owner, id).orElseThrow(() -> missing("发行申请不存在。"));
    }

    public List<DistributionOrder> list(String owner, int page) {
        return repository.list(owner, page);
    }

    public Binary file(String owner, String id, FileKind kind) {
        return repository.file(owner, id, kind).orElseThrow(() -> missing("发行文件不存在。"));
    }

    public DistributionOrder simulatePayment(String owner, String id) {
        if (!simulation) conflict();
        return transitionPayment(owner, id, Payment.SIMULATED_PAID, "SIMULATED_PAID");
    }

    public DistributionOrder cancelPayment(String owner, String id) {
        if (!simulation) conflict();
        return cancelUnpaidOrder(owner, id);
    }

    public DistributionOrder cancelUnpaidOrder(String owner, String id) {
        return transitionPayment(owner, id, Payment.CANCELLED, "CANCELLED");
    }

    /** Called inside the verified payment transaction. A revision conflict rolls back and retries settlement. */
    public void recordVerifiedPayment(String owner, String id, Payment payment) {
        if (simulation || !Set.of(Payment.PAID, Payment.FAILED, Payment.EXPIRED,
                Payment.PARTIALLY_REFUNDED, Payment.REFUNDED).contains(payment)) conflict();
        var before = get(owner, id);
        if (before.payment() == payment) return;
        var next = changed(before, payment, before.review(), before.draft(), before.cover(), before.evidence(), payment.name());
        saveChange(owner, next, null, null);
    }

    public void recordVerifiedRefunds(String owner, String id, Payment payment, Set<String> refundedPlatforms,
                                      boolean fullyAllocated) {
        var before = get(owner, id);
        var platforms = before.platforms().stream().map(platform ->
                platform.withRefunded(refundedPlatforms.contains(platform.id()))).toList();
        if (before.payment() == payment && before.refundsAllocated() == fullyAllocated
                && before.platforms().equals(platforms)) return;
        var events = new ArrayList<>(before.events());
        events.add(new Event(before.payment() == payment ? "REFUND_ALLOCATION_UPDATED" : payment.name(), clock.instant()));
        var updated = new DistributionOrder(before.id(), before.revision() + 1, before.recording(), platforms,
                before.currency(), before.totalMinor(), payment, before.review(), before.paymentTermsVersion(),
                before.draft(), before.cover(), before.evidence(), before.reviewNote(), List.copyOf(events),
                before.createdAt(), fullyAllocated);
        saveChange(owner, updated, null, null);
    }

    private DistributionOrder transitionPayment(String owner, String id, Payment payment, String event) {
        var before = get(owner, id);
        if (before.payment() == payment) return before;
        if (before.payment() != Payment.PENDING) conflict();
        var next = changed(before, payment, before.review(), before.draft(), before.cover(), before.evidence(), event);
        if (repository.update(owner, next, null, null)) return next;
        var actual = get(owner, id);
        if (actual.payment() != payment) conflict();
        return actual;
    }

    public DistributionOrder save(String owner, String id, long revision, Draft draft) {
        var before = get(owner, id);
        checkEditable(before, revision);
        validate(draft, before.platforms());
        return saveChange(owner, changed(before, before.payment(), before.review(), draft.withFixedAiUses(), before.cover(),
                before.evidence(), null), null, null);
    }

    public DistributionOrder upload(String owner, String id, long revision, FileKind kind, InputStream input) throws IOException {
        var before = get(owner, id);
        checkEditable(before, revision);
        if (kind == FileKind.AUDIO) invalid("录音版本已锁定。");
        byte[] bytes = bounded(input, kind == FileKind.COVER ? DistributionArtwork.MAX_BYTES : MAX_ATTACHMENT);
        if (kind == FileKind.COVER) {
            var prepared = DistributionArtwork.prepare(bytes, null);
            return saveChange(owner, changed(before, before.payment(), before.review(), before.draft(), prepared.attachment(),
                    before.evidence(), null), kind, prepared);
        }
        var attachment = attachment(kind, bytes);
        return saveChange(owner, changed(before, before.payment(), before.review(), before.draft(),
                kind == FileKind.COVER ? attachment : before.cover(),
                kind == FileKind.EVIDENCE ? attachment : before.evidence(), null), kind, new Binary(attachment, bytes));
    }

    public DistributionOrder requireEditable(String owner, String id, long revision) {
        var order = get(owner, id);
        checkEditable(order, revision);
        return order;
    }

    /** Prepare before moderation, retaining the source without replacing the approved cover. */
    public Binary prepareCoverUpload(String owner, String id, long revision, InputStream input, DistributionArtwork.Crop crop) throws IOException {
        requireEditable(owner, id, revision);
        var prepared = DistributionArtwork.prepare(bounded(input, DistributionArtwork.MAX_BYTES), crop);
        repository.rememberCoverSource(owner, id, prepared);
        return prepared;
    }

    public DistributionOrder uploadPreparedCover(String owner, String id, long revision, InputStream input) throws IOException {
        var before = requireEditable(owner, id, revision);
        byte[] bytes = bounded(input, DistributionArtwork.MAX_BYTES);
        var info = DistributionArtwork.inspect(bytes);
        var attachment = new Attachment("cover-" + info.width() + "x" + info.height() + (info.type().equals("image/jpeg") ? ".jpg" : ".png"),
                info.type(), info.width(), info.height());
        return saveChange(owner, changed(before, before.payment(), before.review(), before.draft(), attachment, before.evidence(), null),
                FileKind.COVER, new Binary(attachment, bytes));
    }

    public DistributionOrder submit(String owner, String id, long revision) {
        var before = get(owner, id);
        if (before.review() == Review.SUBMITTED && before.revision() == revision + 1) return before;
        checkEditable(before, revision);
        var draft = before.draft();
        boolean operatorArtwork = before.cover() == null || blank(draft.coverRights()) || OPERATOR_ARTWORK.equals(draft.coverRights());
        if (operatorArtwork) draft = draft.withArtwork(OPERATOR_ARTWORK, false);
        validate(draft, before.platforms());
        if (!"male".equals(draft.applicantGender()) && !"female".equals(draft.applicantGender()))
            invalid("请选择申请人性别。");
        if (Boolean.TRUE.equals(draft.hasArtistProfiles()) && draft.artistProfileUrls().values().stream().allMatch(String::isBlank))
            invalid("请选择至少一个已选发行平台并填写艺人主页链接。");
        if (blank(draft.title(), draft.artist(), draft.language(), draft.genre(), draft.applicant(), draft.email(),
                draft.country(), draft.rights(), draft.recordingOwner(), draft.compositionOwner())
                || !baseCatalog.authorizationVersion().equals(draft.authorizationVersion()))
            invalid("请补全发行资料并确认授权声明。");
        if ((!"owned".equals(draft.rights()) || "licensed".equals(draft.coverRights())) && before.evidence() == null)
            invalid("请上传授权证明。");
        var next = changed(before, before.payment(), Review.SUBMITTED, draft.withFixedAiUses(),
                operatorArtwork ? null : before.cover(), before.evidence(), "SUBMITTED");
        if (repository.update(owner, next, null, null)) return next;
        var actual = get(owner, id);
        if (actual.review() != Review.SUBMITTED || actual.revision() != revision + 1) conflict();
        return actual;
    }

    public DistributionRepository.TodoCounts todoCounts() { return repository.todoCounts(); }

    public DistributionRepository.FailedDeliveryPage failedDeliveries(int page) {
        return repository.failedDeliveries(page);
    }

    public DistributionRepository.QueuePage reviewQueue(DistributionRepository.QueueFilter filter, int page) {
        return repository.reviewQueue(filter, page);
    }

    public List<DistributionRepository.Audit> reviewHistory(DistributionOrder order) {
        return repository.reviewHistory(order.id(), order.revision());
    }

    public Optional<DistributionRepository.PreviousSubmission> previousSubmission(DistributionOrder submission) {
        return repository.previousSubmission(submission.id(), submission.revision());
    }

    public record ReviewView(String owner, DistributionOrder current, DistributionOrder submission) {
        public boolean artworkPending() {
            return submission != null && awaitingArtwork(current);
        }

        public boolean artworkConfirmed() { return hasEvent(current, COVER_CONFIRMED); }
    }

    public record DeliveryMaterials(DistributionOrder submission, Platform platform, String owner, DistributionOrder current) {
        public Draft deliveryDraft() { return hasEvent(current, COVER_CONFIRMED) ? current.draft() : submission.draft(); }
    }

    public enum ArtworkSource { SUBMITTED_CROP, SUBMISSION, WORK, UPLOAD, FINAL }

    public static boolean awaitingArtwork(DistributionOrder order) {
        return (order.review() == Review.SUBMITTED || order.review() == Review.APPROVED)
                && hasEvent(order, COVER_REVIEW_REQUIRED) && !hasEvent(order, COVER_CONFIRMED);
    }

    private static boolean hasEvent(DistributionOrder order, String event) {
        return order.events().stream().anyMatch(item -> event.equals(item.type()));
    }

    public Binary reviewArtwork(String id, long submissionRevision, ArtworkSource source) {
        var view = previewReviewDetail(id);
        if (view.submission() == null || view.submission().revision() != submissionRevision) conflict();
        return artworkSource(view, source);
    }

    private Binary artworkSource(ReviewView view, ArtworkSource source) {
        var order = view.current();
        return switch (source) {
            case SUBMITTED_CROP, SUBMISSION -> {
                var cover = repository.previewReviewFile(order.id(), view.submission().revision(), FileKind.COVER)
                        .orElseThrow(() -> missing("用户未提交封面。"));
                yield source == ArtworkSource.SUBMISSION ? repository.coverSource(order.id(), cover.bytes()).orElse(cover) : cover;
            }
            case WORK -> {
                var work = order.recording().workId();
                var cover = order.recording().coverId();
                if (cover == null) throw missing("作品暂无可选封面，可上传新图。");
                var original = snapshot(covers.open(view.owner(), work, cover), DistributionArtwork.MAX_BYTES);
                var info = DistributionArtwork.inspect(original.bytes());
                yield new Binary(new Attachment("work-cover", info.type(), info.width(), info.height()), original.bytes());
            }
            case FINAL -> {
                if (!view.artworkConfirmed()) throw missing("发行封面尚未确认。");
                yield file(view.owner(), order.id(), FileKind.COVER);
            }
            case UPLOAD -> throw missing("请选择要上传的封面。");
        };
    }

    public ReviewView confirmArtwork(String staff, String id, long revision, long submissionRevision,
                                     ArtworkSource source, String rights, boolean ai, InputStream upload,
                                     DistributionArtwork.Crop crop) throws IOException {
        var view = previewReviewDetail(id);
        var order = view.current();
        if (!editablePayment(order) || order.review() != Review.APPROVED || order.revision() != revision
                || !view.artworkPending() || view.submission().revision() != submissionRevision) conflict();
        if (!ARTWORK_RIGHTS.contains(rights) || source == ArtworkSource.FINAL
                || ((upload != null) != (source == ArtworkSource.UPLOAD))) invalid("请核对封面及权利来源。");
        var candidate = upload == null ? artworkSource(view, source) : null;
        byte[] original = candidate == null ? bounded(upload, DistributionArtwork.MAX_BYTES) : candidate.bytes();
        var info = DistributionArtwork.inspect(original);
        boolean keepCrop = source == ArtworkSource.SUBMITTED_CROP && crop == null && info.ready()
                && "image/jpeg".equals(info.type());
        var prepared = keepCrop ? candidate : DistributionArtwork.prepare(original, crop);
        var events = new ArrayList<>(order.events());
        events.add(new Event(COVER_CONFIRMED, clock.instant()));
        var next = new DistributionOrder(order.id(), order.revision() + 1, order.recording(), order.platforms(),
                order.currency(), order.totalMinor(), order.payment(), order.review(), order.paymentTermsVersion(),
                order.draft().withArtwork(rights, ai), prepared.attachment(), order.evidence(), order.reviewNote(),
                List.copyOf(events), order.createdAt(), order.refundsAllocated());
        var action = new DistributionRepository.Action(staff, COVER_CONFIRMED, null, source.name(), null, null,
                null, null, clock.instant(), null);
        if (!repository.updateReview(view.owner(), next, action, prepared)) conflict();
        return new ReviewView(view.owner(), next, view.submission());
    }

    public DeliveryMaterials deliveryMaterials(String id, String platformId, long submissionRevision) {
        var entry = previewEntry(id);
        var order = entry.order();
        if (!editablePayment(order) || order.review() != Review.APPROVED
                || entry.submission() == null || entry.submission().revision() != submissionRevision) conflict();
        requireArtworkReady(entry);
        return new DeliveryMaterials(entry.submission(), activeDeliveryPlatform(order, platformId), entry.owner(), order);
    }

    public Optional<Binary> deliveryFile(DeliveryMaterials materials, FileKind kind) {
        var snapshot = materials.submission();
        if (kind == FileKind.COVER && hasEvent(materials.current(), COVER_CONFIRMED))
            return Optional.of(file(materials.owner(), snapshot.id(), kind));
        return repository.previewReviewFile(snapshot.id(), snapshot.revision(), kind);
    }

    public ReviewView previewReviewDetail(String id) {
        var entry = previewEntry(id);
        return new ReviewView(entry.owner(), entry.order(), entry.submission());
    }

    public Binary previewReviewFile(String id, long submission, FileKind kind) {
        var entry = previewEntry(id);
        if (entry.submission() == null) throw missing("发行资料尚未提交。");
        if (entry.submission().revision() != submission) conflict();
        return repository.previewReviewFile(id, submission, kind).orElseThrow(() -> missing("发行文件不存在。"));
    }

    public Binary comparisonFile(String id, long currentRevision, FileKind kind) {
        var submission = previewEntry(id).submission();
        if (submission == null || submission.revision() != currentRevision) conflict();
        if (kind == FileKind.AUDIO) invalid("补件对比仅提供历史封面和授权证明。");
        return previousSubmission(submission).flatMap(previous ->
                repository.previewReviewFile(id, previous.order().revision(), kind))
                .orElseThrow(() -> missing("上次提交的文件不存在。"));
    }

    public ReviewView previewReview(String staff, String id, long revision, Review decision, String note,
                                    DistributionReview.Details details) {
        var entry = previewEntry(id);
        var order = entry.order();
        if (!editablePayment(order) || order.revision() != revision || order.review() != Review.SUBMITTED) conflict();
        if (!Set.of(Review.APPROVED, Review.NEEDS_CHANGES, Review.REJECTED).contains(decision)) invalid("审核结论无效。");
        String explanation = note == null ? "" : note.strip();
        if (decision != Review.APPROVED && explanation.isEmpty()) invalid("请填写处理原因。");
        var required = java.util.EnumSet.allOf(DistributionReview.Check.class);
        if (entry.submission() != null && hasEvent(entry.submission(), COVER_REVIEW_REQUIRED))
            required.remove(DistributionReview.Check.COVER);
        if (decision == Review.APPROVED && !details.checks().containsAll(required))
            invalid("请完成所有资料检查项。");
        if (decision == Review.NEEDS_CHANGES && details.returnReasons().isEmpty()) invalid("请至少选择一项退补原因。");
        var reviewDetails = new DistributionReview.Details(details.checks(),
                decision == Review.NEEDS_CHANGES ? details.returnReasons() : List.of(), details.internalNote(), null);
        var platforms = decision == Review.APPROVED ? order.platforms().stream()
                .map(platform -> platform.refunded() ? platform : platform.withProgress(Progress.CHECKING, "", "")).toList()
                : order.platforms();
        var changed = previewUpdate(order, platforms, decision, explanation, decision.name());
        return saveReview(entry, changed,
                new DistributionRepository.Action(staff, decision.name(), null, explanation, null, null, null,
                        null, clock.instant(), reviewDetails));
    }

    public ReviewView previewPlatform(String staff, String id, long revision, String platformId, Progress progress,
                                      String note, String url, String recipient, String receipt, Instant sentAt,
                                      String internalNote, DistributionReview.Failure failure) {
        var entry = previewEntry(id);
        var order = entry.order();
        if (!editablePayment(order) || order.revision() != revision || order.review() != Review.APPROVED) conflict();
        var platform = activeDeliveryPlatform(order, platformId);
        boolean permitted = switch (progress) {
            case DELIVERED -> platform.progress() == Progress.CHECKING;
            case LIVE -> platform.progress() == Progress.DELIVERED;
            case FAILED -> platform.progress() == Progress.CHECKING || platform.progress() == Progress.DELIVERED;
            case CHECKING -> platform.progress() == Progress.FAILED;
            default -> false;
        };
        if (!permitted) conflict();
        String explanation = note == null ? "" : note.strip();
        if (progress == Progress.FAILED && explanation.isEmpty()) invalid("请填写平台失败原因。");
        String link = progress == Progress.LIVE ? safeReleaseLink(url) : "";
        String recipientEmail = recipient == null ? "" : recipient.strip();
        if (progress == Progress.DELIVERED) {
            requireArtworkReady(entry);
            if (recipientEmail.length() > 320 || !EMAIL.matcher(recipientEmail).matches()
                    || recipientEmail.chars().anyMatch(Character::isISOControl))
                invalid("请填写有效的投递收件邮箱。");
        } else {
            recipientEmail = "";
        }
        Instant actualSentAt = null;
        if (progress == Progress.DELIVERED) {
            var now = clock.instant();
            actualSentAt = sentAt == null ? now : sentAt;
            if (actualSentAt.isAfter(now) || actualSentAt.isBefore(order.createdAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)))
                invalid("发送时间须介于下单后和当前时间之间。");
        }
        String reference = receiptReference(receipt);
        var next = order.platforms().stream().map(item -> item.id().equals(platformId)
                ? item.withProgress(progress, explanation, link) : item).toList();
        var changed = previewUpdate(order, next, order.review(), order.reviewNote(), progress.name());
        var cause = progress == Progress.FAILED
                ? (failure == null ? DistributionReview.Failure.OTHER : failure) : null;
        return saveReview(entry, changed, new DistributionRepository.Action(staff, progress.name(), platformId,
                explanation, link, recipientEmail, reference, actualSentAt, clock.instant(),
                new DistributionReview.Details(null, null, internalNote, cause)));
    }

    public ReviewView recordDeliveryReceipt(String staff, String id, long revision, String platformId,
                                           String receipt, String internalNote) {
        var entry = previewEntry(id);
        var order = entry.order();
        if (!editablePayment(order) || order.revision() != revision || order.review() != Review.APPROVED) conflict();
        var progress = activeDeliveryPlatform(order, platformId).progress();
        if (progress != Progress.DELIVERED && progress != Progress.LIVE) conflict();
        String reference = receiptReference(receipt);
        if (reference.isEmpty()) invalid("请填写平台回执。");
        var changed = previewUpdate(order, order.platforms(), order.review(), order.reviewNote(), null);
        return saveReview(entry, changed, new DistributionRepository.Action(staff, "RECEIPT", platformId,
                null, null, null, reference, null, clock.instant(),
                new DistributionReview.Details(null, null, internalNote, null)));
    }

    private static void requireArtworkReady(DistributionRepository.ReviewEntry entry) {
        if (new ReviewView(entry.owner(), entry.order(), entry.submission()).artworkPending())
            throw new DomainException("INVALID_DISTRIBUTION_COVER", "请先确认最终发行封面。");
    }

    private static Platform activeDeliveryPlatform(DistributionOrder order, String id) {
        var platform = order.platforms().stream().filter(item -> item.id().equals(id)).findFirst()
                .orElseThrow(() -> missing("发行平台不存在。"));
        if (platform.refunded()) invalid("这个发行渠道已退款。");
        return platform;
    }

    private static String receiptReference(String receipt) {
        String reference = receipt == null ? "" : receipt.strip();
        if (reference.length() > 300 || reference.chars().anyMatch(Character::isISOControl)) invalid("请核对平台回执。");
        return reference;
    }

    private ReviewView saveReview(DistributionRepository.ReviewEntry before, DistributionOrder changed,
                                  DistributionRepository.Action action) {
        if (!repository.updateReview(before.owner(), changed, action, null)) conflict();
        return new ReviewView(before.owner(), changed, before.submission());
    }

    private static String safeReleaseLink(String url) {
        try {
            var link = java.net.URI.create(url == null ? "" : url.strip());
            if ("https".equalsIgnoreCase(link.getScheme()) && link.getHost() != null && link.getUserInfo() == null)
                return link.toString();
        } catch (IllegalArgumentException ignored) { }
        throw new DomainException("INVALID_DISTRIBUTION", "请提供有效的 HTTPS 上架链接。");
    }

    private DistributionRepository.ReviewEntry previewEntry(String id) {
        return repository.previewReviewEntry(id).orElseThrow(() -> missing("发行申请不存在。"));
    }

    private DistributionOrder previewUpdate(DistributionOrder before, List<Platform> platforms, Review review,
                                            String note, String event) {
        var events = new ArrayList<>(before.events());
        if (event != null) events.add(new Event(event, clock.instant()));
        return new DistributionOrder(before.id(), before.revision() + 1, before.recording(), platforms, before.currency(),
                before.totalMinor(), before.payment(), review, before.paymentTermsVersion(), before.draft(), before.cover(),
                before.evidence(), note, List.copyOf(events), before.createdAt(), before.refundsAllocated());
    }

    private DistributionOrder saveChange(String owner, DistributionOrder next, FileKind kind, Binary file) {
        if (!repository.update(owner, next, kind, file)) conflict();
        return next;
    }

    private DistributionOrder changed(DistributionOrder order, Payment payment, Review review, Draft draft,
                                      Attachment cover, Attachment evidence, String event) {
        var events = new ArrayList<>(order.events());
        if ("SUBMITTED".equals(event)) events.add(new Event(COVER_REVIEW_REQUIRED, clock.instant()));
        if (event != null) events.add(new Event(event, clock.instant()));
        return new DistributionOrder(order.id(), order.revision()+1, order.recording(), order.platforms(), order.currency(),
                order.totalMinor(), payment, review, order.paymentTermsVersion(), draft, cover, evidence,
                review == Review.NEEDS_CHANGES ? order.reviewNote() : null, List.copyOf(events), order.createdAt(), order.refundsAllocated());
    }

    private List<GenerationApi.Task> titleFallbackTasks(String owner, WorkApi.Work work, List<MediaApi.Asset> assets) {
        return assets.stream().anyMatch(asset -> savedTitle(work, asset) == null)
                ? generations.list(owner, work.id()) : List.of();
    }

    private static String savedTitle(WorkApi.Work work, MediaApi.Asset asset) {
        if (asset.finalizedTitle() != null && !asset.finalizedTitle().isBlank()) return asset.finalizedTitle();
        return work.title() == null || work.title().isBlank() ? null : work.title();
    }

    private static Recording recording(WorkApi.Work work, MediaApi.Asset asset, String cover, List<GenerationApi.Task> tasks) {
        String title = savedTitle(work, asset);
        if (title == null) {
            title = tasks.stream()
                    .filter(task -> asset.generationTaskId() == null
                            ? asset.id().equals(task.assetId()) : task.id().equals(asset.generationTaskId()))
                    .map(GenerationApi.Task::title)
                    .filter(candidate -> candidate != null && !candidate.isBlank())
                    .findFirst().orElse("未命名歌曲");
        }
        return new Recording(work.id(), asset.id(), title, asset.versionNumber(), cover);
    }

    private static boolean eligible(MediaApi.Asset asset) {
        return "GENERATED".equals(asset.origin()) && asset.byteSize() > 0 && !asset.awaitingFinalization();
    }

    private static DistributionOrder sameRequest(DistributionOrder order, String work, String asset, Set<String> platforms) {
        if (!order.recording().workId().equals(work) || !order.recording().assetId().equals(asset)
                || !new HashSet<>(order.platforms().stream().map(Platform::id).toList()).equals(platforms)) conflict();
        return order;
    }

    private boolean editablePayment(DistributionOrder order) {
        return simulation ? order.payment() == Payment.SIMULATED_PAID
                : order.payment() == Payment.PAID || order.payment() == Payment.PARTIALLY_REFUNDED && order.refundsAllocated();
    }

    private void checkEditable(DistributionOrder order, long revision) {
        if (!editablePayment(order) || (order.review() != Review.DRAFT && order.review() != Review.NEEDS_CHANGES)
                || order.revision() != revision) conflict();
    }

    private void validate(Draft draft, List<Platform> platforms) {
        for (String value : Arrays.asList(draft.title(), draft.artist(), draft.language(), draft.genre(), draft.lyricist(),
                draft.composer(), draft.applicant(), draft.email(), draft.country(), draft.rights(), draft.coverRights(),
                draft.recordingOwner(), draft.compositionOwner(), draft.authorizationVersion(), draft.requestedDate())) {
            if (value != null && (value.length() > 200 || value.chars().anyMatch(Character::isISOControl))) invalid("请核对资料长度。");
        }
        if (!blank(draft.email()) && !EMAIL.matcher(draft.email()).matches()) invalid("请输入有效的邮箱地址。");
        if (!blank(draft.requestedDate())) {
            try { LocalDate.parse(draft.requestedDate()); }
            catch (DateTimeParseException error) { invalid("请输入有效的期望发行日。"); }
        }
        checkOption(draft.rights(), Set.of("owned", "licensed", "cover"));
        checkOption(draft.coverRights(), Set.of("owned", "licensed", OPERATOR_ARTWORK));
        checkOption(draft.applicantGender(), Set.of("male", "female", "other", "undisclosed"));
        for (var link : draft.artistProfileUrls().entrySet()) {
            if (platforms.stream().noneMatch(platform -> platform.id().equals(link.getKey())))
                invalid("艺人主页仅可填写本单所选的发行平台。");
            if (link.getValue().length() > 2048 || (!link.getValue().isBlank() && !validArtistProfileUrl(link.getValue())))
                invalid("请输入完整的艺人主页链接，以 https:// 或 http:// 开头。");
        }
        checkOption(draft.authorizationVersion(), Set.of(baseCatalog.authorizationVersion()));
        if (draft.aiUses() == null || draft.aiUses().size() > AI_USES.size()
                || draft.aiUses().stream().anyMatch(value -> value == null || !AI_USES.contains(value))) invalid("请选择有效的 AI 参与项。");
    }

    private static boolean validArtistProfileUrl(String value) {
        try {
            var url = URI.create(value);
            return ("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))
                    && url.getHost() != null && url.getUserInfo() == null && url.getPort() <= 65535;
        } catch (IllegalArgumentException invalidUri) {
            return false;
        }
    }

    private static void checkOption(String value, Set<String> options) {
        if (!blank(value) && !options.contains(value)) invalid("请选择有效的资料选项。");
    }

    private static boolean blank(String... values) {
        return Arrays.stream(values).anyMatch(value -> value == null || value.isBlank());
    }

    private static Binary snapshot(MediaApi.Content content, int limit) {
        if (content.size() > limit) invalid("录音或封面超过发行文件大小限制。");
        try (var stream = content.source().open()) {
            byte[] bytes = bounded(stream, limit);
            if (bytes.length != content.size()) invalid("录音或封面读取不完整，请重试。");
            return new Binary(new Attachment(content.filename(), content.contentType()), bytes);
        } catch (IOException error) {
            throw new DomainException("DISTRIBUTION_MEDIA_UNAVAILABLE", "录音或封面暂时无法读取，请稍后重试。");
        }
    }

    private static byte[] bounded(InputStream stream, int limit) throws IOException {
        byte[] bytes = stream.readNBytes(limit + 1);
        if (bytes.length == 0 || bytes.length > limit) invalid("文件为空或超过大小限制。");
        return bytes;
    }

    private static Attachment attachment(FileKind kind, byte[] bytes) {
        if (startsWith(bytes, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
            return new Attachment(kind == FileKind.COVER ? "cover.png" : "authorization.png", "image/png");
        if (startsWith(bytes, 0xff, 0xd8, 0xff))
            return new Attachment(kind == FileKind.COVER ? "cover.jpg" : "authorization.jpg", "image/jpeg");
        if (kind == FileKind.EVIDENCE && startsWith(bytes, 0x25, 0x50, 0x44, 0x46, 0x2d))
            return new Attachment("authorization.pdf", "application/pdf");
        throw new DomainException("INVALID_DISTRIBUTION", "封面支持 JPG、PNG，授权材料另支持 PDF。");
    }

    private static Attachment previewAudioAttachment(byte[] bytes) {
        if (bytes.length >= 12 && startsWith(bytes, 0x52, 0x49, 0x46, 0x46)
                && bytes[8] == 'W' && bytes[9] == 'A' && bytes[10] == 'V' && bytes[11] == 'E')
            return new Attachment("recording.wav", "audio/wav");
        if (startsWith(bytes, 0x49, 0x44, 0x33)
                || bytes.length >= 4 && Byte.toUnsignedInt(bytes[0]) == 0xff && (bytes[1] & 0xe0) == 0xe0)
            return new Attachment("recording.mp3", "audio/mpeg");
        throw new DomainException("INVALID_DISTRIBUTION", "发行录音支持 MP3 或 WAV。");
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) return false;
        for (int index = 0; index < prefix.length; index++) if (Byte.toUnsignedInt(bytes[index]) != prefix[index]) return false;
        return true;
    }

    private static void invalid(String detail) { throw new DomainException("INVALID_DISTRIBUTION", detail); }
    private static void conflict() { throw new DomainException("DISTRIBUTION_CONFLICT", "发行申请状态已变更，请刷新后重试。"); }
    private static DomainException missing(String detail) { return new DomainException("DISTRIBUTION_NOT_FOUND", detail); }
}
