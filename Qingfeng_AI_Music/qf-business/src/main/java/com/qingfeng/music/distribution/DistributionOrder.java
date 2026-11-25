package com.qingfeng.music.distribution;

import java.time.Instant;
import java.util.List;

public record DistributionOrder(String id, long revision, Recording recording, List<Platform> platforms,
                                String currency, int totalMinor, Payment payment, Review review,
                                String paymentTermsVersion, Draft draft, Attachment cover, Attachment evidence,
                                String reviewNote, List<Event> events, Instant createdAt) {
    public enum Payment { PENDING, SIMULATED_PAID, CANCELLED, PAID, FAILED, EXPIRED, PARTIALLY_REFUNDED, REFUNDED }
    public enum Review { DRAFT, SUBMITTED, NEEDS_CHANGES, APPROVED, REJECTED }
    public enum Progress { WAITING_REVIEW, CHECKING, DELIVERED, LIVE, FAILED }
    public enum FileKind { AUDIO, COVER, EVIDENCE }

    public record Recording(String workId, String assetId, String title, Integer version, String coverId) {}
    public record Platform(String id, int priceMinor, Progress progress, String note, String url) {}
    public record Attachment(String name, String contentType) {}
    public record Event(String type, Instant at) {}
    public record Draft(String title, String artist, String language, String genre, String lyricist, String composer,
                        Boolean explicit, String requestedDate, String applicant, String email, String country,
                        String rights, String coverRights, String recordingOwner, String compositionOwner,
                        List<String> aiUses, String authorizationVersion) {
        public static Draft initial(String title) {
            return new Draft(title, "", "", "", "", "", null, "", "", "", "",
                    "", "", "", "", List.of(), "");
        }
    }
}
