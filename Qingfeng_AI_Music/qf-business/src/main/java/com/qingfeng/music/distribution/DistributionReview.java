package com.qingfeng.music.distribution;

import java.util.List;

public final class DistributionReview {
    private DistributionReview() {}

    public enum Check { AUDIO, COVER, CREDITS, RIGHTS, AI_DISCLOSURE }
    public enum ReturnReason { AUDIO, COVER, METADATA, ARTIST_PROFILE, RIGHTS, AI_DISCLOSURE, OTHER }
    public enum Failure { EMAIL_SEND_FAILED, PLATFORM_REJECTED, NO_RESPONSE, OTHER }

    public record Details(List<Check> checks, List<ReturnReason> returnReasons, String internalNote, Failure failure) {
        public Details {
            checks = checks == null ? List.of() : checks.stream().distinct().toList();
            returnReasons = returnReasons == null ? List.of() : returnReasons.stream().distinct().toList();
            internalNote = internalNote == null ? "" : internalNote.strip();
        }
    }
}
