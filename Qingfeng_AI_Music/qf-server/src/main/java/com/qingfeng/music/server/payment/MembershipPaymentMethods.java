package com.qingfeng.music.server.payment;

import java.util.List;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Subscription methods are independent from the existing one-off PayPal integration. */
final class MembershipPaymentMethods {
    private final JdbcTemplate db;
    private final Environment env;
    private final StripeCheckoutGateway gateway;
    MembershipPaymentMethods(JdbcTemplate db, Environment env, StripeCheckoutGateway gateway) {
        this.db=db; this.env=env; this.gateway=gateway;
    }
    boolean installed() {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c -> {
            try(var columns=c.getMetaData().getColumns(c.getCatalog(),null,"stripe_membership_checkout","payment_method")) {
                return columns.next();
            }
        }));
    }
    private String reason(String method, boolean schema) {
        if ("card".equals(method)) return "";
        if (!schema) return "SCHEMA_UNAVAILABLE";
        if ("apple_pay".equals(method)) return env.getProperty("qingfeng.stripe.payment-methods.apple-pay.enabled",Boolean.class,true)?"":"METHOD_DISABLED";
        if (!"paypal".equals(method)) return "METHOD_UNSUPPORTED";
        if (!env.getProperty("qingfeng.stripe.memberships.paypal-enabled",Boolean.class,false)
            || !env.getProperty("qingfeng.stripe.memberships.paypal-recurring-approved",Boolean.class,false)) return "RECURRING_NOT_ENABLED";
        return gateway.paypalSubscriptionsSupported()?"":"ACCOUNT_COUNTRY_UNSUPPORTED";
    }
    List<Map<String,Object>> describe() {
        boolean schema=installed();
        return List.of("card","apple_pay","paypal").stream().map(method->{
            String reason;
            try { reason=reason(method,schema); }
            catch(RuntimeException unavailable) { reason="CAPABILITY_UNCONFIRMED"; }
            return Map.<String,Object>of("id",method,"enabled",reason.isEmpty(),"reason",reason);
        }).toList();
    }
    String require(String supplied) {
        String method=supplied==null?"card":supplied;
        if (!List.of("card","apple_pay","paypal").contains(method))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"不支持的订阅付款方式");
        if (!reason(method,installed()).isEmpty())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"该订阅付款方式尚未开通，请选择其他方式");
        return method;
    }
}
