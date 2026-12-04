package com.qingfeng.music.distribution;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static com.qingfeng.music.distribution.DistributionOrder.*;

public interface DistributionRepository {
    record Binary(Attachment attachment, byte[] bytes, byte[] original) {
        public Binary(Attachment attachment, byte[] bytes) { this(attachment, bytes, null); }
    }
    void rememberCoverSource(String owner, String id, Binary cover);
    Optional<Binary> coverSource(String id, byte[] cover);
    record ReviewEntry(String owner, DistributionOrder order, DistributionOrder submission) {}
    record PreviousSubmission(DistributionOrder order, boolean coverChanged, boolean evidenceChanged) {}

    record QueueFilter(String query, String stage, String platform) {}
    record QueueItem(String owner, DistributionOrder order, String submittedTitle, String stage) {}
    record QueuePage(List<QueueItem> items, boolean hasMore) {}
    record TodoCounts(Map<String, Long> queues, long failedDeliveries) {}
    record FailedDelivery(String orderId, String title, String platform, String reason, Instant failedAt) {}
    record FailedDeliveryPage(List<FailedDelivery> items, boolean hasMore) {}
    record Action(String staff, String type, String platform, String note, String url, String recipient, String receipt,
                  Instant sentAt, Instant at, DistributionReview.Details details) {}
    record Audit(long revision, Instant at, String staff, String operator, String type, String platform,
                 String note, String url, String recipient, String receipt, Instant sentAt, DistributionReview.Details details) {}

    QueuePage reviewQueue(QueueFilter filter, int page);
    TodoCounts todoCounts();
    FailedDeliveryPage failedDeliveries(int page);
    List<Audit> reviewHistory(String id, long revision);
    Optional<ReviewEntry> previewReviewEntry(String id);
    Optional<PreviousSubmission> previousSubmission(String id, long currentRevision);
    Optional<Binary> previewReviewFile(String id, long submission, FileKind kind);
    boolean updateReview(String owner, DistributionOrder order, Action action, Binary cover);

    Optional<DistributionOrder> find(String owner, String id);
    Optional<DistributionOrder> findRequest(String owner, String requestKey);
    List<DistributionOrder> list(String owner, int page);
    DistributionOrder insertOrRead(String owner, String requestKey, DistributionOrder order, Map<FileKind, Binary> files);
    boolean update(String owner, DistributionOrder order, FileKind kind, Binary binary);
    Optional<Binary> file(String owner, String id, FileKind kind);
}
