package com.qingfeng.music.server.moderation;

public interface ImageModerationGateway {
    enum Status { APPROVED, PENDING, REJECTED, SUPERSEDED, PROCESSING }

    enum Kind { PROFILE_AVATAR, PROFILE_COVER, SONG_COVER, DISTRIBUTION_COVER, ALBUM_COVER }

    record Result(Status status, String requestId, String labels, String errorCode, boolean retryable) {
        public Result(Status status, String requestId, String labels) { this(status, requestId, labels, null, false); }
    }

    Result check(Kind kind, byte[] image, String mediaType);
}
