package com.qingfeng.music.server.payment;

import tools.jackson.databind.JsonNode;

/** Facts from a wallet-only PaymentIntent retrieved using the bound merchant account. */
record WeChatQrPayment(String id, State state, String qrData) {
    enum State { OPEN, PROCESSING, PAID, CLOSED, FAILED }

    static WeChatQrPayment verify(JsonNode intent, String boundId, String reference, long minor, String currency, boolean live) {
        return verify(intent,boundId,reference,minor,currency,live,"distribution_wechat_qr");
    }

    static WeChatQrPayment verify(JsonNode intent, String boundId, String reference, long minor, String currency, boolean live,String metadataKey) {
        String id = intent.path("id").asString("");
        var methods = intent.path("payment_method_types");
        if (!"payment_intent".equals(intent.path("object").asString("")) || !id.matches("pi_[a-zA-Z0-9_]{1,124}")
                || boundId != null && !boundId.equals(id)
                || !reference.equals(intent.path("metadata").path(metadataKey).asString(""))
                || !intent.path("livemode").isBoolean() || live != intent.path("livemode").asBoolean()
                || !intent.path("amount").isIntegralNumber() || minor != intent.path("amount").asLong()
                || !currency.equalsIgnoreCase(intent.path("currency").asString(""))
                || !methods.isArray() || methods.size() != 1 || !"wechat_pay".equals(methods.get(0).asString("")))
            throw new IllegalStateException("Wallet payment identity mismatch");
        State state = switch (intent.path("status").asString("")) {
            case "requires_action" -> State.OPEN;
            case "processing" -> State.PROCESSING;
            case "succeeded" -> State.PAID;
            case "canceled" -> State.CLOSED;
            case "requires_payment_method" -> State.FAILED;
            default -> throw new IllegalStateException("Unconfirmed wallet payment state");
        };
        if (state == State.PAID && (!intent.path("amount_received").isIntegralNumber()
                || minor != intent.path("amount_received").asLong()))
            throw new IllegalStateException("Wallet payment amount mismatch");
        String data = null;
        if (state == State.OPEN) {
            var action = intent.path("next_action");
            data = action.path("wechat_pay_display_qr_code").path("data").asString("");
            if (!"wechat_pay_display_qr_code".equals(action.path("type").asString("")) || data.isBlank() || data.length() > 2048)
                throw new IllegalStateException("Missing wallet authorization code");
        }
        return new WeChatQrPayment(id, state, data);
    }
}
