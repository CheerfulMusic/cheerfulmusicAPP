package com.qingfeng.music.server.payment;

import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.infrastructure.persistence.credits.JdbcFencedCreditsLedger;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.config.CreditSchemaReadiness;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Hosted card/Apple Pay and WeChat checkout using immutable server-owned offers. */
@Service
@Profile({"mysql", "test"})
public final class StripePaymentService implements VerifiedPaymentProcessor {
    private static final Set<String> EVENTS = Set.of(
        "checkout.session.completed", "checkout.session.async_payment_succeeded",
        "checkout.session.async_payment_failed", "checkout.session.expired",
        "payment_intent.succeeded", "payment_intent.payment_failed", "payment_intent.canceled",
        "refund.created", "refund.updated", "refund.failed", "charge.dispute.created",
        "charge.dispute.funds_withdrawn", "charge.dispute.updated", "charge.dispute.closed", "charge.dispute.funds_reinstated");
    private static final String ORDER_RECONCILE="stripe.order.reconcile";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CreditsLedger ledger;
    private final PaymentCatalog catalog;
    private final MemberPackOrders packs;
    private final StripePaymentMethods paymentMethods;
    private final PaymentAcceptanceOffers acceptanceOffers;
    private final StripeCheckoutGateway gateway;
    private final ObjectMapper json;
    private final PaymentInbox inbox;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DistributionPayments distributionPayments;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private StripeMemberships memberships;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WeChatPurchases wechat;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private WeChatH5Payments wechatH5;
    private org.springframework.beans.factory.ObjectProvider<DistributionCheckoutAttempts> releaseAttempts;

    @org.springframework.beans.factory.annotation.Autowired
    void releaseAttempts(org.springframework.beans.factory.ObjectProvider<DistributionCheckoutAttempts> attempts) {
        this.releaseAttempts = attempts;
    }
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<DistributionFinancialEvents> releaseFunds;
    private java.time.Clock reconciliationClock=java.time.Clock.systemUTC();
    private StripeCheckoutRequests requests() { return new StripeCheckoutRequests(db,gateway); }
    @Value("${qingfeng.singer.limited:false}") private boolean checkoutPaused;
    @Value("${qingfeng.stripe.initial-reconcile-delay-seconds:0}") private int initialReconcileDelaySeconds;
    @Value("${qingfeng.stripe.enabled:false}") private boolean enabled;
    @Value("${qingfeng.stripe.accepting-new-orders:false}") private boolean acceptingNewOrders;
    @Value("${qingfeng.stripe.canary-owner-ids:}") private String canaryOwnerIds="";
    @Value("${qingfeng.payment.legacy-orders-read-only:false}") private boolean legacyOrdersReadOnly;

    public StripePaymentService(JdbcTemplate db, TransactionTemplate tx, CreditsLedger ledger,
                                PaymentCatalog catalog, StripeCheckoutGateway gateway, ObjectMapper json) {
        this(db,tx,ledger,catalog,gateway,json,new PaymentInbox(db,tx));
    }
    public StripePaymentService(JdbcTemplate db, TransactionTemplate tx, CreditsLedger ledger,
                                PaymentCatalog catalog, StripeCheckoutGateway gateway, ObjectMapper json, PaymentInbox inbox) {
        this(db,tx,ledger,catalog,gateway,json,inbox,new org.springframework.core.env.StandardEnvironment());
    }
    @org.springframework.beans.factory.annotation.Autowired
    public StripePaymentService(JdbcTemplate db, TransactionTemplate tx, CreditsLedger ledger,
                                PaymentCatalog catalog, StripeCheckoutGateway gateway, ObjectMapper json, PaymentInbox inbox,
                                org.springframework.core.env.Environment environment) {
        this.db=db; this.tx=tx; this.ledger=ledger; this.catalog=catalog; this.gateway=gateway; this.json=json; this.inbox=inbox;
        this.packs=new MemberPackOrders(db,ledger);
        this.paymentMethods=new StripePaymentMethods(catalog,environment);
        this.acceptanceOffers=new PaymentAcceptanceOffers(environment);
    }
    public record Resolution(boolean verified,String evidenceId,Runnable apply,String ownerId,boolean pending){
        public Resolution(boolean verified,String evidenceId,Runnable apply,String ownerId){this(verified,evidenceId,apply,ownerId,false);}
        public Resolution(boolean verified,String evidenceId,Runnable apply){this(verified,evidenceId,apply,null,false);}
        public static Resolution pending(String evidenceId,Runnable apply,String ownerId){return new Resolution(true,evidenceId,apply,ownerId,true);}
    }
    @Override public String provider(){return gateway.provider();}

    @Value("${qingfeng.stripe.reuse-schema-check:false}")
    private boolean reuseSchemaCheck;
    @Value("${qingfeng.stripe.complete-recovery-on-paid-callback:false}")
    private boolean completeRecoveryOnPaidCallback;
    private record VerifiedSchema(String identity, long checkedAt) {}
    private volatile VerifiedSchema verifiedSchema;

    private String activeWriterIdentity() {
        return db.queryForObject("""
                SELECT CONCAT(@@server_uuid, '/', DATABASE(), '/', p.epoch)
                FROM p0_credit_writer_policy p JOIN p0_credit_cutover_state c ON c.id=p.id
                WHERE p.id=1 AND p.protocol=3 AND CHAR_LENGTH(p.epoch)>0
                  AND c.status='ACTIVE' AND c.activated_at IS NOT NULL
                """, String.class);
    }

    private boolean verifiedRecently(VerifiedSchema snapshot, String identity) {
        return snapshot != null && snapshot.identity().equals(identity)
                && System.nanoTime() - snapshot.checkedAt() < Duration.ofSeconds(1).toNanos();
    }

    private boolean financialSchemaReady() {
        if (!reuseSchemaCheck) return CreditSchemaReadiness.ready(db);
        String identity = activeWriterIdentity();
        if (verifiedRecently(verifiedSchema, identity)) return true;
        synchronized (this) {
            if (verifiedRecently(verifiedSchema, identity)) return true;
            verifiedSchema = null;
            // Pin the identity and the full inspection to the same database connection.
            VerifiedSchema checked = tx.execute(status -> {
                String writer = activeWriterIdentity();
                if (!CreditSchemaReadiness.ready(db) || !identity.equals(writer)) return null;
                return new VerifiedSchema(writer, System.nanoTime());
            });
            verifiedSchema = checked;
            return checked != null;
        }
    }

    boolean schemaReady() {
        if (gateway.acceptsLocalCallbacks())
            return Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection ->
                    connection.getMetaData().getURL().startsWith("jdbc:h2:mem:distribution_acceptance_")));
        if (!(ledger instanceof JdbcFencedCreditsLedger) || !enabled || !gateway.configured()) return false;
        try {
            if(!financialSchemaReady())return false;
            Integer otherModePending=db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE provider IN ('STRIPE_SANDBOX','STRIPE_LIVE') AND provider<>? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')",Integer.class,gateway.provider());
            return otherModePending!=null && otherModePending==0;
        } catch (RuntimeException missingMigration) { return false; }
    }

    public Map<String,Object> catalog() {
        return catalog(null);
    }

    public Map<String,Object> catalog(CreatorPrincipal creator) {
        boolean open=schemaReady() && purchaseAllowed(creator);
        boolean privateAcceptance=creator!=null&&acceptanceOffers.exclusiveFor(creator.id(),acceptingNewOrders);
        var methods=privateAcceptance?paymentMethods.acceptanceCatalog(open):paymentMethods.catalog(open);
        if (catalog.memberPacksEnabled() && !privateAcceptance) {
            boolean schemaReady = packs.schemaReady();
            var quote = schemaReady ? packs.quote(creator == null ? null : creator.id(), MemberPackOrders.STRIPE_WINDOW) : null;
            boolean canBuy = open && quote != null && quote.canBuy() && requests().installed();
            var result = new LinkedHashMap<String,Object>();
            result.put("memberPacks",true);
            var example = schemaReady && packs.customReady()
                ? PaymentCatalog.customMemberExample(quote == null ? 0 : quote.remainderCents()) : null;
            if (example != null) result.put("customPackV1", PaymentCatalog.CUSTOM_RATE);
            result.put("customPackChannelMaxCents", StripePaymentMethods.MAX_USD_CENTS);
            result.put("memberPackSchemaReady",schemaReady);
            result.put("enabled",canBuy);
            result.put("packages",example == null ? catalog.purchasePackages().stream().map(PaymentCatalog.Package::asMap).toList() : List.of(example.asMap()));
            var packMethods=example == null ? paymentMethods.catalog(canBuy) : paymentMethods.customCatalog(canBuy,example);
            if(wechat!=null && wechat.available()) {
                var displayed=result.get("packages");
                packMethods=packMethods.stream().map(method->{
                    if(!"wechat_pay".equals(method.get("id")))return method;
                    return Map.<String,Object>of("id","wechat_pay","enabled",canBuy,"reason",canBuy?"":"PAYMENTS_CLOSED",
                        "currencies",List.of("USD"),"currencyOptions",List.of(Map.of("currency","USD","enabled",true,"reason","")),
                        "packages",displayed,"requiresCompatibleDevice",false,"quotedCny",true);
                }).toList();
            }
            result.put("paymentMethods",packMethods);
            if (quote != null) result.put("topupPeriod",quote);
            return result;
        }
        if(open&&privateAcceptance){
            methods=methods.stream().map(method->{
                String channel=(String)method.get("id");
                var result=new LinkedHashMap<String,Object>(method);
                result.put("packages",List.of());
                acceptanceOffers.offer(creator.id(),channel).filter(pack->Boolean.TRUE.equals(method.get("enabled"))
                    && ((List<?>)method.get("currencies")).contains(pack.currency())).ifPresent(pack->{
                    result.put("currencies",List.of(pack.currency()));
                    result.put("currencyOptions",List.of(Map.of("currency",pack.currency(),"enabled",true,"reason","")));
                    if(acceptanceOffers.unused(db,creator.id(),pack.id(),provider()))
                        result.put("packages",List.of(acceptanceOffers.view(pack,channel)));
                });return Map.copyOf(result);
            }).toList();
        }
        return Map.of("enabled",open,"packages",open&&!privateAcceptance?paymentMethods.legacyPackages().stream().map(PaymentCatalog.Package::asMap).toList():List.of(),
            "paymentMethods",methods);
    }

    /** Internal first-payment verification uses authenticated principals, never a request owner field. */
    boolean membershipSalesAllowed(CreatorPrincipal creator) {
        return creator!=null && purchaseAllowed(creator)
                && !acceptanceOffers.exclusiveFor(creator.id(),acceptingNewOrders) && schemaReady();
    }

    private boolean purchaseAllowed(CreatorPrincipal creator) {
        if(acceptingNewOrders)return true;
        if(creator==null||creator.id()==null||canaryOwnerIds==null||canaryOwnerIds.isBlank())return false;
        String[] owners=canaryOwnerIds.split(",",-1);
        if(owners.length>3)return false;
        for(String owner:owners)if(!owner.trim().matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))return false;
        return Arrays.stream(owners).map(String::trim).anyMatch(creator.id()::equals);
    }

    public Map<String,Object> create(CreatorPrincipal creator, String packageId) {
        return create(creator,packageId,null);
    }

    boolean passAllowed(CreatorPrincipal creator,String method) {
        return ("card".equals(method)||"apple_pay".equals(method)) && enabled && !checkoutPaused
            && membershipSalesAllowed(creator) && paymentMethods.acceptanceCatalog(true).stream()
                .anyMatch(m->method.equals(m.get("id")) && Boolean.TRUE.equals(m.get("enabled")));
    }

    Map<String,Object> createPass(CreatorPrincipal creator,WeChatPurchases.Pass request) {
        if(wechat==null || !passAllowed(creator,request.paymentMethod()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"付款方式未开放");
        var order=wechat.reservePass(creator,request,gateway.provider(),gateway.merchantId(),gateway.environment(),
            row->enqueueOrderReconciliation(row,true));
        return resume(creator,order.id());
    }

    String wechatH5Origin() { return wechatH5 == null ? null : wechatH5.availableOrigin(); }

    Map<String,Object> createWeChat(CreatorPrincipal creator,String quoteId) {
        return createWeChat(creator,quoteId,false);
    }

    Map<String,Object> createWeChat(CreatorPrincipal creator,String quoteId,boolean mobileH5) {
        if(checkoutPaused || !membershipSalesAllowed(creator)||wechat==null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"微信付款暂未开放");
        if (ownsWechatH5(creator, quoteId)) return viewWechatH5(creator.id(), quoteId, true, false);
        if (mobileH5 && wechatH5 == null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"手机微信支付暂不可用");
        String id = mobileH5 ? wechatH5.reserve(creator, quoteId)
                : wechat.reserveQr(creator, quoteId, row -> enqueueOrderReconciliation(row, true));
        return resume(creator,id);
    }

    private boolean ownsWechatH5(CreatorPrincipal creator, String id) {
        return creator != null && wechatH5 != null && wechatH5.owns(creator.id(), id);
    }

    private Map<String,Object> viewWechatH5(String owner, String id, boolean resume, boolean cancel) {
        var result = wechatH5.order(owner, id, resume, cancel);
        var view = orderView(id, result.order());
        if (result.redirect() != null && result.mobileOrigin() != null) {
            view.put("wechatH5Url", result.redirect());
            view.put("mobileH5Origin", result.mobileOrigin());
        }
        return view;
    }

    public Map<String,Object> create(CreatorPrincipal creator, String packageId,String paymentMethod) {
        return create(creator,packageId,paymentMethod,null);
    }

    public Map<String,Object> create(CreatorPrincipal creator, String packageId,String paymentMethod,String periodRef) {
        if (!schemaReady() || !purchaseAllowed(creator)) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"充值暂未开放");
        if(creator==null||creator.id()==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (catalog.memberPacksEnabled() && !PaymentAcceptanceOffers.isAcceptance(packageId)) {
            if (!PaymentCatalog.isMemberPack(packageId)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请选择会员增量包");
            packs.requireSchema();
            packs.requireCurrentOffer(packageId);
            packs.requireQuote(creator.id(),periodRef,MemberPackOrders.STRIPE_WINDOW);
            requests().requireInstalled();
        }
        if(acceptanceOffers.exclusiveFor(creator.id(),acceptingNewOrders)&&!PaymentAcceptanceOffers.isAcceptance(packageId))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"PAYMENT_ACCEPTANCE_PRIVATE_SKU_REQUIRED");
        var offer=PaymentAcceptanceOffers.isAcceptance(packageId)
            ?paymentMethods.selectAcceptance(acceptanceOffers.select(creator.id(),packageId,paymentMethod),paymentMethod)
            :paymentMethods.select(packageId,paymentMethod);
        gateway.verifyNewPurchase(StripePaymentMethods.checkoutMethodForStoredOffer(offer.id()),offer.currency());
        var selected=new PaymentCatalog.Package(offer.id(),offer.title(),offer.amount(),offer.currency(),offer.credits());
        String id=UUID.randomUUID().toString();
        reserve(creator.id(),id,selected,periodRef);
        return createOrResume(creator.id(),id);
    }

    private void reserve(String owner,String id,PaymentCatalog.Package pack,String periodRef) {
        tx.executeWithoutResult(s->{
            if(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            if (!PaymentCatalog.isMemberPack(pack.id())) {
                Integer identities=db.queryForObject("SELECT (SELECT COUNT(*) FROM creator_google_identity WHERE creator_id=?) + (SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=?)",Integer.class,owner,owner);
                if(identities==null||identities==0) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"请先登录账号");
            }
            acceptanceOffers.requireReservation(db,owner,pack.id(),provider());
            Integer pending;
            if(legacyOrdersReadOnly){
                var boundary=db.queryForObject("SELECT activated_at FROM p0_credit_cutover_state WHERE id=1 AND status='ACTIVE'",java.sql.Timestamp.class);
                if(boundary==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"积分切换尚未完成");
                pending=db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE creator_id=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING') AND created_at>?",Integer.class,owner,boundary);
            }else pending=db.queryForObject("SELECT COUNT(*) FROM payment_order WHERE creator_id=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')",Integer.class,owner);
            if(pending!=null&&pending>0) throw new ResponseStatusException(HttpStatus.CONFLICT,"已有待核对订单，请先查看订单状态");
            db.update("INSERT INTO payment_order(id,creator_id,package_id,amount,currency,credits,status,created_at,provider) VALUES(?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6),?)",
                id,owner,pack.id(),pack.amount(),pack.currency(),pack.credits(),"CREATING",gateway.provider());
            if (PaymentCatalog.isMemberPack(pack.id())) {
                packs.reserve(owner,id,pack.id(),periodRef,MemberPackOrders.STRIPE_WINDOW);
                var row=db.queryForMap("SELECT * FROM payment_order WHERE id=?",id);
                String title=row.get("credits")+" membership credits (expires "+MemberPackOrders.end(row)+")";
                requests().save(StripeCheckoutRequests.PACK,id,gateway.packRequest(id,title,pack.amount(),pack.currency(),
                    StripePaymentMethods.checkoutMethodForStoredOffer(pack.id()),(String)row.get("topup_period_ref"),MemberPackOrders.checkoutDeadline(row)));
            }
            // Capture the original merchant and financial snapshot before any remote POST.
            // This joins the order transaction, so no order can lose its recovery pointer.
            enqueueOrderReconciliation(db.queryForMap("SELECT * FROM payment_order WHERE id=? AND provider=?",id,provider()),true);
        });
    }

    private Map<String,Object> createOrResume(String owner,String id) {
        var row=checkExpiredUnlinkedPack(ownedOrder(owner,id));
        if(nativeQrSnapshot(row)!=null)return nativeQrView(row,false);
        String status=(String)row.get("status");
        if ("PAID".equals(status) || (MemberPackOrders.isPack(row) && "CANCELLED".equals(status))) return orderView(id,row);
        if (!Set.of("CREATING","PENDING").contains(status)) throw new ResponseStatusException(HttpStatus.CONFLICT,"订单已结束或需要人工核对");
        String sessionId=(String)row.get("provider_link_id");
        JsonNode session;
        if (sessionId==null) {
            Instant created=((java.sql.Timestamp)row.get("created_at")).toInstant();
            // Stripe idempotency records are time-bounded. Never issue a new remote create after the
            // safe replay window; that old order must be reconciled manually instead of risking a duplicate charge.
            if (Duration.between(created,Instant.now()).compareTo(Duration.ofHours(20))>=0)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"创建结果未知，订单需要人工核对");
            try {
                String method=StripePaymentMethods.checkoutMethodForStoredOffer((String)row.get("package_id"));
                // Preserve the original card API and its exact idempotency request for legacy orders.
                if (wechat!=null && wechat.orderQuote(id)!=null) {
                    var snapshot=requests().find(StripeCheckoutRequests.PACK,id);
                    if(snapshot==null)throw new IllegalStateException("WeChat immutable request is missing");
                    if(Long.parseLong(snapshot.get("expires_at"))<Instant.now().plusSeconds(1800).getEpochSecond())
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"报价付款时间已结束，请核对原订单");
                    session=gateway.frozenCheckout(StripeCheckoutRequests.PACK,id,snapshot);
                } else if (MemberPackOrders.isPack(row)) {
                    long deadline = MemberPackOrders.checkoutDeadline(row);
                    if (!packs.payable(row) || deadline < Instant.now().plusSeconds(1800).getEpochSecond())
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"此订单付款时间已结束，请刷新订单状态");
                    String title = row.get("credits") + " membership credits (expires " + MemberPackOrders.end(row) + ")";
                    var snapshot=requests().find(StripeCheckoutRequests.PACK,id);
                    session = snapshot==null?gateway.createPackSession(id,title,(BigDecimal)row.get("amount"),(String)row.get("currency"),
                            method,(String)row.get("topup_period_ref"),deadline):gateway.frozenCheckout(StripeCheckoutRequests.PACK,id,snapshot);
                } else {
                    session="card".equals(method)
                        ?gateway.createSession(id,"Qingfeng music credits",(BigDecimal)row.get("amount"),(String)row.get("currency"))
                        :gateway.createSession(id,"Qingfeng music credits",(BigDecimal)row.get("amount"),(String)row.get("currency"),method);
                }
            } catch (StripeCheckoutGateway.StripeRemoteException failure) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"支付创建结果待核对，请勿重复下单");
            }
            sessionId=text(session.path("id"));
            String url=text(session.path("url"));
            if (sessionId.isBlank()||!trustedCheckoutUrl(url)) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"支付链接无效，请核对原订单。");
            String finalSessionId=sessionId;
            db.update("UPDATE payment_order SET provider_link_id=?,status=CASE WHEN status IN ('CREATING','CREATION_UNKNOWN') THEN 'PENDING' ELSE status END WHERE id=? AND provider=? AND (provider_link_id IS NULL OR provider_link_id=?)",
                sessionId,id,gateway.provider(),sessionId);
            row=ownedOrder(owner,id);
            if (!finalSessionId.equals(row.get("provider_link_id"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"支付订单关联不匹配");
            return Map.of("orderId",id,"status",row.get("status"),"checkoutUrl",url);
        }
        session=gateway.retrieveSession(sessionId);
        settleIfPaid(id,sessionId,session);
        row=ownedOrder(owner,id);
        if ("PAID".equals(row.get("status"))) return orderView(id,row);
        String url=text(session.path("url"));
        if ("open".equals(text(session.path("status")))&&trustedCheckoutUrl(url)&&packs.payable(row))
            return Map.of("orderId",id,"status",row.get("status"),"checkoutUrl",url);
        if ("expired".equals(text(session.path("status")))) {
            db.update("UPDATE payment_order SET status='CANCELLED' WHERE id=? AND provider=? AND status IN ('CREATING','PENDING')",id,gateway.provider());
            row=ownedOrder(owner,id);
        }
        return orderView(id,row);
    }

    public Map<String,Object> order(CreatorPrincipal creator,String id) {
        if (ownsWechatH5(creator, id)) return viewWechatH5(creator.id(), id, false, false);
        var row=checkExpiredUnlinkedPack(ownedOrder(creator.id(),id));
        if(nativeQrSnapshot(row)!=null) {
            if(row.get("provider_link_id")!=null && Set.of("CREATING","CREATION_UNKNOWN","PENDING").contains(row.get("status"))) {
                try { nativeQrResolution(row,false).apply().run(); }
                catch(StripeCheckoutGateway.StripeRemoteException unavailable) { /* The durable worker retries. */ }
            }
            return orderView(id,ownedOrder(creator.id(),id));
        }
        String session=(String)row.get("provider_link_id");
        if (session!=null && !"PAID".equals(row.get("status"))) {
            try { settleIfPaid(id,session,gateway.retrieveSession(session)); }
            catch (StripeCheckoutGateway.StripeRemoteException unavailable) { /* show local state; reconciliation continues */ }
            row=ownedOrder(creator.id(),id);
        }
        return orderView(id,row);
    }

    public Map<String,Object> resume(CreatorPrincipal creator,String id) {
        if(checkoutPaused) return order(creator,id);
        if (ownsWechatH5(creator, id)) return viewWechatH5(creator.id(), id, true, false);
        if (!schemaReady()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"订单核对暂不可用");
        return createOrResume(creator.id(),id);
    }

    /** Cancellation closes Checkout, never refunds money or deletes financial history. */
    public Map<String,Object> cancel(CreatorPrincipal creator,String id) {
        if (ownsWechatH5(creator, id)) return viewWechatH5(creator.id(), id, false, true);
        String owner=creator.id();
        var row=checkExpiredUnlinkedPack(ownedOrder(owner,id));
        if(nativeQrSnapshot(row)!=null)return nativeQrView(row,true);
        if ("PAID".equals(row.get("status")) || ("CANCELLED".equals(row.get("status"))
                && MemberPackOrders.isPack(row) && row.get("provider_link_id")==null)) return orderView(id,row);
        if (!schemaReady()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"订单核对暂不可用");
        String sessionId=(String)row.get("provider_link_id");
        if (sessionId==null || sessionId.isBlank())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"创建结果未知，暂不能取消，请核对订单");
        JsonNode session=gateway.retrieveSession(sessionId);
        verifyCancellationSession(row,sessionId,session);
        if ("open".equals(text(session.path("status"))) && "unpaid".equals(text(session.path("payment_status")))) {
            try { gateway.expireSession(sessionId); }
            catch (StripeCheckoutGateway.StripeRemoteException uncertain) {
                // Payment or another cancellation may have won the race. Only fresh supplier facts decide.
            }
            session=gateway.retrieveSession(sessionId);
            verifyCancellationSession(row,sessionId,session);
        }
        if ("complete".equals(text(session.path("status"))) && "paid".equals(text(session.path("payment_status")))) {
            settleIfPaid(id,sessionId,session);
            return orderView(id,ownedOrder(owner,id));
        }
        if (!"expired".equals(text(session.path("status"))) || !"unpaid".equals(text(session.path("payment_status"))))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"支付处理中或状态尚未确认，暂不能取消");
        // No supplier I/O under locks; same owner -> order sequence as settlement.
        tx.executeWithoutResult(state->{
            if(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).size()!=1)
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            var rows=db.queryForList("SELECT * FROM payment_order WHERE id=? AND provider=? FOR UPDATE",id,gateway.provider());
            if(rows.size()!=1 || !owner.equals(rows.get(0).get("creator_id")) || !sessionId.equals(rows.get(0).get("provider_link_id")))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"支付订单关联不匹配");
            db.update("UPDATE payment_order SET status='CANCELLED' WHERE id=? AND creator_id=? AND provider=? AND provider_link_id=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')",
                id,owner,gateway.provider(),sessionId);
        });
        return orderView(id,ownedOrder(owner,id));
    }

    private void verifyCancellationSession(Map<String,Object> row,String sessionId,JsonNode session) {
        verifySession(row,session);
        if(!sessionId.equals(text(session.path("id"))) || !session.path("livemode").isBoolean())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Checkout identity mismatch");
    }

    public Map<String,Object> orders(CreatorPrincipal creator) {
        return orders(creator,0);
    }
    public Map<String,Object> orders(CreatorPrincipal creator,int page) {
        int offset=PaymentOrderPages.offset(page);
        var rows = wechatH5 == null || !wechatH5.configured()
                ? db.queryForList("""
                    SELECT * FROM payment_order WHERE creator_id=? AND provider=?
                    ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?
                    """, creator.id(), gateway.provider(), PaymentOrderPages.SIZE+1, offset)
                : db.queryForList("""
                    SELECT o.* FROM payment_order o LEFT JOIN wechat_h5_payment h ON h.order_id=o.id
                    WHERE o.creator_id=? AND (o.provider=? OR
                        (o.provider=? AND h.merchant=? AND h.environment=?))
                    ORDER BY o.created_at DESC,o.id DESC LIMIT ? OFFSET ?
                    """, creator.id(), gateway.provider(), wechatH5.provider(), wechatH5.merchant(),
                        wechatH5.environment(), PaymentOrderPages.SIZE+1, offset);
        var views = rows.stream().map(row -> {
                var view=orderView((String)row.get("id"),row);
                view.put("createdAt",((java.sql.Timestamp)row.get("created_at")).toInstant().toString());
                return view;
            }).toList();
        return PaymentOrderPages.view(views);
    }

    public Map<String,Object> webhook(String signature,byte[] rawBody) {
        return webhook(signature,rawBody,()->{});
    }

    public Map<String,Object> webhook(String signature,byte[] rawBody,Runnable verifiedAdmission) {
        // Authenticate the raw body before interpreting any pointer. Invalid supported input
        // stays a client error even when the durable settlement schema is unavailable.
        JsonNode event=gateway.verifyWebhook(rawBody,signature);
        verifiedAdmission.run();
        String type=text(event.path("type"));
        JsonNode object=event.path("data").path("object");
        String resource=text(object.path("id"));
        if (EVENTS.contains(type)&&resource.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Stripe event resource id missing");
        if (!schemaReady()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Stripe webhook settlement is not ready");
        if (memberships != null && StripeMemberships.isMembershipEvent(type, object)) {
            if ("invoice.paid".equals(type)) recordPointer(text(event.path("id")), type, resource);
            else memberships.signal(type, object);
            return Map.of("received",true);
        }
        if (type.startsWith("checkout.session.") && "subscription".equals(text(object.path("mode"))))
            return Map.of("received",true,"ignored",true);
        if (type.startsWith("payment_intent.") && !isDistributionQrReference(text(object.path("metadata").path("distribution_wechat_qr")))
                && !text(object.path("metadata").path("qf_recharge_wechat_qr")).matches("[0-9a-f-]{36}"))
            return Map.of("received",true,"ignored",true);
        if (!EVENTS.contains(type)) return Map.of("received",true,"ignored",true);
        String eventId=text(event.path("id"));
        recordPointer(eventId,type,resource);
        return Map.of("received",true);
    }

    void recordPointer(String eventId,String type,String resource) {
        if(!(EVENTS.contains(type) || "invoice.paid".equals(type)) || !resource.matches("[A-Za-z0-9_]{1,128}"))throw new IllegalArgumentException("Invalid Stripe event pointer");
        // Stable ordering keeps duplicate event fingerprints identical across JVM restarts.
        Map<String,String> pointer=new TreeMap<>(Map.of("event",eventId,"resource",resource,"provider","STRIPE",
            "merchant",gateway.merchantId(),"environment",gateway.environment()));
        try {
            inbox.acceptVerified(provider(),gateway.merchantId(),gateway.environment(),eventId,type,json.writeValueAsString(pointer));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Stripe event could not be durably recorded");
        }
    }

    /** Compatibility alias; the sole durable worker is the shared PaymentInboxRunner. */
    public boolean reconcileOne(){return processNextEvent();}
    @Override public boolean processNextEvent() {
        if (!schemaReady()) return false;
        var claimed=inbox.claim(provider(),gateway.merchantId(),gateway.environment());
        if(claimed.isEmpty())return false;
        var delivery=claimed.get();
        try{
            JsonNode pointer=json.readTree(delivery.payload());
            if (!"STRIPE".equals(text(pointer.path("provider")))
                || !gateway.merchantId().equals(text(pointer.path("merchant")))
                || !gateway.environment().equals(text(pointer.path("environment")))
                || !delivery.eventId().equals(text(pointer.path("event"))))
                throw new IllegalStateException("Stripe merchant or environment changed");
            String resource=text(pointer.path("resource")),kind=delivery.type();
            if(resource.isBlank()||!(EVENTS.contains(kind)||"invoice.paid".equals(kind)||ORDER_RECONCILE.equals(kind)))throw new IllegalStateException("Unsupported Stripe event");
            Resolution result;
            if(ORDER_RECONCILE.equals(kind))result=reconcileOrder(pointer);
            else if ("invoice.paid".equals(kind) && memberships != null) result=memberships.verifyInvoice(resource);
            else if (kind.startsWith("checkout.session.")) result=reconcileSession(kind,resource,delivery.eventId());
            else if (kind.startsWith("payment_intent.")) result=reconcileDistributionQr(resource);
            else if (kind.startsWith("refund.")) result=reconcileRefund(kind, resource);
            else if (kind.startsWith("charge.dispute.")) result=reconcileDispute(kind, resource);
            else throw new IllegalStateException("Unsupported Stripe event");
            if(result==null||!result.verified()||result.evidenceId()==null||result.evidenceId().isBlank()||result.apply()==null||result.ownerId()==null||result.ownerId().isBlank())throw new IllegalStateException("AUTHORITATIVE_STATE_UNKNOWN");
            if(result.pending())inbox.waitForProvider(delivery,result.ownerId(),result.apply(),result.evidenceId());
            else inbox.completeOwned(delivery,result.ownerId(),result.apply(),result.evidenceId());
        }catch(RuntimeException failed){inbox.retry(delivery,failed);}
        return true;
    }

    /**
     * Repair missing callbacks without requiring a browser or creating another checkout.
     * Each pass has ten local candidates; the durable Inbox owns retries, leases and review.
     */
    @Override public void reconcileOrders(){
        if(!schemaReady())return;
        if(wechat!=null)wechat.reconcileRefunds((order,refund)->{
            // A distinct hourly observation rechecks asynchronous refunds and missed callbacks.
            String observation=order+":"+refund+":"+(Instant.now().getEpochSecond()/3600);
            recordPointer("wechat-refund-sweep-"+UUID.nameUUIDFromBytes(observation.getBytes(java.nio.charset.StandardCharsets.UTF_8)),"refund.updated",refund);
        });
        if (distributionPayments != null) distributionPayments.reconcilePending();
        if (releaseAttempts != null) releaseAttempts.ifAvailable(attempts -> attempts.reconcilePending(false));
        var candidates=db.queryForList("SELECT * FROM payment_order WHERE provider=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING') AND created_at<=TIMESTAMPADD(MINUTE,-5,CURRENT_TIMESTAMP) AND (reconcile_after IS NULL OR reconcile_after<=CURRENT_TIMESTAMP) ORDER BY reconcile_after,created_at,id LIMIT 10",provider());
        for(var row:candidates){
            String orderId=(String)row.get("id");
            if(db.update("UPDATE payment_order SET reconcile_after=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP) WHERE id=? AND provider=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING') AND (reconcile_after IS NULL OR reconcile_after<=CURRENT_TIMESTAMP)",orderId,provider())!=1)continue;
            String eventId=orderReconcileId(orderId);
            var known=db.queryForList("SELECT merchant_scope,env_scope FROM payment_webhook_inbox WHERE provider=? AND event_id=?",provider(),eventId);
            if(!known.isEmpty()){
                // Never adopt a previously bound order after changing the merchant secret.
                if(known.size()!=1||!gateway.merchantId().equals(known.get(0).get("merchant_scope"))||!gateway.environment().equals(known.get(0).get("env_scope")))
                    markReconcileOrder(row,"STRIPE_ORDER_SCOPE_REVIEW_REQUIRED",false);
                continue;
            }
            // Historical orders did not record the original merchant. Preserve them for
            // explicit evidence review rather than manufacture that missing snapshot.
            enqueueOrderReconciliation(row,false);
        }
        if (memberships != null) {
            memberships.reconcileDue(invoice -> {
                // A completed pre-migration grant does not prove the invoice has a financial binding.
                String prefix = memberships.financialTrackingInstalled() ? "membership-funding-invoice-" : "membership-invoice-";
                var key = UUID.nameUUIDFromBytes(invoice.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                recordPointer(prefix + key, "invoice.paid", invoice);
            });
        }
    }
    private static String orderReconcileId(String order){return "reconcile-order-"+order;}
    private void enqueueOrderReconciliation(Map<String,Object> row,boolean originalScope){
        String eventId=orderReconcileId((String)row.get("id"));
        inbox.acceptVerified(provider(),gateway.merchantId(),gateway.environment(),eventId,ORDER_RECONCILE,
                orderRecoveryPayload(row,originalScope), originalScope ? initialReconcileDelaySeconds : 0);
    }
    private String orderRecoveryPayload(Map<String,Object> row,boolean originalScope){
        String eventId=orderReconcileId((String)row.get("id"));
        var pointer=new TreeMap<String,Object>();
        pointer.put("event",eventId);pointer.put("resource",row.get("id"));pointer.put("provider","STRIPE");
        pointer.put("merchant",gateway.merchantId());pointer.put("environment",gateway.environment());
        pointer.put("owner",row.get("creator_id"));pointer.put("amount",((BigDecimal)row.get("amount")).toPlainString());
        pointer.put("currency",row.get("currency"));pointer.put("credits",((Number)row.get("credits")).longValue());
        pointer.put("package",row.get("package_id"));pointer.put("created",((java.sql.Timestamp)row.get("created_at")).toInstant().toEpochMilli());
        if (MemberPackOrders.isPack(row)) {
            pointer.put("period",row.get("topup_period_ref"));
            pointer.put("ends_at",MemberPackOrders.end(row).toString());
        }
        pointer.put("original_scope",originalScope);
        return json.writeValueAsString(pointer);
    }
    private Resolution reconcileOrder(JsonNode pointer){
        String id=text(pointer.path("resource")),owner=text(pointer.path("owner"));
        var row=ownedOrder(owner,id);
        if(!pointer.path("original_scope").isBoolean()||!pointer.path("original_scope").asBoolean())
            return Resolution.pending("stripe-order-original-scope-unverified:"+id,()->markReconcileOrder(row,"STRIPE_ORDER_SCOPE_REVIEW_REQUIRED",false),owner);
        if(!Objects.equals(row.get("id"),id)||!Objects.equals(row.get("creator_id"),owner)
            ||!Objects.equals(row.get("currency"),text(pointer.path("currency")))
            ||!Objects.equals(row.get("package_id"),text(pointer.path("package")))
            ||((BigDecimal)row.get("amount")).compareTo(new BigDecimal(text(pointer.path("amount"))))!=0
            ||((Number)row.get("credits")).longValue()!=exactInteger(pointer.path("credits"))
            ||((java.sql.Timestamp)row.get("created_at")).toInstant().toEpochMilli()!=exactInteger(pointer.path("created")))
            throw new IllegalStateException("Stripe original order snapshot changed");
        if (MemberPackOrders.isPack(row) && (!Objects.equals(row.get("topup_period_ref"),text(pointer.path("period")))
            || !MemberPackOrders.end(row).toString().equals(text(pointer.path("ends_at")))))
            throw new IllegalStateException("Stripe member pack period snapshot changed");
        if("PAID".equals(row.get("status")))return new Resolution(true,"stripe-order-already-paid:"+id,()->{},owner);
        if(!Set.of("CREATING","CREATION_UNKNOWN","PENDING").contains(row.get("status")))
            return new Resolution(true,"stripe-order-terminal:"+id,()->{},owner);
        if(nativeQrSnapshot(row)!=null)return nativeQrResolution(row,false);
        String session=(String)row.get("provider_link_id");
        if(session==null&&"CREATING".equals(row.get("status"))
            &&Duration.between(((java.sql.Timestamp)row.get("created_at")).toInstant(),Instant.now(reconciliationClock)).compareTo(Duration.ofMinutes(5))<0)
            return Resolution.pending("stripe-order-create-in-flight:"+id,()->{},owner);
        try{
            if(session==null){
                SessionPage page=findOriginalSession(row);
                if(page.progress()!=null)return Resolution.pending(page.progress(),()->markReconcileOrder(row,"STRIPE_CREATE_RESULT_UNKNOWN",true),owner);
                session=page.match();
                if(session==null && page.coversPackLifetime())
                    return new Resolution(true,"stripe-pack-no-session:"+id,()->closeUnlinkedPack(row),owner);
                if(session==null)return Resolution.pending("stripe-order-create-result-unknown:"+id,()->markReconcileOrder(row,"STRIPE_CREATE_RESULT_UNKNOWN",true),owner);
            }
            var fact=gateway.retrieveSession(session);
            if(!fact.path("livemode").isBoolean()||!fact.path("amount_total").isIntegralNumber())
                throw new IllegalStateException("Stripe reconciliation financial fields missing");
            verifySession(row,fact);
            if(!session.equals(text(fact.path("id"))))throw new IllegalStateException("Stripe reconciliation session identity mismatch");
            String resolvedSession=session;
            if("complete".equals(text(fact.path("status")))&&"paid".equals(text(fact.path("payment_status")))) {
                var receipt=prepareWechatReceipt(row,fact);
                return new Resolution(true,"stripe-order-reconciled:"+session,()->settle(id,resolvedSession,fact,null,receipt),owner);
            }
            if("expired".equals(text(fact.path("status")))&&"unpaid".equals(text(fact.path("payment_status"))))
                return new Resolution(true,"stripe-order-expired:"+session,()->linkReconciledSession(row,resolvedSession,"CANCELLED"),owner);
            if("unpaid".equals(text(fact.path("payment_status")))&&Set.of("open","complete").contains(text(fact.path("status"))))
                return Resolution.pending("stripe-order-awaiting-payment:"+session,()->linkReconciledSession(row,resolvedSession,"PENDING"),owner);
            return Resolution.pending("stripe-order-provider-state-unknown:"+session,()->markReconcileOrder(row,"STRIPE_RECONCILE_STATE_UNKNOWN",false),owner);
        }catch(StripeCheckoutGateway.StripeRemoteException unavailable){
            // A 404, timeout or provider error cannot prove that no funds were received.
            markReconcileOrder(row,"STRIPE_RECONCILE_PROVIDER_UNKNOWN",true);
            throw unavailable;
        }
    }
    // A status check can finish a missed background reconciliation, including for pre-existing orders.
    // Only the original durable merchant/period snapshot can authorize a provider lookup for this order.
    private Map<String,Object> checkExpiredUnlinkedPack(Map<String,Object> row) {
        if (!MemberPackOrders.isPack(row) || row.get("provider_link_id")!=null
                || !Set.of("CREATING","CREATION_UNKNOWN","PENDING").contains(row.get("status"))
                || Instant.now(reconciliationClock).getEpochSecond()<MemberPackOrders.checkoutDeadline(row)
                || !schemaReady()) return row;
        String owner=(String)row.get("creator_id"), id=(String)row.get("id");
        var saved=db.queryForList("""
            SELECT payload FROM payment_webhook_inbox WHERE provider=? AND merchant_scope=? AND env_scope=?
              AND event_id=? AND event_type=?
              AND (status IN ('PENDING','PROCESSING') OR (status='MANUAL' AND last_error='PROVIDER_PENDING_EXPIRED'))
            """,String.class,provider(),gateway.merchantId(),gateway.environment(),orderReconcileId(id),ORDER_RECONCILE);
        var original=json.readTree(orderRecoveryPayload(row,true));
        if (saved.size()!=1 || !original.equals(json.readTree(saved.get(0)))) return row;
        Resolution resolution;
        try {
            resolution=reconcileOrder(original);
        } catch (StripeCheckoutGateway.StripeRemoteException | IllegalStateException unverifiable) {
            return ownedOrder(owner,id); // The durable worker retains the unresolved order.
        }
        if (!resolution.pending()) tx.executeWithoutResult(t->{
            db.queryForObject("SELECT id FROM creator WHERE id=? FOR UPDATE",String.class,owner);
            resolution.apply().run();
        });
        return ownedOrder(owner,id);
    }

    private void closeUnlinkedPack(Map<String,Object> row) {
        String id=(String)row.get("id"), owner=(String)row.get("creator_id");
        int closed=db.update("""
            UPDATE payment_order SET status='CANCELLED',failure_code='STRIPE_PACK_NO_SESSION' WHERE id=? AND creator_id=? AND provider=?
              AND status IN ('CREATING','CREATION_UNKNOWN','PENDING') AND provider_link_id IS NULL AND provider_capture_id IS NULL
            """,id,owner,provider());
        if (closed==0 && !Set.of("PAID","CANCELLED").contains(ownedOrder(owner,id).get("status")))
            throw new IllegalStateException("Stripe order changed during Checkout reconciliation");
    }

    private record SessionPage(String match,String progress,boolean coversPackLifetime) {}
    private SessionPage findOriginalSession(Map<String,Object> row){
        Instant created=((java.sql.Timestamp)row.get("created_at")).toInstant();
        var quoted=wechat==null?null:wechat.orderQuote((String)row.get("id"));
        boolean pack=MemberPackOrders.isPack(row)||quoted!=null;
        long ceiling=quoted!=null?((Timestamp)quoted.get("expires_at")).toInstant().getEpochSecond():pack ? MemberPackOrders.checkoutDeadline(row) : created.plus(Duration.ofHours(20)).plusSeconds(60).getEpochSecond();
        long until=Math.min(Instant.now(reconciliationClock).getEpochSecond(),ceiling);
        String prefix=pack ? "stripe-pack-page:" : "stripe-page:";
        String cursor=null,match=null;
        // waitForProvider commits this checkpoint under the delivery lease, alongside the retry.
        var last=db.queryForList("SELECT evidence_id FROM payment_inbox_attempt WHERE provider=? AND merchant_scope=? AND env_scope=? AND event_id=? AND result='WAITING' ORDER BY created_at DESC,id DESC LIMIT 1",
            String.class,provider(),gateway.merchantId(),gateway.environment(),orderReconcileId((String)row.get("id")));
        if(!last.isEmpty() && last.get(0)!=null && last.get(0).startsWith(prefix)){
            var parts=last.get(0).split(":",-1);
            if(parts.length!=4 || !parts[2].matches("cs_[A-Za-z0-9_]{1,125}") || !parts[3].isEmpty()&&!parts[3].matches("cs_[A-Za-z0-9_]{1,125}"))
                throw new IllegalStateException("Invalid Stripe recovery checkpoint");
            long previous=Long.parseLong(parts[1]);
            // Restart a pre-expiry scan from page one once a pack's immutable Checkout deadline passes.
            if (!pack || (previous<=until && (until<ceiling || previous==ceiling))) {
                until=previous; cursor=parts[2]; match=parts[3].isEmpty()?null:parts[3];
            }
        }
        // Stripe permits at most 24 hours between creation and expires_at. A conclusive negative
        // search covers that entire window, independent of the database clock at reservation time.
        long from=Math.max(0,pack && until==ceiling ? ceiling-Duration.ofHours(24).toSeconds() : created.minusSeconds(60).getEpochSecond());
        var window=new StripeCheckoutGateway.InstantRange(from,until);
        var cursors=new HashSet<String>();
        if(cursor!=null)cursors.add(cursor);
        for(int page=0;page<3;page++){
            var response=gateway.sessionsCreatedBetween(window,cursor);
            if(response==null||!"list".equals(text(response.path("object")))||!response.path("data").isArray()
                ||response.path("data").size()>100||!response.path("has_more").isBoolean())
                throw new IllegalStateException("Incomplete Stripe Checkout listing");
            for(JsonNode candidate:response.path("data")){
                if (pack && until==ceiling) verifyListedCheckoutIdentity(candidate);
                if(Objects.equals(row.get("id"),text(candidate.path("client_reference_id")))||Objects.equals(row.get("id"),text(candidate.path("metadata").path("order_id")))){
                    verifySession(row,candidate);
                    String found=text(candidate.path("id"));
                    if(!found.matches("cs_[A-Za-z0-9_]{1,125}")||match!=null&&!match.equals(found))
                        throw new IllegalStateException("Ambiguous Stripe Checkout association");
                    match=found;
                }
            }
            if(!response.path("has_more").asBoolean())return new SessionPage(match,null,pack && until==ceiling);
            if(response.path("data").isEmpty())throw new IllegalStateException("Invalid Stripe Checkout cursor");
            cursor=text(response.path("data").get(response.path("data").size()-1).path("id"));
            if(!cursor.matches("cs_[A-Za-z0-9_]{1,125}")||!cursors.add(cursor))throw new IllegalStateException("Invalid Stripe Checkout cursor");
        }
        // Carry a candidate across pages; bind only after the fixed window is exhausted.
        return new SessionPage(null,prefix+until+":"+cursor+":"+(match==null?"":match),false);
    }
    private void verifyListedCheckoutIdentity(JsonNode candidate) {
        var reference=candidate.path("client_reference_id");
        var metadata=candidate.path("metadata");
        if (!text(candidate.path("id")).matches("cs_[A-Za-z0-9_]{1,125}")
                || !candidate.path("livemode").isBoolean() || candidate.path("livemode").asBoolean()!=gateway.isLive()
                || !(reference.isString() || reference.isNull()) || !(metadata.isObject() || metadata.isNull())
                || (metadata.has("order_id") && !metadata.path("order_id").isString()))
            throw new IllegalStateException("Incomplete Stripe Checkout identity");
    }
    private void markReconcileOrder(Map<String,Object> row,String code,boolean unknown){
        tx.executeWithoutResult(t->{
            String owner=(String)row.get("creator_id");db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner);
            db.update("UPDATE payment_order SET failure_code=?,status=CASE WHEN ? AND provider_link_id IS NULL AND status='CREATING' THEN 'CREATION_UNKNOWN' ELSE status END WHERE id=? AND creator_id=? AND provider=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING')",code,unknown,row.get("id"),owner,provider());
        });
    }
    private void linkReconciledSession(Map<String,Object> row,String session,String status){
        String owner=(String)row.get("creator_id");db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner);
        var current=ownedOrder(owner,(String)row.get("id"));
        if(current.get("provider_link_id")!=null&&!session.equals(current.get("provider_link_id")))throw new IllegalStateException("Stripe reconciled link conflict");
        db.update("UPDATE payment_order SET provider_link_id=?,status=?,failure_code=NULL WHERE id=? AND creator_id=? AND provider=? AND status IN ('CREATING','CREATION_UNKNOWN','PENDING') AND (provider_link_id IS NULL OR provider_link_id=?)",session,status,row.get("id"),owner,provider(),session);
    }

    private static boolean isDistributionQrReference(String reference) {
        return reference.startsWith(DistributionPayments.REFERENCE_PREFIX) || reference.startsWith(DistributionCheckoutAttempts.STRIPE_PREFIX);
    }

    private Resolution reconcileDistributionQr(String resource) {
        var intent = gateway.retrievePaymentIntent(resource);
        if (!resource.equals(text(intent.path("id")))) throw new IllegalStateException("Wallet payment identity mismatch");
        String recharge=text(intent.path("metadata").path("qf_recharge_wechat_qr"));
        if(!recharge.isBlank()) {
            var rows=db.queryForList("SELECT * FROM payment_order WHERE id=? AND provider=?",recharge,provider());
            if(rows.size()!=1)throw new IllegalStateException("Wallet order unresolved");
            return nativeQrResolution(rows.get(0),intent);
        }
        String reference = text(intent.path("metadata").path("distribution_wechat_qr"));
        if (reference.startsWith(DistributionCheckoutAttempts.STRIPE_PREFIX) && releaseAttempts != null
                && releaseAttempts.getIfAvailable() != null) return releaseAttempts.getObject().qrEvent(intent, reference);
        if (reference.startsWith(DistributionPayments.REFERENCE_PREFIX) && distributionPayments != null)
            return distributionPayments.qrEvent(intent, reference);
        throw new IllegalStateException("Wallet payment unresolved");
    }

    private Resolution reconcileSession(String kind,String sessionId,String eventId) {
        JsonNode session=gateway.retrieveSession(sessionId);
        String orderId=text(session.path("metadata").path("order_id"));
        if (orderId.isBlank()||!orderId.equals(text(session.path("client_reference_id")))||!sessionId.equals(text(session.path("id"))))
            throw new IllegalStateException("Checkout identity mismatch");
        if (orderId.startsWith(DistributionCheckoutAttempts.STRIPE_PREFIX)) {
            var attempts = releaseAttempts == null ? null : releaseAttempts.getIfAvailable();
            if (attempts == null) throw new IllegalStateException("Distribution checkout settlement unavailable");
            return attempts.stripeEvent(kind, session, orderId);
        }
        if (distributionPayments != null && orderId.startsWith(DistributionPayments.REFERENCE_PREFIX))
            return distributionPayments.reconcileSession(kind, session, orderId);
        var rows=db.queryForList("SELECT * FROM payment_order WHERE id=? AND provider=?",orderId,gateway.provider());
        if (rows.size()!=1) throw new IllegalStateException("Stripe order unresolved");
        var row=rows.get(0);
        verifySession(row,session);
        String providerStatus=text(session.path("status"));
        String paymentStatus=text(session.path("payment_status"));
        if ("complete".equals(providerStatus)&&"paid".equals(paymentStatus)) {
            String intent=idOf(session.path("payment_intent"));
            if (intent.isBlank()) throw new IllegalStateException("Payment reference missing");
            String owner=(String)row.get("creator_id");
            var receipt=prepareWechatReceipt(row,session);
            return new Resolution(true,"stripe-session:"+sessionId,()->settle(orderId,sessionId,session,eventId,receipt),owner);
        }
        if ("checkout.session.expired".equals(kind)&&"expired".equals(providerStatus)) {
            String owner=(String)row.get("creator_id");
            return new Resolution(true,"stripe-session-expired:"+sessionId,()->db.update("UPDATE payment_order SET status='CANCELLED' WHERE id=? AND provider=? AND status IN ('CREATING','PENDING')",orderId,gateway.provider()),owner);
        }
        if ("checkout.session.async_payment_failed".equals(kind)&&"complete".equals(providerStatus)&&"unpaid".equals(paymentStatus)) {
            String owner=(String)row.get("creator_id");
            return new Resolution(true,"stripe-session-failed:"+sessionId,()->db.update("UPDATE payment_order SET status='FAILED' WHERE id=? AND provider=? AND status IN ('CREATING','PENDING')",orderId,gateway.provider()),owner);
        }
        if("wechat_pay".equals(StripePaymentMethods.checkoutMethodForStoredOffer((String)row.get("package_id")))
            &&"unpaid".equals(paymentStatus)&&Set.of("open","complete").contains(providerStatus)) {
            // A shopper completing the UI is not proof that the wallet payment settled.
            // Keep the durable pointer without spending the technical-failure retry budget.
            return Resolution.pending("stripe-session-awaiting-payment:"+sessionId,()->{},(String)row.get("creator_id"));
        }
        return new Resolution(false,null,null);
    }

    private Resolution reconcileRefund(String kind, String refundId) {
        JsonNode refund=gateway.retrieveRefund(refundId);
        if (!refundId.equals(text(refund.path("id")))) throw new IllegalStateException("Stripe refund identity mismatch");
        String refundStatus=text(refund.path("status"));
        boolean failed=Set.of("failed","canceled").contains(refundStatus);
        boolean pending=Set.of("pending","requires_action").contains(refundStatus);
        if (!"succeeded".equals(refundStatus)&&!pending&&!failed)
            return new Resolution(false,null,null);
        String intent=idOf(refund.path("payment_intent"));
        if (intent.isBlank()) {
            String charge=idOf(refund.path("charge"));
            if (charge.isBlank()) throw new IllegalStateException("Stripe refund payment identity missing");
            intent=idOf(gateway.retrieveCharge(charge).path("payment_intent"));
        }
        if (distributionPayments != null) {
            var distributionRefund = distributionPayments.reconcileRefund(refund, intent);
            if (distributionRefund != null) return distributionRefund;
        }
        var row=findPaymentByIntent(intent);
        if (row == null) return reconcileMembershipFunds(kind, refund, intent);
        long amount=exactInteger(refund.path("amount"));
        String currency=text(refund.path("currency")).toUpperCase(Locale.ROOT);
        if (amount<=0||!currency.equals(row.get("currency"))) throw new IllegalStateException("Stripe refund amount/currency mismatch");
        String owner=(String)row.get("creator_id"),orderId=(String)row.get("id");
        if(wechat!=null) {
            var result=wechat.refund(row,refund);
            if(result!=null)return result;
        }
        String paymentIntent=intent;
        if(pending)return Resolution.pending("stripe-refund-pending:"+refundId+":"+refundStatus,()->{},owner);
        if(failed){
            var recorded=db.queryForList("SELECT * FROM p0_credit_refund WHERE provider='STRIPE' AND merchant=? AND environment=? AND external_id=?",gateway.merchantId(),gateway.environment(),refundId);
            String evidence="stripe-refund-terminal:"+refundId+":"+refundStatus;
            if(recorded.isEmpty())return new Resolution(true,evidence,()->fencedLedger().recordFailedRefund(
                "STRIPE",gateway.merchantId(),gateway.environment(),refundId,owner,orderId,paymentIntent,amount,currency,refundStatus,evidence),owner);
            String chargeId=idOf(refund.path("charge"));
            String withdrawal=idOf(refund.path("balance_transaction")),reversal=idOf(refund.path("failure_balance_transaction"));
            // A failed status alone never reverses an already-applied successful refund.
            if(chargeId.isBlank()||withdrawal.isBlank()||reversal.isBlank())
                return Resolution.pending(evidence+":awaiting-funds",()->{},owner);
            var proof=StripeRefundReturnProof.verify(gateway.isLive(),refundId,paymentIntent,amount,currency,
                ((BigDecimal)row.get("amount")).movePointRight(2).longValueExact(),refund,gateway.retrieveCharge(chargeId),
                gateway.retrieveBalanceTransaction(withdrawal),gateway.retrieveBalanceTransaction(reversal));
            // A proven native refund reversal ends the refund's economic effect.
            // Pending merchant settlement controls payout availability, not customer rights.
            // Identity, exact principal and terminal refund status were all verified above.
            return new Resolution(true,proof.transactionId(),()->fencedLedger().compensateRefundReturnedFunds(
                "STRIPE",gateway.merchantId(),gateway.environment(),proof.transactionId(),refundId,owner,orderId,paymentIntent,amount,currency,refundStatus,proof.evidence()),owner);
        }
        return new Resolution(true,"stripe-refund:"+refundId,()->fencedLedger().paymentRefund("STRIPE",gateway.merchantId(),gateway.environment(),refundId,owner,orderId,paymentIntent,amount,currency),owner);
    }

    private Resolution reconcileDispute(String kind, String disputeId) {
        JsonNode dispute=gateway.retrieveDispute(disputeId);
        if (!disputeId.equals(text(dispute.path("id")))) throw new IllegalStateException("Stripe dispute identity mismatch");
        String intent=idOf(dispute.path("payment_intent"));
        if (intent.isBlank()) {
            String charge=idOf(dispute.path("charge"));
            if (charge.isBlank()) throw new IllegalStateException("Stripe dispute payment identity missing");
            intent=idOf(gateway.retrieveCharge(charge).path("payment_intent"));
        }
        var release = releaseFunds == null ? null : releaseFunds.getIfAvailable();
        if (release != null) {
            var result = release.stripeDispute(dispute, intent);
            if (result != null) return result;
        }
        var row=findPaymentByIntent(intent);
        if (row == null) return reconcileMembershipFunds(kind, dispute, intent);
        long amount=exactInteger(dispute.path("amount"));
        String currency=text(dispute.path("currency")).toUpperCase(Locale.ROOT);
        if (amount<=0||!currency.equals(row.get("currency"))) throw new IllegalStateException("Stripe dispute amount/currency mismatch");
        String status=text(dispute.path("status"));
        String owner=(String)row.get("creator_id"),orderId=(String)row.get("id"),capture=(String)row.get("provider_capture_id");
        if(wechat!=null && wechat.recurringOrder(row)) {
            return new Resolution(true,"membership-dispute:"+disputeId,()->db.update(
                "UPDATE wechat_payment_quote SET review_required=TRUE WHERE order_id=? AND owner_id=?",orderId,owner),owner);
        }
        if("won".equals(status)){
            var prior=db.queryForList("SELECT * FROM p0_credit_dispute WHERE provider='STRIPE' AND merchant=? AND environment=? AND external_id=?",gateway.merchantId(),gateway.environment(),disputeId);
            if(prior.size()==1&&"LOST".equals(prior.get(0).get("state"))&&prior.get(0).get("loss_minor") instanceof Number knownLoss&&knownLoss.longValue()>0){
                var original=prior.get(0);
                if(!owner.equals(original.get("owner_id"))||!orderId.equals(original.get("order_id"))||!capture.equals(original.get("capture_id"))
                    ||exactInteger(dispute.path("amount"))!=((Number)original.get("amount_minor")).longValue()||!currency.equals(original.get("currency")))
                    throw new IllegalStateException("Stripe returned funds dispute identity mismatch");
                long returned=knownLoss.longValue();
                var stored=db.queryForList("SELECT * FROM p0_stripe_dispute_proof WHERE provider='STRIPE' AND merchant=? AND environment=? AND dispute_id=?",gateway.merchantId(),gateway.environment(),disputeId);
                VerifiedDisputeReturn movement;
                if(!stored.isEmpty()){
                    var proof=stored.get(0);
                    if(!owner.equals(proof.get("owner_id"))||!orderId.equals(proof.get("order_id"))||!capture.equals(proof.get("capture_id"))
                        ||returned!=((Number)proof.get("loss_minor")).longValue())throw new IllegalStateException("Stripe stored principal proof identity conflict");
                    assertNoOverlappingCrossSettlement(orderId,disputeId);
                    var known=new StripePrincipalProof.Loss(returned,(String)proof.get("withdrawal_id"),(String)proof.get("charge_balance_id"),
                        (String)proof.get("settlement_currency"),((Number)proof.get("settlement_principal_minor")).longValue(),"");
                    var verified=StripePrincipalProof.returned(expectedScope(row),principalOrder(row),principalEvidence(dispute),known);
                    movement=new VerifiedDisputeReturn(verified.transactionId(),verified.available());
                }else movement=verifiedDisputeReturn(dispute,currency,returned);
                if(!movement.available())return Resolution.pending(movement.transactionId(),()->{},owner);
                return new Resolution(true,movement.transactionId(),()->{
                    if(!stored.isEmpty())assertNoOverlappingCrossSettlement(orderId,disputeId);
                    fencedLedger().compensateReturnedFunds("STRIPE",gateway.merchantId(),gateway.environment(),movement.transactionId(),disputeId,owner,orderId,capture,returned,currency,movement.transactionId());
                },owner);
            }
        }
        String state;Long loss=null;StripePrincipalProof.Loss principal=null;
        if (Set.of("won","prevented","warning_closed").contains(status)) state="WON";
        else if ("lost".equals(status)) {
            state="LOST";
            if(crossSettlement(dispute,currency)){
                // Only an exact, whole-principal native pairing can prove a cross-settlement loss.
                // Missing or ambiguous facts leave this order frozen; no spot-rate conversion.
                try{
                    assertNoOverlappingCrossSettlement(orderId,disputeId);
                    principal=StripePrincipalProof.loss(expectedScope(row),principalOrder(row),principalEvidence(dispute));
                    loss=principal.lossMinor();
                }catch(IllegalStateException ambiguous){loss=null;}
            }else loss=verifiedDisputeLoss(dispute,currency);
            // Without an attributable balance movement, keep the order frozen as UNKNOWN.
            if (loss==null) state="UNKNOWN";
        } else if(Set.of("warning_needs_response","warning_under_review","needs_response","under_review").contains(status)) state="UNDER_REVIEW";
        else state="UNKNOWN";
        long version=Math.max(1,Instant.now().toEpochMilli());
        Long finalLoss=loss;String finalState=state;var finalPrincipal=principal;
        Runnable apply=()->{
            if(finalPrincipal!=null){assertNoOverlappingCrossSettlement(orderId,disputeId);persistPrincipalProof(row,disputeId,finalPrincipal);}
            fencedLedger().paymentDispute("STRIPE",gateway.merchantId(),gateway.environment(),disputeId,owner,orderId,capture,amount,currency,version,finalState,finalLoss);
        };
        String evidence="stripe-dispute:"+disputeId+":"+status;
        if("UNKNOWN".equals(state))return Resolution.pending(evidence,apply,owner);
        // Known UNDER_REVIEW is an accepted event; a later lifecycle webhook remains required.
        return new Resolution(true,evidence,apply,owner);
    }

    private boolean crossSettlement(JsonNode dispute,String currency){
        for(JsonNode movement:dispute.path("balance_transactions"))
            if(!text(movement.path("currency")).isBlank()&&!currency.equalsIgnoreCase(text(movement.path("currency"))))return true;
        return false;
    }
    private StripePrincipalProof.Scope expectedScope(Map<String,Object> row){
        var binding=db.queryForMap("SELECT * FROM p0_credit_payment_binding WHERE order_id=?",row.get("id"));
        if(!"STRIPE".equals(binding.get("provider"))||!Objects.equals(row.get("creator_id"),binding.get("owner_id"))
            ||!Objects.equals(row.get("provider_capture_id"),binding.get("capture_id")))throw new IllegalStateException("Stripe local payment binding mismatch");
        return new StripePrincipalProof.Scope((String)binding.get("merchant"),(String)binding.get("environment"),"live".equals(binding.get("environment")));
    }
    private StripePrincipalProof.Order principalOrder(Map<String,Object> row){
        return new StripePrincipalProof.Order((String)row.get("id"),(String)row.get("provider_capture_id"),(String)row.get("currency"),
            ((BigDecimal)row.get("amount")).movePointRight(2).longValueExact());
    }
    private StripePrincipalProof.Evidence principalEvidence(JsonNode dispute){
        String chargeId=idOf(dispute.path("charge"));
        if(chargeId.isBlank())throw new IllegalStateException("Stripe original Charge missing");
        JsonNode charge=gateway.retrieveCharge(chargeId);
        String balance=idOf(charge.path("balance_transaction"));
        if(balance.isBlank())throw new IllegalStateException("Stripe original settlement missing");
        return new StripePrincipalProof.Evidence(new StripePrincipalProof.Scope(gateway.merchantId(),gateway.environment(),gateway.isLive()),dispute,charge,
            gateway.retrieveBalanceTransaction(balance),gateway.refundsForCharge(chargeId),gateway.disputesForCharge(chargeId));
    }
    private void assertNoOverlappingCrossSettlement(String order,String dispute){
        Long refunds=db.queryForObject("SELECT COUNT(*) FROM p0_credit_refund WHERE order_id=?",Long.class,order);
        Long others=db.queryForObject("SELECT COUNT(*) FROM p0_credit_dispute WHERE order_id=? AND external_id<>?",Long.class,order,dispute);
        if(refunds==null||refunds!=0||others==null||others!=0)throw new IllegalStateException("Stripe cross-settlement overlap requires manual verification");
    }
    private void persistPrincipalProof(Map<String,Object> order,String dispute,StripePrincipalProof.Loss proof){
        String digest;
        try{digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(proof.evidenceSummary().getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        var existing=db.queryForList("SELECT * FROM p0_stripe_dispute_proof WHERE provider='STRIPE' AND merchant=? AND environment=? AND dispute_id=? FOR UPDATE",gateway.merchantId(),gateway.environment(),dispute);
        if(existing.isEmpty())db.update("INSERT INTO p0_stripe_dispute_proof(provider,merchant,environment,dispute_id,order_id,capture_id,owner_id,loss_minor,withdrawal_id,charge_balance_id,settlement_currency,settlement_principal_minor,evidence_sha256,created_at) VALUES('STRIPE',?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)",
            gateway.merchantId(),gateway.environment(),dispute,order.get("id"),order.get("provider_capture_id"),order.get("creator_id"),proof.lossMinor(),proof.withdrawalId(),proof.chargeBalanceId(),proof.settlementCurrency(),proof.settlementPrincipalMinor(),digest);
        else{
            var prior=existing.get(0);
            if(!Objects.equals(order.get("id"),prior.get("order_id"))||!Objects.equals(order.get("creator_id"),prior.get("owner_id"))
                ||!Objects.equals(order.get("provider_capture_id"),prior.get("capture_id"))||proof.lossMinor()!=((Number)prior.get("loss_minor")).longValue()
                ||!proof.withdrawalId().equals(prior.get("withdrawal_id"))||!proof.chargeBalanceId().equals(prior.get("charge_balance_id"))
                ||!proof.settlementCurrency().equals(prior.get("settlement_currency"))||proof.settlementPrincipalMinor()!=((Number)prior.get("settlement_principal_minor")).longValue())
                throw new IllegalStateException("Stripe principal proof conflict");
        }
    }

    private record VerifiedDisputeReturn(String transactionId,boolean available){}
    private VerifiedDisputeReturn verifiedDisputeReturn(JsonNode dispute,String currency,long loss){
        if(!"dispute".equals(text(dispute.path("object")))||!dispute.path("livemode").isBoolean()||dispute.path("livemode").asBoolean()!=gateway.isLive())
            throw new IllegalStateException("Stripe returned funds environment mismatch");
        JsonNode balances=dispute.path("balance_transactions");
        // This narrow path supports the native withdrawal/reinstatement pair only.
        if(!balances.isArray()||balances.size()!=2)throw new IllegalStateException("Stripe complete returned funds evidence required");
        String disputeId=text(dispute.path("id")),creditId=null,creditStatus=null;long negative=0,positive=0;int credits=0;
        Set<String> identities=new HashSet<>();
        for(JsonNode balance:balances){
            String id=text(balance.path("id"));JsonNode exchange=balance.get("exchange_rate");
            if(!id.matches("txn_[A-Za-z0-9_]+")||id.length()>128||!identities.add(id)
                ||!"balance_transaction".equals(text(balance.path("object")))||!"adjustment".equals(text(balance.path("type")))
                ||!disputeId.equals(idOf(balance.path("source")))||!currency.equalsIgnoreCase(text(balance.path("currency")))
                ||exchange==null||!exchange.isNull())throw new IllegalStateException("Stripe returned funds attribution is ambiguous");
            long amount=exactInteger(balance.path("amount")),fee=exactInteger(balance.path("fee")),net=exactInteger(balance.path("net"));
            if(Math.subtractExact(amount,fee)!=net)throw new IllegalStateException("Stripe returned funds fee reconciliation mismatch");
            // amount is principal; fee and net must never become the credit restoration base.
            if(amount<0)negative=Math.addExact(negative,amount);
            else if(amount>0){positive=Math.addExact(positive,amount);credits++;creditId=id;creditStatus=text(balance.path("status"));}
            else throw new IllegalStateException("Stripe returned funds principal missing");
        }
        if(negative!=Math.negateExact(loss)||positive!=loss||credits!=1||Math.addExact(negative,positive)!=0
            ||!("available".equals(creditStatus)||"pending".equals(creditStatus)))
            throw new IllegalStateException("Stripe full same-currency returned principal required");
        return new VerifiedDisputeReturn(creditId,"available".equals(creditStatus));
    }
    private static long exactInteger(JsonNode value){
        if(!value.isIntegralNumber())throw new IllegalStateException("Stripe financial integer required");
        return new java.math.BigInteger(value.toString()).longValueExact();
    }

    private Long verifiedDisputeLoss(JsonNode dispute,String currency) {
        JsonNode balances=dispute.path("balance_transactions");
        if (!balances.isArray()||balances.isEmpty()) return null;
        String disputeId=text(dispute.path("id"));long net=0;boolean attributed=false;
        for (JsonNode balance:balances) {
            String source=idOf(balance.path("source"));
            String balanceCurrency=text(balance.path("currency"));
            String type=text(balance.path("type"));
            if (!disputeId.equals(source)||!currency.equalsIgnoreCase(balanceCurrency)||type.contains("fee")) continue;
            if (!balance.path("amount").isIntegralNumber()) return null;
            net=Math.addExact(net,exactInteger(balance.path("amount")));attributed=true;
        }
        if (!attributed||net>0) return null;
        long result=Math.negateExact(net);
        return result<=exactInteger(dispute.path("amount"))?result:null;
    }

    private Map<String,Object> findPaymentByIntent(String intent) {
        if (intent==null||intent.isBlank()) throw new IllegalStateException("Stripe PaymentIntent unresolved");
        var rows=db.queryForList("SELECT * FROM payment_order WHERE provider=? AND provider_capture_id=?",gateway.provider(),intent);
        if (rows.isEmpty()) return null;
        if (rows.size()!=1||!"PAID".equals(rows.get(0).get("status"))) throw new IllegalStateException("Stripe payment order unresolved");
        return rows.get(0);
    }

    private Resolution reconcileMembershipFunds(String kind, JsonNode resource, String intent) {
        if (memberships != null) {
            var result = memberships.verifyFinancial(kind, resource, intent);
            if (result != null) return result;
        }
        throw new IllegalStateException("Stripe payment order unresolved");
    }

    private void settleIfPaid(String orderId,String sessionId,JsonNode session) {
        if ("complete".equals(text(session.path("status")))&&"paid".equals(text(session.path("payment_status")))) settle(orderId,sessionId,session);
    }

    private void settle(String id,String sessionId,JsonNode session) {
        var row=db.queryForMap("SELECT * FROM payment_order WHERE id=? AND provider=?",id,gateway.provider());
        settle(id,sessionId,session,null,prepareWechatReceipt(row,session));
    }
    private WeChatPurchases.Receipt prepareWechatReceipt(Map<String,Object> row,JsonNode session) {
        if("PAID".equals(row.get("status")))return null;
        return wechat==null?null:wechat.prepareReceipt(row,session);
    }
    private void settle(String id,String sessionId,JsonNode session,String callbackId,WeChatPurchases.Receipt receipt) {
        // Resolve immutable ownership without a row lock, then follow the common owner -> order sequence.
        var candidates=db.queryForList("SELECT * FROM payment_order WHERE id=? AND provider=?",id,gateway.provider());
        if(candidates.size()!=1)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Payment order not found");
        String owner=(String)candidates.get(0).get("creator_id");
        if(owner==null||owner.isBlank())throw new IllegalStateException("Stripe order owner unresolved");
        tx.executeWithoutResult(s->{
            if(db.queryForList("SELECT id FROM creator WHERE id=? FOR UPDATE",owner).size()!=1)throw new IllegalStateException("Stripe order owner unresolved");
            var rows=db.queryForList("SELECT * FROM payment_order WHERE id=? AND provider=? FOR UPDATE",id,gateway.provider());
            if(rows.size()!=1) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Payment order not found");
            var row=rows.get(0);
            if(!owner.equals(row.get("creator_id")))throw new IllegalStateException("Stripe order owner changed");
            verifySession(row,session);
            boolean nativeWallet="payment_intent".equals(text(session.path("object")));
            if(!sessionId.equals(text(session.path("id"))) || !(nativeWallet
                    ? "succeeded".equals(text(session.path("status")))
                    : "complete".equals(text(session.path("status")))&&"paid".equals(text(session.path("payment_status")))))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Payment is not complete");
            String intent=nativeWallet?sessionId:idOf(session.path("payment_intent"));
            if(intent.isBlank()) throw new ResponseStatusException(HttpStatus.CONFLICT,"Payment reference missing");
            Object prior=row.get("provider_capture_id");
            if(prior!=null&&!intent.equals(prior)) throw new ResponseStatusException(HttpStatus.CONFLICT,"Payment identity mismatch");
            String existingSession=(String)row.get("provider_link_id");
            if(existingSession!=null&&!sessionId.equals(existingSession)) throw new ResponseStatusException(HttpStatus.CONFLICT,"Checkout identity mismatch");
            if(!"PAID".equals(row.get("status"))) {
                if(wechat==null || !wechat.credit(row,session,receipt))packs.credit(row);
                db.update("UPDATE payment_order SET status='PAID',provider_link_id=?,provider_capture_id=? WHERE id=? AND provider=?",sessionId,intent,id,gateway.provider());
            }
            if(wechat==null || !wechat.recurringOrder(row))
                fencedLedger().bindPayment("STRIPE",gateway.merchantId(),gateway.environment(),owner,id,intent,(String)row.get("currency"));
            if(wechat!=null)wechat.applyTopupRefunds(row,receipt);
            if (completeRecoveryOnPaidCallback && callbackId != null && !"PAID".equals(row.get("status"))) {
                inbox.completeScheduledRecovery(provider(), gateway.merchantId(), gateway.environment(),
                        orderReconcileId(id), ORDER_RECONCILE, orderRecoveryPayload(row,true), "stripe-paid-callback:" + callbackId);
            }
        });
    }

    private void verifySession(Map<String,Object> row,JsonNode session) {
        if("payment_intent".equals(text(session.path("object")))) {
            verifyNativeQr(row,session);
            return;
        }
        if(WeChatPurchases.quotedOrder(row) && (wechat==null || wechat.orderQuote((String)row.get("id"))==null))
            throw new IllegalStateException("WeChat payment quote is missing; never grant permanent credits");
        if(wechat!=null) {
            var q=wechat.orderQuote((String)row.get("id"));
            if(q!=null)wechat.verify(row,session,q);
        }
        if (MemberPackOrders.isPack(row) && (!Objects.equals(row.get("topup_period_ref"),text(session.path("metadata").path("member_pack_period")))
                || !session.path("livemode").isBoolean() || !session.path("amount_total").isIntegralNumber()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Member pack snapshot mismatch");
        long expected=((BigDecimal)row.get("amount")).movePointRight(2).longValueExact();
        if (!Objects.equals(row.get("id"),text(session.path("metadata").path("order_id")))
            || !Objects.equals(row.get("id"),text(session.path("client_reference_id")))
            || !"payment".equals(text(session.path("mode")))
            || !Objects.equals(((String)row.get("currency")).toLowerCase(Locale.ROOT),text(session.path("currency")))
            || session.path("amount_total").asLong(-1)!=expected
            || session.path("livemode").asBoolean(false)!=gateway.isLive())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Payment snapshot mismatch");
    }

    private Map<String,String> nativeQrSnapshot(Map<String,Object> row) {
        return requests().find(StripeCheckoutRequests.WECHAT_QR,(String)row.get("id"));
    }

    private WeChatQrPayment verifyNativeQr(Map<String,Object> row,JsonNode intent) {
        String id=(String)row.get("id");var snapshot=nativeQrSnapshot(row);
        var quote=wechat==null?null:wechat.orderQuote(id);
        long amount=((BigDecimal)row.get("amount")).movePointRight(2).longValueExact();
        if(snapshot==null || quote==null || !"CNY".equals(row.get("currency"))
                || !id.equals(snapshot.get("client_reference_id")) || !Long.toString(amount).equals(snapshot.get("amount"))
                || !"cny".equals(snapshot.get("currency")) || !id.equals(snapshot.get("metadata[qf_recharge_wechat_qr]"))
                || !Long.toString(((Timestamp)quote.get("expires_at")).toInstant().getEpochSecond()).equals(snapshot.get("qr_deadline"))
                || !id.equals(text(intent.path("metadata").path("order_id")))
                || !Objects.equals(quote.get("period_ref"),text(intent.path("metadata").path("member_pack_period"))))
            throw new IllegalStateException("Recharge wallet snapshot mismatch");
        wechat.verify(row,intent,quote);
        return WeChatQrPayment.verify(intent,(String)row.get("provider_link_id"),id,amount,"CNY",gateway.isLive(),"qf_recharge_wechat_qr");
    }

    private JsonNode nativeQrIntent(Map<String,Object> row) {
        String link=(String)row.get("provider_link_id");
        if(link!=null)return gateway.retrievePaymentIntent(link);
        // Exact persisted fields + a distinct idempotency key recover a lost response, never a new charge.
        if(Duration.between(((Timestamp)row.get("created_at")).toInstant(),Instant.now()).compareTo(Duration.ofHours(20))>=0)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"原微信订单需人工核对，请勿重复付款");
        return gateway.createRechargeWeChatQr((String)row.get("id"),nativeQrSnapshot(row));
    }

    private Resolution nativeQrResolution(Map<String,Object> row,boolean cancel) {
        if(checkoutPaused && row.get("provider_link_id")==null)
            return Resolution.pending("stripe-original-wechat-intent-unconfirmed:"+row.get("id"),()->{},(String)row.get("creator_id"));
        var intent=nativeQrIntent(row);var fact=verifyNativeQr(row,intent);
        long deadline=Long.parseLong(nativeQrSnapshot(row).get("qr_deadline"));
        if(fact.state()==WeChatQrPayment.State.OPEN && (cancel || Instant.now().getEpochSecond()>=deadline)) {
            try { gateway.cancelWeChatQr(fact.id()); }
            catch(StripeCheckoutGateway.StripeRemoteException race) { /* A payment may have won; retrieve authoritative state. */ }
            intent=gateway.retrievePaymentIntent(fact.id());
        }
        return nativeQrResolution(row,intent);
    }

    private Resolution nativeQrResolution(Map<String,Object> row,JsonNode intent) {
        var fact=verifyNativeQr(row,intent);String owner=(String)row.get("creator_id"),id=(String)row.get("id");
        if(fact.state()==WeChatQrPayment.State.PAID) {
            var receipt=prepareWechatReceipt(row,intent);
            return new Resolution(true,"stripe-wallet-paid:"+fact.id(),()->settle(id,fact.id(),intent,null,receipt),owner);
        }
        String state=switch(fact.state()) {
            case CLOSED -> "CANCELLED";case FAILED -> "FAILED";default -> "PENDING";
        };
        Runnable apply=()->tx.executeWithoutResult(t->linkReconciledSession(row,fact.id(),state));
        return "PENDING".equals(state)?Resolution.pending("stripe-wallet-awaiting:"+fact.id(),apply,owner)
                :new Resolution(true,"stripe-wallet-closed:"+fact.id(),apply,owner);
    }

    private Map<String,Object> nativeQrView(Map<String,Object> row,boolean cancel) {
        String owner=(String)row.get("creator_id"),id=(String)row.get("id");
        if(!Set.of("CREATING","CREATION_UNKNOWN","PENDING").contains(row.get("status")))return orderView(id,row);
        if(!schemaReady())throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"订单核对暂不可用");
        nativeQrResolution(row,cancel).apply().run();
        row=ownedOrder(owner,id);var result=orderView(id,row);
        if("PENDING".equals(row.get("status")) && !cancel) {
            var fact=verifyNativeQr(row,gateway.retrievePaymentIntent((String)row.get("provider_link_id")));
            long deadline=Long.parseLong(nativeQrSnapshot(row).get("qr_deadline"));
            if(fact.state()==WeChatQrPayment.State.OPEN && Instant.now().getEpochSecond()<deadline) {
                result.put("wechatQrData",fact.qrData());result.put("qrExpiresAt",Instant.ofEpochSecond(deadline).toString());
            }
        }
        return result;
    }

    private Map<String,Object> ownedOrder(String owner,String id) {
        var rows=db.queryForList("SELECT * FROM payment_order WHERE id=? AND creator_id=? AND provider=?",id,owner,gateway.provider());
        if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return rows.get(0);
    }

    private Map<String,Object> orderView(String id,Map<String,Object> row) {
        var view=new LinkedHashMap<String,Object>();
        view.put("orderId",id);view.put("status",row.get("status"));view.put("credits",((Number)row.get("credits")).longValue());
        if(row.get("amount")!=null)view.put("amount",row.get("amount"));
        if(row.get("currency")!=null)view.put("currency",row.get("currency"));
        if(row.get("package_id")!=null){view.put("packageId",row.get("package_id"));view.put("paymentMethod",StripePaymentMethods.checkoutMethodForStoredOffer((String)row.get("package_id")));}
        packs.describe(view,row);
        if(wechat!=null)wechat.describe(view,row);
        return view;
    }

    private JdbcFencedCreditsLedger fencedLedger() {
        if (ledger instanceof JdbcFencedCreditsLedger fenced) return fenced;
        throw new IllegalStateException("Stripe settlement requires the fenced entitlement ledger");
    }

    static boolean trustedCheckoutUrl(String value) {
        try {
            var uri=java.net.URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme())&&"checkout.stripe.com".equalsIgnoreCase(uri.getHost())
                &&uri.getUserInfo()==null&&uri.getPort()==-1;
        } catch (RuntimeException e) { return false; }
    }

    private static String idOf(JsonNode node) {
        if(node==null||node.isNull())return "";
        if(node.isString())return node.asString();
        return text(node.path("id"));
    }
    private static String text(JsonNode node) { return node==null||node.isNull()?"":node.asString(""); }
}
