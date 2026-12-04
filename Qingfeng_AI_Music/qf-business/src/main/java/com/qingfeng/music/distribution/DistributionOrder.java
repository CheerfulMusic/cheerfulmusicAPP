package com.qingfeng.music.distribution;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public record DistributionOrder(String id, long revision, Recording recording, List<Platform> platforms,
                                String currency, int totalMinor, Payment payment, Review review,
                                String paymentTermsVersion, Draft draft, Attachment cover, Attachment evidence,
                                String reviewNote, List<Event> events, Instant createdAt, boolean refundsAllocated) {
    public DistributionOrder(String id, long revision, Recording recording, List<Platform> platforms,
                             String currency, int totalMinor, Payment payment, Review review,
                             String paymentTermsVersion, Draft draft, Attachment cover, Attachment evidence,
                             String reviewNote, List<Event> events, Instant createdAt) {
        this(id, revision, recording, platforms, currency, totalMinor, payment, review, paymentTermsVersion,
                draft, cover, evidence, reviewNote, events, createdAt, false);
    }
    public enum Payment { PENDING, SIMULATED_PAID, CANCELLED, PAID, FAILED, EXPIRED, PARTIALLY_REFUNDED, REFUNDED, PAYMENT_REVIEW, FUNDS_LOST }
    public enum Review { DRAFT, SUBMITTED, NEEDS_CHANGES, APPROVED, REJECTED }
    public enum Progress { WAITING_REVIEW, CHECKING, DELIVERED, LIVE, FAILED }
    public enum FileKind { AUDIO, COVER, EVIDENCE }
    public enum WorkbenchStage { PAID_DRAFT, SUBMITTED, NEEDS_CHANGES, TO_DELIVER, APPROVED, REJECTED, PAYMENT_HOLD }

    public WorkbenchStage workbenchStage() {
        boolean funded = hasFundsForDelivery();
        if (review == Review.DRAFT) return funded ? WorkbenchStage.PAID_DRAFT : null;
        if (!funded) return WorkbenchStage.PAYMENT_HOLD;
        if (review == Review.APPROVED && platforms.stream().anyMatch(platform -> !platform.refunded() && platform.progress() == Progress.CHECKING))
            return WorkbenchStage.TO_DELIVER;
        return WorkbenchStage.valueOf(review.name());
    }

    public boolean hasFundsForDelivery() {
        return payment == Payment.PAID || payment == Payment.SIMULATED_PAID
                || payment == Payment.PARTIALLY_REFUNDED && refundsAllocated;
    }

    public record Recording(String workId, String assetId, String title, Integer version, String coverId) {}
    public record Platform(String id, int priceMinor, Progress progress, String note, String url, Integer usdPriceMinor,
                           boolean refunded) {
        public Platform(String id, int priceMinor, Progress progress, String note, String url) {
            this(id, priceMinor, progress, note, url, null, false);
        }
        public Platform(String id, int priceMinor, Progress progress, String note, String url, Integer usdPriceMinor) {
            this(id, priceMinor, progress, note, url, usdPriceMinor, false);
        }

        Platform withProgress(Progress progress, String note, String url) {
            return new Platform(id, priceMinor, progress, note, url, usdPriceMinor, refunded);
        }

        Platform withRefunded(boolean value) {
            return new Platform(id, priceMinor, progress, note, url, usdPriceMinor, value);
        }
    }
    public record Attachment(String name, String contentType, Integer width, Integer height) {
        public Attachment(String name, String contentType) { this(name, contentType, null, null); }
    }
    public record Event(String type, Instant at) {}
    public record Draft(String title, String artist, String language, String genre, String lyricist, String composer,
                        Boolean explicit, String requestedDate, String applicant, String email, String country,
                        String rights, String coverRights, String recordingOwner, String compositionOwner,
                        List<String> aiUses, String authorizationVersion, String applicantGender,
                        Boolean hasArtistProfiles, Map<String, String> artistProfileUrls) {
        private static final List<String> FIXED_AI_USES = List.of("writing", "voice", "production");

        public Draft {
            applicantGender = applicantGender == null ? "" : applicantGender;
            artistProfileUrls = Boolean.TRUE.equals(hasArtistProfiles) && artistProfileUrls != null
                    ? Map.copyOf(artistProfileUrls) : Map.of();
        }

        Draft withFixedAiUses() {
            return withArtwork(coverRights, aiUses != null && aiUses.contains("artwork"));
        }

        Draft withArtwork(String rightsSource, boolean aiArtwork) {
            var uses = new ArrayList<>(FIXED_AI_USES);
            if (aiArtwork) uses.add("artwork");
            return new Draft(title, artist, language, genre, lyricist, composer, explicit, requestedDate, applicant, email,
                    country, rights, rightsSource, recordingOwner, compositionOwner, List.copyOf(uses), authorizationVersion,
                    applicantGender, hasArtistProfiles, artistProfileUrls);
        }

        public static Draft initial(String title) {
            return new Draft(title, "", "", "", "", "", null, "", "", "", "",
                    "", "", "", "", FIXED_AI_USES, "", "", null, Map.of());
        }
    }
}
