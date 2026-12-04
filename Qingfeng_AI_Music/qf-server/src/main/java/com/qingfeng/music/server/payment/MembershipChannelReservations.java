package com.qingfeng.music.server.payment;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Call under the creator lock before reserving a subscription in either provider. */
final class MembershipChannelReservations {
    static boolean installed(JdbcTemplate db,String table) {
        return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c->{
            String name=c.getMetaData().storesUpperCaseIdentifiers()?table.toUpperCase(java.util.Locale.ROOT):table;
            try(var rows=c.getMetaData().getTables(c.getCatalog(),null,name,new String[]{"TABLE"})) { return rows.next(); }
        }));
    }
    static void requireOtherChannelFree(JdbcTemplate db,String owner,boolean paypal) {
        if(installed(db,"wechat_payment_quote") && !db.queryForList("SELECT q.id FROM wechat_payment_quote q JOIN payment_order o ON o.id=q.order_id WHERE q.owner_id=? AND q.kind IN ('MONTH','UPGRADE') AND o.status IN ('CREATING','CREATION_UNKNOWN','PENDING')",owner).isEmpty())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"已有微信会员待付订单，请先处理原订单");
        String other=paypal?"stripe_membership_checkout":"paypal_membership_checkout";
        if(installed(db,other) && !db.queryForList("SELECT id FROM "+other+" WHERE owner_id=? AND active_owner=?",owner,owner).isEmpty())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"已有其他渠道的订阅或待付订单，请先处理原订阅");
    }
}
