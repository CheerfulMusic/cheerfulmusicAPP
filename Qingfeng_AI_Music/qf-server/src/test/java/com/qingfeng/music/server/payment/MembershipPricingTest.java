package com.qingfeng.music.server.payment;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class MembershipPricingTest {
    private final ObjectMapper json = new ObjectMapper();

    private ObjectNode invoice(int total, int tax) {
        var value=json.createObjectNode().put("total",total).put("amount_due",total).put("total_excluding_tax",total-tax);
        value.putObject("automatic_tax").put("enabled",true).put("status","complete");
        value.putArray("total_taxes").addObject().put("tax_behavior","inclusive").put("amount",tax);
        value.putObject("lines").put("has_more",false).putArray("data").addObject()
            .putArray("taxes").addObject().put("tax_behavior","inclusive").put("amount",tax);
        return value;
    }

    @Test void taxChangesCompanyRevenueWithoutChangingTheWebsiteTotal() {
        assertEquals(165,MembershipPricing.includedTax(invoice(990,165),990));
        assertEquals(990,StripeMemberships.billedMinor(invoice(990,165),990));
        assertEquals(0,MembershipPricing.includedTax(invoice(990,0),990));
        assertEquals(172,MembershipPricing.includedTax(invoice(990,172),990));
        assertEquals(267,MembershipPricing.includedTax(invoice(1600,267),1600));
        assertThrows(IllegalStateException.class,()->MembershipPricing.includedTax(invoice(1188,198),990));
    }

    @Test void invalidOrIncompleteTaxBreakdownsCannotActivateMembership() {
        var pending=invoice(990,165);((ObjectNode)pending.path("automatic_tax")).put("status","requires_location_inputs");
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(pending,990));
        var wrong=invoice(990,165).put("total_excluding_tax",824);
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(wrong,990));
        var added=invoice(990,165);
        ((ObjectNode)added.path("total_taxes").get(0)).put("tax_behavior","exclusive");
        assertThrows(IllegalStateException.class,()->MembershipPricing.includedTax(added,990));
    }

    @Test void onlyReplacementInclusivePricesCanStartNewSubscriptions() {
        var price=json.createObjectNode().put("tax_behavior","exclusive");
        assertThrows(ResponseStatusException.class,()->MembershipPricing.requireInclusivePrice(price));
        price.put("tax_behavior","inclusive");
        assertThrows(ResponseStatusException.class,()->MembershipPricing.requireInclusivePrice(price));
        price.putObject("metadata").put("qf_tax_policy",MembershipPricing.POLICY);
        assertDoesNotThrow(()->MembershipPricing.requireInclusivePrice(price));
    }
}
