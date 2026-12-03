package com.qingfeng.music.infrastructure.persistence.credits;

import static com.qingfeng.music.credits.CustomMemberPack.CENTS_PER_CREDIT;
import java.util.UUID;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/** Mutations run inside the same owner-locked transaction as the original payment or financial fact. */
final class MemberPackCarry {
    private final JdbcTemplate db;
    private final JdbcCreditsLedger book;
    private volatile boolean installed;

    MemberPackCarry(JdbcTemplate db, JdbcCreditsLedger book) { this.db = db; this.book = book; }

    boolean installed() {
        if (!installed) installed = Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>) connection -> {
            var metadata = connection.getMetaData();
            String table = metadata.storesUpperCaseIdentifiers() ? "MEMBERSHIP_PACK_PAYMENT" : "membership_pack_payment";
            try (var rows = metadata.getTables(connection.getCatalog(),connection.getSchema(),table,new String[]{"TABLE"})) {
                return rows.next();
            }
        }));
        return installed;
    }

    int remainder(String owner, String invoice, boolean lock) {
        if (!installed()) return 0;
        return db.query("SELECT remainder_cents FROM membership_pack_carry WHERE period_ref=? AND owner_id=?" + (lock ? " FOR UPDATE" : ""),
            (r,n) -> r.getInt(1),invoice,owner).stream().findFirst().orElse(0);
    }

    void register(String owner, String invoice, String order, long cents) {
        db.update("""
            INSERT INTO membership_pack_carry(period_ref,owner_id) VALUES(?,?)
            ON DUPLICATE KEY UPDATE period_ref=membership_pack_carry.period_ref
            """,invoice,owner);
        long credited = (cents + remainder(owner,invoice,true)) / CENTS_PER_CREDIT;
        db.update("INSERT INTO membership_pack_payment(order_id,period_ref,principal_cents,receipt_credits,net_cents) VALUES(?,?,?,?,?)",
            order,invoice,cents,credited,cents);
        move(owner,invoice,(int)(cents % CENTS_PER_CREDIT));
    }

    void updateNet(String order, long cents, boolean verifiedReturn) { update(order,cents,null,verifiedReturn); }
    void freeze(String order, boolean held) { update(order,null,held,false); }
    private void update(String order, Long newNet, Boolean newFrozen, boolean verifiedReturn) {
        if (newNet == null && !installed()) return;
        var payments = db.query("""
            SELECT p.period_ref,c.owner_id,p.net_cents,p.frozen FROM membership_pack_payment p
            JOIN membership_pack_carry c ON c.period_ref=p.period_ref WHERE p.order_id=? FOR UPDATE
            """,(r,n) -> new Contribution(r.getString(1),r.getString(2),r.getLong(3),r.getBoolean(4)),order);
        if (payments.isEmpty()) {
            if (newNet != null) throw new IllegalStateException("Missing custom payment cent contribution");
            return;
        }
        var payment = payments.get(0);
        long prior = payment.net();
        long net = newNet == null ? prior : newNet;
        if (net > prior && !verifiedReturn) throw new IllegalStateException("FUNDS_RETURN_REQUIRES_VERIFIED_COMPENSATION");
        boolean frozen = payment.frozen();
        boolean nextFrozen = newFrozen == null ? frozen : newFrozen;
        if (prior == net && frozen == nextFrozen) return;
        int oldResidue = frozen ? 0 : (int)(prior % CENTS_PER_CREDIT);
        int newResidue = nextFrozen ? 0 : (int)(net % CENTS_PER_CREDIT);
        db.update("UPDATE membership_pack_payment SET net_cents=?,frozen=? WHERE order_id=?",net,nextFrozen,order);
        move(payment.owner(),payment.invoice(),newResidue-oldResidue);
    }
    private record Contribution(String invoice,String owner,long net,boolean frozen) {}

    private void move(String owner, String invoice, int change) {
        if (change == 0) return;
        int cents = remainder(owner,invoice,true) + change;
        db.update("UPDATE membership_pack_carry SET remainder_cents=? WHERE period_ref=? AND owner_id=?",
            Math.floorMod(cents,CENTS_PER_CREDIT),invoice,owner);
        int credit = Math.floorDiv(cents,CENTS_PER_CREDIT);
        if (credit == 0) return;
        String batch = "member:carry:" + invoice;
        var balances = db.queryForList("SELECT adjusted FROM p0_credit_batch WHERE reference=? FOR UPDATE",Long.class,batch);
        String event = "member:carry:" + UUID.randomUUID();
        if (credit > 0) {
            book.creditTracked(owner,credit,event);
            if (balances.isEmpty()) {
                db.update("""
                    INSERT INTO p0_credit_batch(reference,owner_id,source_type,source_id,original,created_at,membership_period_ref)
                    VALUES(?,?,'TOPUP',?,1,CURRENT_TIMESTAMP(6),?)
                    """,batch,owner,batch,invoice);
            } else if (balances.get(0)>0) {
                db.update("UPDATE p0_credit_batch SET adjusted=adjusted-1 WHERE reference=?",batch);
            } else {
                db.update("UPDATE p0_credit_batch SET original=original+1 WHERE reference=?",batch);
            }
        } else {
            book.appendFinancial(owner,credit,event,"PAYMENT_ADJUST");
            if (db.update("UPDATE p0_credit_batch SET adjusted=adjusted+1 WHERE reference=? AND adjusted<original",batch)!=1)
                throw new IllegalStateException("Missing member pack carry credit");
        }
    }
}
