package com.qingfeng.music.server.payment;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class WeChatQrPaymentTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REF = "distpay_4c12b4d442544916bb81150ebd45218f";
    private static ObjectNode paid() {
        return JSON.valueToTree(Map.of("id", "pi_bound", "object", "payment_intent", "livemode", false,
                "amount", 12500, "currency", "cny", "amount_received", 12500, "status", "succeeded",
                "metadata", Map.of("distribution_wechat_qr", REF), "payment_method_types", List.of("wechat_pay")));
    }
    private static WeChatQrPayment verify(ObjectNode intent) {
        return WeChatQrPayment.verify(intent, "pi_bound", REF, 12500, "CNY", false);
    }

    @Test void onlyAnIsolatedWalletPaymentMatchingEveryLocalFactCanSettle() {
        assertEquals(WeChatQrPayment.State.PAID, verify(paid()).state());
        for (var changed : List.of(paid().put("id", "pi_other"), paid().put("object", "charge"),
                paid().put("livemode", true), paid().put("amount", 12499), paid().put("amount_received", 1),
                paid().put("currency", "usd"), paid().set("metadata", JSON.valueToTree(Map.of("distribution_wechat_qr", "another"))),
                paid().set("payment_method_types", JSON.valueToTree(List.of("wechat_pay", "card")))))
            assertThrows(IllegalStateException.class, () -> verify(changed));
    }

    @Test void requiresAnActualWeChatQrActionAndNeverShowsAnAuthorizationCodeForProcessing() {
        var incomplete = paid().put("status", "requires_action");
        assertThrows(IllegalStateException.class, () -> verify(incomplete));
        incomplete.set("next_action", JSON.valueToTree(Map.of("type", "redirect_to_url",
                "wechat_pay_display_qr_code", Map.of("data", "a different action"))));
        assertThrows(IllegalStateException.class, () -> verify(incomplete));
        var processing = verify(incomplete.put("status", "processing"));
        assertEquals(WeChatQrPayment.State.PROCESSING, processing.state());
        assertNull(processing.qrData());
    }
}
