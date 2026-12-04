package com.qingfeng.music.server.payment;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** Public prices are final USD totals. Tax is a component of the total, never a surcharge. */
final class MembershipPricing {
    static final String POLICY = "inclusive_v1";

    private MembershipPricing() {}

    static boolean inclusivePrice(JsonNode price) {
        return "inclusive".equals(price.path("tax_behavior").asString(""))
                && POLICY.equals(price.path("metadata").path("qf_tax_policy").asString(""));
    }

    static void requireInclusivePrice(JsonNode price) {
        if (!inclusivePrice(price)) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "含税价格尚未配置，请稍后重试 / Tax-inclusive pricing is not configured yet");
    }

    /** Authenticated Stripe invoice/preview. Negative taxes on credited upgrade lines are allowed. */
    static long includedTax(JsonNode invoice, long total) {
        check(total > 0 && invoice.path("total").isIntegralNumber() && invoice.path("total").asLong(-1) == total
                && invoice.path("amount_due").asLong(-1) == total);
        var automatic = invoice.path("automatic_tax");
        check(!automatic.path("enabled").asBoolean() || "complete".equals(automatic.path("status").asString("")));
        long tax = sum(invoice.path("total_taxes"), false);
        check(tax >= 0 && tax <= total);
        var net = invoice.path("total_excluding_tax");
        check(net.isIntegralNumber() && net.asLong(-1) == total - tax);
        long lines = 0;
        check(invoice.path("lines").path("data").isArray() && !invoice.path("lines").path("has_more").asBoolean());
        for (var line : invoice.path("lines").path("data")) lines = Math.addExact(lines, sum(line.path("taxes"), true));
        check(lines == tax);
        return tax;
    }

    private static long sum(JsonNode taxes, boolean signed) {
        check(taxes.isArray());
        long result = 0;
        for (var tax : taxes) {
            var amount = tax.path("amount");
            check("inclusive".equals(tax.path("tax_behavior").asString("")) && amount.isIntegralNumber()
                    && (signed || amount.asLong() >= 0));
            result = Math.addExact(result, amount.asLong());
        }
        return result;
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalStateException("Tax-inclusive payment total does not match the website quote");
    }
}
