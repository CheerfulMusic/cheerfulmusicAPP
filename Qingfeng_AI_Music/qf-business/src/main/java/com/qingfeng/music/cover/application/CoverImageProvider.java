package com.qingfeng.music.cover.application;

import java.io.IOException;

/** Text-to-image provider for automatic song covers. */
public interface CoverImageProvider {
    String generate(String prompt) throws IOException, InterruptedException;
    default String edit(byte[] image, String prompt) throws IOException, InterruptedException {
        throw new Rejected(501);
    }

    /** The provider explicitly rejected the request. Transport failures leave the outcome unknown. */
    final class Rejected extends IOException {
        private final int status;
        private final String providerCode;
        private final java.time.Duration retryAfter;

        public Rejected(int status) {
            this(status, "", null);
        }

        public Rejected(int status, String providerCode, java.time.Duration retryAfter) {
            super("Image request rejected");
            this.status = status;
            this.providerCode = providerCode;
            this.retryAfter = retryAfter;
        }

        public int status() { return status; }
        public String providerCode() { return providerCode; }
        public java.time.Duration retryAfter() { return retryAfter; }
        public boolean temporaryLimit() {
            return status == 429 && java.util.Set.of("ModelAccountIpmRateLimitExceeded",
                "ModelAccountRpmRateLimitExceeded", "APIAccountRpmRateLimitExceeded",
                "ModelAccountConcurrentRequestsLimitExceeded", "RateLimitExceeded.EndpointRPMExceeded",
                "RequestBurstTooFast", "ServerOverloaded", "AccountRateLimitExceeded").contains(providerCode);
        }
        public boolean accountLimit() {
            return status == 429 && java.util.Set.of("AccountQuotaExceeded", "SetLimitExceeded",
                "QuotaExceeded", "ModelAccountTpdRateLimitExceeded").contains(providerCode);
        }
    }
}
