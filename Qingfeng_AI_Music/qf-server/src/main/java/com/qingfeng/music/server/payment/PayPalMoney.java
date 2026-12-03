package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/** USD and legacy GBP amounts stored in payment_order.amount DECIMAL(18,2). */
final class PayPalMoney {
    // PayPal Orders v2, MAX_VALUE_EXCEEDED. The payer or merchant can have a lower transaction limit.
    static final BigDecimal MAX_ORDER = new BigDecimal("999999999999999.99");
    private static final Pattern STORED_AMOUNT = Pattern.compile("[0-9]{1,16}\\.[0-9]{2}");

    private PayPalMoney() {}

    static BigDecimal read(String value, boolean allowNegative) {
        String magnitude = allowNegative && value.startsWith("-") ? value.substring(1) : value;
        if (!STORED_AMOUNT.matcher(magnitude).matches()) throw new IllegalStateException("Exact PayPal amount required");
        return new BigDecimal(value);
    }
}
