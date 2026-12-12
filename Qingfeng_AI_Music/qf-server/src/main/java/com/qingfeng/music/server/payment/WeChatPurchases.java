package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.*;
import com.qingfeng.music.server.security.CreatorPrincipal;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** Single-use CNY Checkout; USD prices, paid periods and grants remain server-owned. */
@Service @Profile({"mysql","test"})
final class WeChatPurchases {
    private static final Set<String> H5_PROVIDERS = Set.of("AIRWALLEX_LIVE", "AIRWALLEX_SANDBOX");
    private static final String GIFT_CONVERSION = "gift-conversion";
    private static final String GIFT_SKU_PREFIX = "wechat-month-gift-";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CreditsLedger ledger;
    private final StripeCheckoutGateway gateway;
    private final WeChatExchangeRates rates;
    private final PaymentCatalog catalog;
    private final Environment env;
    private final MemberPackOrders packOrders;
    private final JdbcMembershipGifts gifts;
    WeChatPurchases(JdbcTemplate db,TransactionTemplate tx,CreditsLedger ledger,StripeCheckoutGateway gateway,
                   WeChatExchangeRates rates,PaymentCatalog catalog,Environment env) {
        this.db=db;this.tx=tx;this.ledger=ledger;this.gateway=gateway;this.rates=rates;this.catalog=catalog;this.env=env;
        this.packOrders=new MemberPackOrders(db,ledger);
        this.gifts=new JdbcMembershipGifts(db);
    }
    boolean installed() {
        return ledger instanceof JdbcFencedCreditsLedger f && f.hasMembershipPeriods()
            && MembershipChannelReservations.installed(db,"wechat_payment_quote")
            && new StripeCheckoutRequests(db,gateway).installed();
    }
    boolean available() {
        return installed() && env.getProperty("qingfeng.wechat.month-passes-enabled",Boolean.class,false)
            && env.getProperty("qingfeng.stripe.payment-methods.wechat-pay.enabled",Boolean.class,false);
    }
    private MembershipCreditPeriods periods() { return ((JdbcFencedCreditsLedger)ledger).membershipPeriods(); }
    private MemberPackOrders packs() { return packOrders; }
    private String owner(CreatorPrincipal p) {
        if(p==null||p.id()==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return p.id();
    }
    private void lock(String owner) {
        if(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).size()!=1)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
    private static void require(boolean ok,String message) {
        if(!ok)throw new ResponseStatusException(HttpStatus.CONFLICT,message);
    }
    private Instant now() { return db.queryForObject("SELECT CURRENT_TIMESTAMP(6)",Timestamp.class).toInstant(); }
    private static StripeMemberships.Plan plan(String code) {
        return StripeMemberships.PLANS.stream().filter(p->p.code().equals(code)).findFirst()
            .orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown monthly plan"));
    }
    private String scope() { return "wechat:"+gateway.merchantId()+":"+gateway.environment()+":"; }
    private static StripeMemberships.Plan quarterlyPlan(StripeMemberships.Plan monthly) {
        int price = (monthly.priceMinor() * MembershipCreditPeriods.MONTHS_PER_QUARTER * 95 + 50) / 100;
        return new StripeMemberships.Plan(monthly.code() + MembershipCreditPeriods.Period.QUARTERLY_SUFFIX, price, monthly.credits());
    }
    private Map<String,Object> quoteRow(String id,String owner) {
        var rows=db.queryForList("SELECT * FROM wechat_payment_quote WHERE id=? AND owner_id=? AND merchant=? AND environment=?",
            id,owner,gateway.merchantId(),gateway.environment());
        if(rows.size()!=1)throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return rows.get(0);
    }
    Map<String,Object> orderQuote(String id) {
        if(!installed())return null;
        return db.queryForList("SELECT * FROM wechat_payment_quote WHERE order_id=? AND merchant=? AND environment=?",
            id,gateway.merchantId(),gateway.environment()).stream().findFirst().orElse(null);
    }
    static boolean quotedOrder(Map<String,Object> order) {
        String sku=(String)order.get("package_id");
        return sku!=null && (sku.startsWith("wechat-month-") || sku.startsWith("wechat-upgrade-")
            || "CNY".equals(order.get("currency"))&&sku.startsWith("member-pack-")&&sku.endsWith("-wechat_pay"));
    }
    private List<Map<String,Object>> pending(String owner) {
        return db.queryForList("SELECT q.*,o.status FROM wechat_payment_quote q JOIN payment_order o ON o.id=q.order_id WHERE q.owner_id=? AND o.status IN ('CREATING','CREATION_UNKNOWN','PENDING')",owner);
    }
    private void otherChannels(String owner) {
        if(MembershipChannelReservations.installed(db,"stripe_membership_checkout"))
            require(db.queryForList("SELECT id FROM stripe_membership_checkout WHERE owner_id=? AND active_owner=? AND NOT (subscription_id IS NOT NULL AND cancel_at_end=TRUE AND status='active')",owner,owner).isEmpty(),
                "请先关闭原订阅自动续费并确认结果 / Turn off the existing renewal first");
        // PayPal releases active_owner only after authenticated cancellation is confirmed.
        if(MembershipChannelReservations.installed(db,"paypal_membership_checkout"))
            require(db.queryForList("SELECT id FROM paypal_membership_checkout WHERE owner_id=? AND active_owner=?",owner,owner).isEmpty(),
                "请先确认 PayPal 已关闭续费 / Confirm PayPal cancellation first");
    }
    private String currentPlan(String owner,MembershipCreditPeriods.Period period) {
        var codes=new ArrayList<>(db.queryForList("SELECT q.plan_code FROM wechat_payment_quote q JOIN payment_order o ON o.id=q.order_id WHERE q.owner_id=? AND q.period_ref=? AND q.kind='UPGRADE' AND o.status='PAID' AND q.unfunded=FALSE ORDER BY q.usd_minor DESC,q.created_at DESC",String.class,owner,period.invoice()));
        if(MembershipChannelReservations.installed(db,"stripe_membership_upgrade"))
            codes.addAll(db.queryForList("SELECT to_plan FROM stripe_membership_upgrade WHERE owner_id=? AND period_ref=? AND state='PAID'",String.class,owner,period.invoice()));
        return codes.stream().map(WeChatPurchases::plan).max(Comparator.comparingInt(StripeMemberships.Plan::priceMinor))
            .map(StripeMemberships.Plan::code).orElse(period.basePlan());
    }
    private record Product(String kind,String sku,String plan,String from,String period,Instant start,Instant end,long usd,long credits) {}
    private Product product(String owner,String kind,String code,String sku,String expected) {
        Instant time=now();
        if("TOPUP".equals(kind)) {
            // The wallet selector supplies its channel suffix; catalog prices use the canonical USD SKU.
            if(sku!=null && sku.endsWith("-wechat_pay"))sku=sku.substring(0,sku.length()-"-wechat_pay".length());
            require(catalog.memberPacksEnabled(),"会员增量包未开放");
            packs().requireSchema();packs().requireCurrentOffer(sku);
            var period=packs().requireQuote(owner,expected,MemberPackOrders.STRIPE_WINDOW);
            var pack=catalog.purchasePackage(sku).orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST));
            require("USD".equals(pack.currency()),"Invalid USD package");
            return new Product(kind,pack.id()+"-wechat_pay",null,null,period.reference(),null,period.endsAt(),
                pack.amount().movePointRight(2).longValueExact(),pack.credits());
        }
        String quarterlySuffix=MembershipCreditPeriods.Period.QUARTERLY_SUFFIX;
        boolean quarterly=code!=null && code.endsWith(quarterlySuffix);
        require(!quarterly || "MONTH".equals(kind) && periods().annualInstalled(),"季度套餐暂不可用");
        var target=plan(quarterly ? code.substring(0,code.length()-quarterlySuffix.length()) : code);
        if("UPGRADE".equals(kind)) {
            var active=periods().active(owner).orElseThrow(()->new ResponseStatusException(HttpStatus.FORBIDDEN,"仅有效微信月卡可升级"));
            require(!active.quarterly(),"季度套餐请在当前周期结束后更换档位");
            require(active.invoice().startsWith(scope()) && active.invoice().equals(expected),"会员周期已变化，请刷新");
            require(db.queryForObject("SELECT COUNT(*) FROM membership_period WHERE owner_id=? AND starts_at>CURRENT_TIMESTAMP(6)",Long.class,owner)==0,
                "已提前购买下期月卡，请下期生效后再升级 / A future month is already purchased");
            var from=plan(currentPlan(owner,active));
            require(target.priceMinor()>from.priceMinor(),"请选择更高会员档位");
            return new Product(kind,"wechat-upgrade-"+target.code()+"-wechat_pay",target.code(),from.code(),active.invoice(),
                active.start(),active.end(),target.priceMinor()-from.priceMinor(),target.credits()-from.credits());
        }
        if(!"MONTH".equals(kind))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        otherChannels(owner);
        var active=periods().active(owner);
        var end=periods().nextNonOverlappingStart(owner);
        if(GIFT_CONVERSION.equals(sku)) {
            require(!quarterly && end.isEmpty(),"已有付费会员或已预购下一期");
            var gift=gifts.summary(owner,time).filter(JdbcMembershipGifts.Gift::active)
                .orElseThrow(()->new ResponseStatusException(HttpStatus.CONFLICT,"赠送会员已到期"));
            require(target.priceMinor()>=plan(gift.plan()).priceMinor(),"请选择当前或更高档位");
            return new Product(kind,GIFT_SKU_PREFIX+target.code()+"-wechat_pay",target.code(),gift.plan(),null,
                null,gift.endsAt(),target.priceMinor(),target.credits());
        }
        Instant start=gifts.effectiveUntil(owner,time,end.orElse(null));
        require(start!=null || gifts.unexpired(owner,time).isEmpty(),"已有待生效的赠送会员，请在其生效后预购");
        if(end.isPresent()) {
            require(active.isPresent() && end.get().equals(active.get().end()),"最多提前续购一期，请等待已购买周期生效");
            require(target.code().equals(currentPlan(owner,active.get())),"提前续购请保持当前会员档位");
        }
        var offer=quarterly ? quarterlyPlan(target) : target;
        return new Product(kind,"wechat-month-"+offer.code()+"-wechat_pay",offer.code(),null,null,start,
            start==null?null:passEnd(start,offer.code()),offer.priceMinor(),offer.credits());
    }
    static Instant monthEnd(Instant start) { return start.atZone(ZoneOffset.UTC).plusMonths(1).toInstant(); }
    private static Instant passEnd(Instant start,String code) {
        return code.endsWith(MembershipCreditPeriods.Period.QUARTERLY_SUFFIX)
            ? start.atZone(ZoneOffset.UTC).plusMonths(MembershipCreditPeriods.MONTHS_PER_QUARTER).toInstant() : monthEnd(start);
    }
    Map<String,Object> quote(CreatorPrincipal principal,String kind,String code,String sku,String period) {
        String owner=owner(principal);
        require(available(),"微信付款尚未开放 / WeChat Pay is not available");
        gateway.verifyNewPurchase("wechat_pay","CNY");
        var rate=rates.current(); // Remote calls stay outside all database/ledger locks.
        return tx.execute(t->{
            lock(owner);
            if(db.queryForObject("SELECT COUNT(*) FROM wechat_payment_quote WHERE owner_id=? AND created_at>TIMESTAMPADD(DAY,-1,CURRENT_TIMESTAMP(6))",Long.class,owner)>=100)
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"报价请求过多，请稍后重试");
            var p=product(owner,kind,code,sku,period);
            String id=UUID.randomUUID().toString();
            Instant expires=now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS);
            if((!"MONTH".equals(kind) || p.sku.startsWith(GIFT_SKU_PREFIX)) && p.end.isBefore(expires))
                expires=p.end.truncatedTo(ChronoUnit.SECONDS);
            require(expires.isAfter(now().plusSeconds(1860)),"本期已临近结束，暂不可创建微信订单");
            String reference="MONTH".equals(kind)?scope()+id:p.period;
            db.update("""
                INSERT INTO wechat_payment_quote(id,owner_id,merchant,environment,kind,sku,plan_code,from_plan,
                    period_ref,starts_at,ends_at,credits,usd_minor,cny_minor,exchange_rate,rate_at,expires_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,id,owner,gateway.merchantId(),gateway.environment(),kind,p.sku,p.plan,p.from,reference,
                timestamp(p.start),timestamp(p.end),p.credits,p.usd,rate.convert(p.usd),rate.value(),Timestamp.from(rate.updatedAt()),Timestamp.from(expires));
            return view(quoteRow(id,owner));
        });
    }
    String reserve(CreatorPrincipal principal,String quoteId) {
        return reserve(principal,quoteId,row->{});
    }
    String reserve(CreatorPrincipal principal,String quoteId,Consumer<Map<String,Object>> recovery) {
        return reserve(principal,quoteId,gateway.provider(),recovery,false);
    }
    String reserveQr(CreatorPrincipal principal,String quoteId,Consumer<Map<String,Object>> recovery) {
        return reserve(principal,quoteId,gateway.provider(),recovery,true);
    }
    String reserveH5(CreatorPrincipal principal,String quoteId,String provider,Consumer<Map<String,Object>> register) {
        if(provider==null || !H5_PROVIDERS.contains(provider))throw new IllegalArgumentException("Invalid WeChat H5 provider");
        return reserve(principal,quoteId,provider,register,false);
    }
    private String reserve(CreatorPrincipal principal,String quoteId,String provider,
                           Consumer<Map<String,Object>> register,boolean qr) {
        String owner=owner(principal);
        require(available(),"微信付款尚未开放");
        boolean stripe=gateway.provider().equals(provider);
        if(stripe)gateway.verifyNewPurchase("wechat_pay","CNY");
        return tx.execute(t->{
            lock(owner);
            var q=quoteRow(quoteId,owner);
            if(q.get("order_id")!=null) {
                String existing=(String)q.get("order_id");
                var order=db.queryForMap("SELECT * FROM payment_order WHERE id=? AND creator_id=?",existing,owner);
                if(provider.equals(order.get("provider")))register.accept(order);
                return existing;
            }
            require(((Timestamp)q.get("expires_at")).toInstant().isAfter(now().plusSeconds(1860)),"报价已过期，请重新确认人民币金额");
            require(db.queryForList("SELECT id FROM payment_order WHERE creator_id=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')",owner).isEmpty(),"已有待支付或待核对订单，请先处理原订单");
            Integer identities=db.queryForObject("SELECT (SELECT COUNT(*) FROM creator_google_identity WHERE creator_id=?)+(SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=?)+(SELECT COUNT(*) FROM creator_authing_identity WHERE creator_id=?)",Integer.class,owner,owner,owner);
            require(identities!=null&&identities>0,"请先登录会员账号");
            String kind=(String)q.get("kind"),sku=(String)q.get("sku");
            String original="TOPUP".equals(kind)?sku.substring(0,sku.length()-"-wechat_pay".length())
                :sku.startsWith(GIFT_SKU_PREFIX)?GIFT_CONVERSION:null;
            var current=product(owner,kind,(String)q.get("plan_code"),original,(String)q.get("period_ref"));
            require(current.usd==((Number)q.get("usd_minor")).longValue() && current.credits==((Number)q.get("credits")).longValue()
                && Objects.equals(current.start,instant(q.get("starts_at"))) && Objects.equals(current.end,instant(q.get("ends_at")))
                && Objects.equals(current.from,q.get("from_plan")),"会员或积分报价已变化，请重新确认");
            BigDecimal amount=BigDecimal.valueOf(((Number)q.get("cny_minor")).longValue(),2);
            db.update("INSERT INTO payment_order(id,creator_id,package_id,amount,currency,credits,status,created_at,provider) VALUES(?,?,?,?,'CNY',?,'CREATING',CURRENT_TIMESTAMP(6),?)",
                quoteId,owner,sku,amount,q.get("credits"),provider);
            if("TOPUP".equals(kind))packs().reserve(owner,quoteId,original,(String)q.get("period_ref"),MemberPackOrders.STRIPE_WINDOW);
            db.update("UPDATE wechat_payment_quote SET order_id=? WHERE id=? AND order_id IS NULL",quoteId,quoteId);
            if(stripe)saveStripeRequest(quoteId,q,current,amount,qr);
            register.accept(db.queryForMap("SELECT * FROM payment_order WHERE id=? AND creator_id=?",quoteId,owner));
            return quoteId;
        });
    }
    private void saveStripeRequest(String quoteId,Map<String,Object> q,Product current,BigDecimal amount,boolean qr) {
        String kind=current.kind();
        long deadline=((Timestamp)q.get("expires_at")).toInstant().getEpochSecond();
        String period=(String)q.get("period_ref");
        var fields=gateway.packRequest(quoteId,"Cheerful Music "+kind+" (USD "+BigDecimal.valueOf(current.usd,2)+")",amount,"CNY","wechat_pay",
            period,deadline);
        if(!"TOPUP".equals(kind)) {
            fields.put("success_url",membershipReturn(fields.get("success_url"),"return"));
            fields.put("cancel_url",membershipReturn(fields.get("cancel_url"),"cancel"));
        }
        var requests=new StripeCheckoutRequests(db,gateway);
        if(!qr) {
            requests.save(StripeCheckoutRequests.PACK,quoteId,fields);
            return;
        }
        var nativeFields=new LinkedHashMap<String,String>();
        nativeFields.put("client_reference_id",quoteId);
        nativeFields.put("qr_deadline",Long.toString(deadline));
        nativeFields.put("amount",q.get("cny_minor").toString());nativeFields.put("currency","cny");
        nativeFields.put("payment_method_types[0]","wechat_pay");nativeFields.put("payment_method_data[type]","wechat_pay");
        nativeFields.put("payment_method_options[wechat_pay][client]","web");nativeFields.put("confirm","true");
        nativeFields.put("metadata[qf_recharge_wechat_qr]",quoteId);nativeFields.put("metadata[order_id]",quoteId);
        nativeFields.put("metadata[member_pack_period]",period);
        requests.save(StripeCheckoutRequests.WECHAT_QR,quoteId,nativeFields);
    }
    Map<String,Object> view(Map<String,Object> q) {
        var v=new LinkedHashMap<String,Object>();
        v.put("quoteId",q.get("id"));v.put("kind",q.get("kind"));v.put("usdMinor",q.get("usd_minor"));
        v.put("cnyMinor",q.get("cny_minor"));v.put("credits",q.get("credits"));v.put("exchangeRate",q.get("exchange_rate"));
        v.put("rateSource",WeChatExchangeRates.SOURCE);v.put("rateAt",instant(q.get("rate_at")).toString());
        v.put("expiresAt",instant(q.get("expires_at")).toString());
        if("MONTH".equals(q.get("kind"))) {
            String code=(String)q.get("plan_code");
            v.put("months",code.endsWith(MembershipCreditPeriods.Period.QUARTERLY_SUFFIX)
                ? MembershipCreditPeriods.MONTHS_PER_QUARTER : 1);
            v.put("giftConversion",((String)q.get("sku")).startsWith(GIFT_SKU_PREFIX));
        }
        if(q.get("ends_at")!=null)v.put("endsAt",instant(q.get("ends_at")).toString());
        if(q.get("starts_at")!=null)v.put("startsAt",instant(q.get("starts_at")).toString());
        return v;
    }
    record Receipt(String quote,String owner,String intent,String charge,long amount,long refunded,Map<String,Long> topupRefunds) {
        Receipt {topupRefunds=Map.copyOf(topupRefunds);}
    }

    /** Native financial reads finish before the inbox or caller acquires the owner lock. */
    Receipt prepareReceipt(Map<String,Object> order,JsonNode session) {
        var q=orderQuote((String)order.get("id"));
        if(q==null)return null;
        verify(order,session,q);
        long amount=((Number)q.get("cny_minor")).longValue();
        String intentId=paymentIntentId(session);
        require(intentId.matches("pi_[A-Za-z0-9_]{1,125}"),"原始付款缺失");
        var intent=gateway.retrievePaymentIntent(intentId);
        require(intentId.equals(id(intent)) && "succeeded".equals(intent.path("status").asString())
            && "cny".equals(intent.path("currency").asString()) && intent.path("amount_received").isIntegralNumber()
            && intent.path("amount_received").asLong(-1)==amount && intent.path("livemode").isBoolean()
            && intent.path("livemode").asBoolean()==gateway.isLive(),"微信原始付款凭据不匹配");
        var charge=intent.path("latest_charge");String chargeId=id(charge);
        // Stripe can return a py_ Charge for a WeChat Pay PaymentIntent.
        require(chargeId.matches("(?:ch|py)_[A-Za-z0-9_]{1,125}"),"原始交易缺失");
        if(charge.isString())charge=gateway.retrieveCharge(chargeId);
        require(chargeId.equals(id(charge)) && "charge".equals(charge.path("object").asString())
            && intentId.equals(id(charge.path("payment_intent"))) && "succeeded".equals(charge.path("status").asString())
            && charge.path("paid").asBoolean() && charge.path("captured").asBoolean()
            && charge.path("livemode").isBoolean() && charge.path("livemode").asBoolean()==gateway.isLive()
            && "cny".equals(charge.path("currency").asString()) && charge.path("amount").isIntegralNumber()
            && charge.path("amount").asLong(-1)==amount && charge.path("amount_captured").isIntegralNumber()
            && charge.path("amount_captured").asLong(-1)==amount && charge.path("amount_refunded").isIntegralNumber()
            && "wechat_pay".equals(charge.path("payment_method_details").path("type").asString()),"微信原始交易凭据不匹配");
        long returned=charge.path("amount_refunded").asLong(-1);
        require(returned>=0 && returned<=amount && charge.path("refunded").isBoolean()
            && charge.path("refunded").asBoolean()==(returned==amount),"微信退款金额不匹配");
        var refunds=new LinkedHashMap<String,Long>();
        if("TOPUP".equals(q.get("kind"))&&returned>0) {
            // The generic ledger needs native refund IDs, not a synthetic cumulative adjustment.
            var page=gateway.refundsForCharge(chargeId);
            require(page!=null&&page.path("data").isArray()&&page.path("data").size()<=100
                &&page.path("has_more").isBoolean()&&!page.path("has_more").asBoolean(),"微信退款明细尚未完整，需核对后入账");
            var seen=new HashSet<String>();long successful=0;
            for(var refund:page.path("data")) {
                String reference=id(refund),state=refund.path("status").asString();
                long minor=refund.path("amount").asLong(-1);
                require("refund".equals(refund.path("object").asString())&&reference.matches("re_[A-Za-z0-9_]{1,125}")&&seen.add(reference)
                    &&chargeId.equals(id(refund.path("charge")))&&intentId.equals(id(refund.path("payment_intent")))
                    &&"cny".equals(refund.path("currency").asString())&&refund.path("amount").isIntegralNumber()&&minor>0&&minor<=amount
                    &&Set.of("succeeded","pending","requires_action","failed","canceled").contains(state),"微信原始退款凭据不匹配");
                if("succeeded".equals(state)) {refunds.put(reference,minor);successful=Math.addExact(successful,minor);}
            }
            // The list can be newer than the Charge read. It must cover every known refunded cent.
            require(successful>=returned&&successful<=amount,"微信退款明细与原始交易不一致");
        }
        return new Receipt((String)q.get("id"),(String)q.get("owner_id"),intentId,chargeId,amount,returned,refunds);
    }

    /** Under the same owner -> order transaction as verified settlement. */
    boolean credit(Map<String,Object> order,JsonNode session,Receipt receipt) {
        var q=orderQuote((String)order.get("id"));
        if(q==null) { require(!quotedOrder(order),"微信付款快照缺失，需人工核对");return false; }
        verify(order,session,q);
        require(receipt!=null && receipt.intent().equals(paymentIntentId(session)),"微信收款核验快照缺失或已变化");
        verifyReceipt(q,receipt);
        grant(order,q,receipt);
        if(!"TOPUP".equals(q.get("kind")) && (receipt.refunded()>0 || ((Number)q.get("refund_minor")).longValue()>0))
            applyRefund(q,receipt.refunded());
        return true;
    }

    boolean creditH5(Map<String,Object> order,Receipt receipt) {
        var q=verifiedH5Quote(order,receipt);
        grant(order,q,receipt);
        return true;
    }

    private Map<String,Object> verifiedH5Quote(Map<String,Object> order,Receipt receipt) {
        var q=orderQuote((String)order.get("id"));
        require(q!=null && H5_PROVIDERS.contains(order.get("provider"))
            && Objects.equals(order.get("id"),q.get("order_id")) && matchesLocalQuote(order,q),"微信 H5 付款快照不匹配");
        verifyReceipt(q,receipt);
        require(receipt.intent()!=null && !receipt.intent().isBlank() && (order.get("provider_capture_id")==null
            || receipt.intent().equals(order.get("provider_capture_id"))),"微信 H5 原始付款不匹配");
        return q;
    }

    private static void verifyReceipt(Map<String,Object> q,Receipt receipt) {
        require(receipt!=null && Objects.equals(q.get("id"),receipt.quote()) && Objects.equals(q.get("owner_id"),receipt.owner())
            && receipt.amount()==((Number)q.get("cny_minor")).longValue()
            && receipt.refunded()>=0 && receipt.refunded()<=receipt.amount(),"微信收款核验快照缺失或已变化");
    }

    private void grant(Map<String,Object> order,Map<String,Object> q,Receipt receipt) {
        String owner=(String)q.get("owner_id"),id=(String)q.get("id"),kind=(String)q.get("kind"),invoice=(String)q.get("period_ref");
        if("TOPUP".equals(kind)) {
            require(receipt.topupRefunds().values().stream().mapToLong(Long::longValue).sum()>=((Number)q.get("refund_minor")).longValue(),
                "微信加购已知退款尚未完整核验");
            packs().credit(order);
            if(periods().active(owner).filter(p->p.invoice().equals(invoice)).isEmpty()) {
                db.update("UPDATE p0_credit_batch SET status='UNFUNDED' WHERE reference=? AND owner_id=? AND status='ACTIVE'","payment:"+id,owner);
                db.update("UPDATE wechat_payment_quote SET review_required=TRUE WHERE id=?",id);
            }
            return;
        }
        if("MONTH".equals(kind)) {
            Instant start=instant(q.get("starts_at"));
            if(start==null) {
                // A refunded month may be repurchased within the same second; keep the database's microseconds.
                start=now();
                Instant end=instant(q.get("ends_at"));
                if(end!=null && !start.isBefore(end)) {
                    db.update("UPDATE wechat_payment_quote SET review_required=TRUE WHERE id=?",id);
                    return;
                }
                if(end==null)end=passEnd(start,(String)q.get("plan_code"));
                db.update("UPDATE wechat_payment_quote SET starts_at=?,ends_at=? WHERE id=? AND starts_at IS NULL",Timestamp.from(start),Timestamp.from(end),id);
                q=quoteRow(id,owner);
            }
            periods().open(owner,new MembershipCreditPeriods.Period(invoice,scope()+owner,(String)q.get("plan_code"),
                start,instant(q.get("ends_at")),((Number)q.get("credits")).longValue(),((Number)q.get("cny_minor")).longValue(),"CNY"));
        } else {
            // Never silently grant a replacement period when a late upgrade receipt belongs to an expired cycle.
            if(instant(q.get("ends_at")).isAfter(now()) && periods().active(owner).filter(p->p.invoice().equals(invoice)).isPresent())
                periods().supplement(owner,invoice,MembershipCreditPeriods.Supplement.UPGRADE,id,((Number)q.get("credits")).longValue());
            else db.update("UPDATE wechat_payment_quote SET review_required=TRUE WHERE id=?",id);
        }
    }

    /** Called after PAID and, for top-ups, after binding the original payment in the same transaction. */
    void applyH5Refunds(Map<String,Object> order,Receipt receipt,String merchant,String environment) {
        var q=verifiedH5Quote(order,receipt);
        require(merchant!=null && !merchant.isBlank() && environment!=null
            && ("AIRWALLEX_"+environment.toUpperCase(Locale.ROOT)).equals(order.get("provider"))
            && "PAID".equals(order.get("status")) && receipt.intent().equals(order.get("provider_capture_id")),
            "微信 H5 退款与原订单不匹配");
        if("TOPUP".equals(q.get("kind"))) {
            long total=receipt.topupRefunds().values().stream().mapToLong(Long::longValue).reduce(0,Math::addExact);
            require(total==receipt.refunded(),"微信 H5 退款明细不匹配");
            applyTopupRefunds(order,receipt,"AIRWALLEX",merchant,environment);
        } else if(receipt.refunded()>0 || ((Number)q.get("refund_minor")).longValue()>0) {
            applyRefund(q,receipt.refunded());
        }
    }

    /** Called after PAID + native payment binding, inside the same owner/order transaction. */
    void applyTopupRefunds(Map<String,Object> order,Receipt receipt) {
        if(receipt==null||receipt.topupRefunds().isEmpty())return;
        var q=orderQuote((String)order.get("id"));
        require(q!=null&&"TOPUP".equals(q.get("kind"))&&Objects.equals(q.get("id"),receipt.quote())
            &&Objects.equals(order.get("creator_id"),receipt.owner())&&Objects.equals(q.get("owner_id"),receipt.owner())
            &&((Number)q.get("cny_minor")).longValue()==receipt.amount(),"微信加购退款快照不匹配");
        applyTopupRefunds(order,receipt,"STRIPE",gateway.merchantId(),gateway.environment());
    }

    private void applyTopupRefunds(Map<String,Object> order,Receipt receipt,String provider,String merchant,String environment) {
        var fenced=(JdbcFencedCreditsLedger)ledger;
        for(var refund:receipt.topupRefunds().entrySet())
            fenced.paymentRefund(provider,merchant,environment,refund.getKey(),receipt.owner(),
                (String)order.get("id"),receipt.intent(),refund.getValue(),"CNY");
    }

    private void applyRefund(Map<String,Object> q,long returned) {
        String owner=(String)q.get("owner_id");
        long total=((Number)q.get("cny_minor")).longValue();
        db.update("UPDATE wechat_payment_quote SET refund_minor=GREATEST(refund_minor,?),unfunded=(refund_minor>=cny_minor OR ?>=cny_minor),review_required=TRUE WHERE id=?",returned,returned,q.get("id"));
        if(Math.max(returned,((Number)q.get("refund_minor")).longValue())==total) {
            if("MONTH".equals(q.get("kind"))) {
                periods().setStripePaymentUnfunded(owner,(String)q.get("period_ref"),true);
                db.update("UPDATE p0_credit_batch SET status='UNFUNDED' WHERE owner_id=? AND membership_period_ref=? AND status='ACTIVE'",owner,q.get("period_ref"));
            } else periods().setUpgradeUnfunded(owner,(String)q.get("id"),true);
        }
    }
    private static boolean matchesLocalQuote(Map<String,Object> order,Map<String,Object> q) {
        return Objects.equals(order.get("creator_id"),q.get("owner_id")) && "CNY".equals(order.get("currency"))
            && ((BigDecimal)order.get("amount")).movePointRight(2).longValueExact()==((Number)q.get("cny_minor")).longValue()
            && Objects.equals(order.get("package_id"),q.get("sku"))
            && ((Number)order.get("credits")).longValue()==((Number)q.get("credits")).longValue();
    }
    void verify(Map<String,Object> order,JsonNode session,Map<String,Object> q) {
        require(matchesLocalQuote(order,q)
            && Objects.equals(q.get("period_ref"),session.path("metadata").path("member_pack_period").asString())
            && session.path("livemode").isBoolean() && session.path("payment_intent".equals(session.path("object").asString(""))?"amount":"amount_total").isIntegralNumber()
            && session.path("payment_method_types").isArray() && session.path("payment_method_types").size()==1
            && "wechat_pay".equals(session.path("payment_method_types").get(0).asString()),"微信付款快照不匹配");
    }
    boolean recurringOrder(Map<String,Object> order) {
        var q=orderQuote((String)order.get("id"));
        return q!=null && !"TOPUP".equals(q.get("kind"));
    }
    void describe(Map<String,Object> view,Map<String,Object> order) {
        var q=orderQuote((String)order.get("id"));if(q==null)return;
        view.put("originalUsdMinor",q.get("usd_minor"));view.put("exchangeRate",q.get("exchange_rate"));
        view.put("purchaseKind",q.get("kind"));view.put("paymentReviewRequired",q.get("review_required"));
        if("TOPUP".equals(q.get("kind")) && view.containsKey("financialState")) {
            if(Boolean.TRUE.equals(q.get("review_required")) && !"REFUNDED".equals(view.get("financialState")))view.put("financialState","REVIEW");
            return; // Top-up refunds and reversals belong to the verified native payment ledger.
        }
        view.put("refundMinor",q.get("refund_minor"));
        view.put("financialState",Boolean.TRUE.equals(q.get("unfunded"))?"REFUNDED"
            :Boolean.TRUE.equals(q.get("review_required"))?"REVIEW"
            :((Number)q.get("refund_minor")).longValue()>0?"PARTIAL_REFUND":"PAID");
    }
    void enrich(String owner,Map<String,Object> view,boolean selling) {
        if(!installed())return;
        boolean open=selling&&available();
        var active=periods().active(owner);
        boolean future=db.queryForObject("SELECT COUNT(*) FROM membership_period WHERE owner_id=? AND starts_at>CURRENT_TIMESTAMP(6)",Long.class,owner)>0;
        var pending=pending(owner);
        if(open&&!future&&pending.isEmpty()&&!Boolean.TRUE.equals(view.get("canStop"))
                && !view.containsKey("pendingCheckoutId")&&!"renewal_resume_pending".equals(view.get("status"))) {
            var eligible=active.map(p->List.of(plan(currentPlan(owner,p)))).orElse(StripeMemberships.PLANS);
            view.put("wechatPrepaidPlans",eligible);
            if(periods().annualInstalled())
                view.put("wechatQuarterlyPlans",eligible.stream().map(WeChatPurchases::quarterlyPlan).toList());
        }
        if(active.isPresent() && active.get().invoice().startsWith(scope())) {
            var p=active.get();String code=currentPlan(owner,p);
            view.remove("gift");
            view.put("provider","wechat");view.put("paymentMethod","wechat_pay");view.put("plan",code);
            view.put("wechatQuarterly",p.quarterly());
            view.put("status","active");view.put("paidUntil",p.end().toString());view.put("cancelAtEnd",true);view.put("canStop",false);
            view.remove("nextPurchaseAt");
            var offers=StripeMemberships.PLANS.stream().filter(to->to.priceMinor()>plan(code).priceMinor()).map(to->Map.<String,Object>of(
                "plan",to.code(),"fromPlan",code,"periodRef",p.invoice(),"amountMinor",to.priceMinor()-plan(code).priceMinor(),
                "credits",to.credits()-plan(code).credits(),"endsAt",p.end().toString(),"monthlyMinor",to.priceMinor(),"monthlyCredits",to.credits())).toList();
            view.put("wechatCanRenew",open&&!future&&pending.isEmpty());
            view.put("upgrade",Map.of("available",selling&&available()&&!future&&!p.quarterly(),"offers",future||p.quarterly()?List.of():offers,"pending",false));
            if(future)view.put("wechatNextPeriod",periods().nextNonOverlappingStart(owner).orElseThrow().toString());
        }
        var gift=gifts.summary(owner,now()).filter(JdbcMembershipGifts.Gift::active);
        if(open&&gift.isPresent()&&active.isEmpty()&&!future&&pending.isEmpty()
                && !Boolean.TRUE.equals(view.get("canStop"))&&!view.containsKey("pendingCheckoutId")) {
            var giftedPlan=plan(gift.get().plan());
            view.put("wechatGiftPlans",StripeMemberships.PLANS.stream().filter(p->p.priceMinor()>=giftedPlan.priceMinor()).toList());
        }
        pending.stream().filter(q->!"TOPUP".equals(q.get("kind"))).findFirst().ifPresent(q->{
            view.put("wechatPendingOrderId",q.get("order_id"));view.put("wechatPendingQuote",view(q));
        });
    }
    /** Monthly/upgrade refunds do not use the generic permanent-credit refund calculator. */
    StripePaymentService.Resolution refund(Map<String,Object> order,JsonNode refund) {
        var q=orderQuote((String)order.get("id"));
        if(q==null || "TOPUP".equals(q.get("kind")))return null;
        String owner=(String)q.get("owner_id"),intent=(String)order.get("provider_capture_id");
        String chargeId=id(refund.path("charge"));
        if(Set.of("failed","canceled").contains(refund.path("status").asString()))
            return new StripePaymentService.Resolution(true,"wechat-refund-failed:"+refund.path("id").asString(),
                ()->db.update("UPDATE wechat_payment_quote SET review_required=TRUE WHERE id=?",q.get("id")),owner);
        if(!"succeeded".equals(refund.path("status").asString()))
            return StripePaymentService.Resolution.pending("wechat-refund-check:"+refund.path("id").asString(),()->{},owner);
        require(!chargeId.isEmpty(),"退款原始交易缺失");
        JsonNode charge=gateway.retrieveCharge(chargeId);
        require(chargeId.equals(id(charge)) && intent.equals(id(charge.path("payment_intent"))) && charge.path("paid").asBoolean()
            && charge.path("livemode").isBoolean() && charge.path("livemode").asBoolean()==gateway.isLive()
            && "cny".equals(charge.path("currency").asString()) && charge.path("amount").asLong(-1)==((Number)q.get("cny_minor")).longValue()
            && charge.path("amount_refunded").isIntegralNumber(),"退款收款凭据不匹配");
        long returned=charge.path("amount_refunded").asLong(-1),total=((Number)q.get("cny_minor")).longValue();
        require(returned>=refund.path("amount").asLong(Long.MAX_VALUE)&&returned<=total,"退款金额不匹配");
        return new StripePaymentService.Resolution(true,"wechat-refund:"+refund.path("id").asString(),()->tx.executeWithoutResult(t->{
            lock(owner);
            applyRefund(quoteRow((String)q.get("id"),owner),returned);
        }),owner);
    }
    private static String paymentIntentId(JsonNode payment) {
        return "payment_intent".equals(payment.path("object").asString(""))?id(payment):id(payment.path("payment_intent"));
    }
    private static String id(JsonNode n) { return n.isString()?n.asString():n.path("id").asString(""); }
    private static String membershipReturn(String value,String status) {
        var uri=java.net.URI.create(value.replace("{CHECKOUT_SESSION_ID}","QF_SESSION_PLACEHOLDER"));
        String query=uri.getRawQuery();
        String result=uri.getScheme()+"://"+uri.getRawAuthority()+uri.getRawPath()+"?"+(query==null||query.isEmpty()?"":query+"&")+"membership="+status;
        if(uri.getRawFragment()!=null)result+="#"+uri.getRawFragment();
        return result.replace("QF_SESSION_PLACEHOLDER","{CHECKOUT_SESSION_ID}");
    }
    void reconcileRefunds(java.util.function.BiConsumer<String,String> enqueue) {
        if(!installed())return;
        var due=db.queryForList("SELECT q.id,o.provider_capture_id FROM wechat_payment_quote q JOIN payment_order o ON o.id=q.order_id WHERE q.merchant=? AND q.environment=? AND o.provider=? AND o.status='PAID' AND q.next_check<=CURRENT_TIMESTAMP(6) ORDER BY q.next_check,q.id LIMIT 5",gateway.merchantId(),gateway.environment(),gateway.provider());
        for(var row:due) {
            if(db.update("UPDATE wechat_payment_quote SET next_check=TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP(6)) WHERE id=? AND next_check<=CURRENT_TIMESTAMP(6)",row.get("id"))!=1)continue;
            try {
                var intent=gateway.retrievePaymentIntent((String)row.get("provider_capture_id"));
                require(Objects.equals(row.get("provider_capture_id"),id(intent)),"付款身份不匹配");
                String charge=id(intent.path("latest_charge"));
                require(!charge.isBlank(),"原始交易缺失");
                var page=gateway.refundsForCharge(charge);
                require(page.path("data").isArray(),"退款列表缺失");
                for(var refund:page.path("data")) {
                    String reference=id(refund);
                    if(!reference.isBlank())enqueue.accept((String)row.get("id"),reference);
                }
            } catch(RuntimeException unavailable) { /* Leave the durable due time for the next pass; no financial state is inferred. */ }
        }
    }
    private static Timestamp timestamp(Instant value) { return value==null?null:Timestamp.from(value); }
    private static Instant instant(Object value) { return value==null?null:((Timestamp)value).toInstant(); }
}
