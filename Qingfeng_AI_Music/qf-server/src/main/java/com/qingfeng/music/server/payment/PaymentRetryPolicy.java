package com.qingfeng.music.server.payment;

/** Only known transport/provider outages receive the longer, bounded recovery window. */
final class PaymentRetryPolicy {
    private PaymentRetryPolicy() {}
    static boolean transientFailure(Throwable failure) {
        for(int depth=0;failure!=null && depth<16;depth++,failure=failure.getCause()) {
            if(failure instanceof StripeCheckoutGateway.StripeRemoteException stripe)
                return stripe.statusCode()==0 || retryStatus(stripe.statusCode());
            if(failure instanceof PayPalCheckoutGateway.ProviderHttpException paypal)
                return retryStatus(paypal.status);
            if(failure instanceof PayPalCheckoutGateway.ProviderBusy
                || failure instanceof java.io.IOException
                || failure instanceof InterruptedException
                || failure instanceof org.springframework.dao.TransientDataAccessException)return true;
        }
        return false;
    }
    private static boolean retryStatus(int status) {
        return status==408 || status==429 || status>=500 && status<=599;
    }
}
