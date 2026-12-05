package com.qingfeng.music.server.payment;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Stored in the order reservation transaction, before the first provider POST. */
final class StripeCheckoutRequests {
    static final String MEMBERSHIP="MEMBERSHIP", PACK="PACK", WECHAT_QR="WECHAT_QR";
    private final JdbcTemplate db;
    private final StripeCheckoutGateway gateway;
    private final ObjectMapper json=new ObjectMapper();

    StripeCheckoutRequests(JdbcTemplate db,StripeCheckoutGateway gateway) { this.db=db;this.gateway=gateway; }

    boolean installed() { return MembershipChannelReservations.installed(db,"stripe_checkout_request"); }

    void requireInstalled() {
        if(!installed())throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "支付配置正在更新，请稍后再试 / Checkout is temporarily unavailable");
    }

    void save(String kind,String reference,Map<String,String> fields) {
        requireInstalled();
        if(fields==null || !reference.equals(fields.get("client_reference_id")))throw new IllegalStateException("Checkout snapshot identity mismatch");
        db.update("INSERT INTO stripe_checkout_request(merchant,environment,kind,reference_id,request_json) VALUES(?,?,?,?,?)",
            gateway.merchantId(),gateway.environment(),kind,reference,json.writeValueAsString(new TreeMap<>(fields)));
    }

    Map<String,String> find(String kind,String reference) {
        if(!installed())return null;
        var saved=db.query("SELECT request_json FROM stripe_checkout_request WHERE merchant=? AND environment=? AND kind=? AND reference_id=?",
            (r,n)->{
                var node=json.readTree(r.getString(1));
                if(!node.isObject())throw new IllegalStateException("Invalid checkout snapshot");
                var result=new LinkedHashMap<String,String>();
                for(var entry:node.properties()) {
                    if(!entry.getValue().isString())throw new IllegalStateException("Invalid checkout snapshot field");
                    result.put(entry.getKey(),entry.getValue().asString());
                }
                if(!reference.equals(result.get("client_reference_id")))throw new IllegalStateException("Checkout snapshot identity mismatch");
                return Map.copyOf(result);
            },gateway.merchantId(),gateway.environment(),kind,reference);
        if(!saved.isEmpty())return saved.get(0);
        // A request belonging to another scope is never a legacy request to reconstruct.
        Long other=db.queryForObject("SELECT COUNT(*) FROM stripe_checkout_request WHERE kind=? AND reference_id=?",Long.class,kind,reference);
        if(other!=null&&other>0)throw new ResponseStatusException(HttpStatus.CONFLICT,"原订单需要核对，请联系客服 / Please contact support to verify the original checkout");
        return null;
    }
}
