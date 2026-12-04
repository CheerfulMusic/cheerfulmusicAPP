package com.qingfeng.music.server.payment;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class StripeMembershipTaxTest {
    private ObjectNode invoice() {
        var value=new ObjectMapper().createObjectNode().put("total",1188).put("amount_due",1188)
            .put("subtotal",990).put("subtotal_excluding_tax",990).put("total_excluding_tax",990);
        value.putArray("total_taxes").addObject().put("amount",198).put("tax_behavior","exclusive");
        value.putObject("lines").put("has_more",false).putArray("data").addObject()
            .putArray("taxes").addObject().put("amount",198).put("tax_behavior","exclusive");
        return value;
    }
    @Test void acceptsOnlyATotalExplainedByBothInvoiceAndLineTaxes() {
        assertEquals(1188,StripeMemberships.billedMinor(invoice(),990));
        var wrong=invoice().put("total",1189).put("amount_due",1189);
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(wrong,990));
        var line=invoice();((ObjectNode)line.path("lines").path("data").get(0).path("taxes").get(0)).put("amount",197);
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(line,990));
    }
    @Test void rejectsDiscountsBalancesMissingTaxAndIncompleteAutomaticTax() {
        var discounted=invoice();discounted.putArray("discounts").add("di_other");
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(discounted,990));
        var credit=invoice().put("starting_balance",-100);
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(credit,990));
        var missing=invoice();missing.remove("total_taxes");
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(missing,990));
        var pending=invoice();pending.putObject("automatic_tax").put("enabled",true).put("status","requires_location_inputs");
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(pending,990));
        assertThrows(IllegalStateException.class,()->StripeMemberships.billedMinor(invoice().put("total",989),990));
    }
}
