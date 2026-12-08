package com.qingfeng.music.server.security;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.identity.api.IdentityApi;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Resolve by contact, authenticate by issuer and subject, then bind to the existing business identity. */
public final class LogtoAccountRouter {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(LogtoAccountRouter.class);
    private static final String GOOGLE_ISSUER="https://accounts.google.com";
    private static final long GOOGLE_LINK_TTL_MS=600_000;
    public enum Kind { CLOUD, LOCAL, NEW, RECOVERY, MIGRATION, UNKNOWN, REVIEW, BUSY }
    public enum GoogleLinkStatus { EMPTY, LINKED, CONFLICT, UNKNOWN }
    public record Locator(String channel,String value) {
        public static Locator of(String channel,String value) {
            if ("email".equals(channel) && value != null && !value.isBlank()) {
                return new Locator(channel,value.trim().toLowerCase(Locale.ROOT));
            }
            if ("phone".equals(channel) && value != null && value.matches("\\+?[1-9][0-9]{7,14}")) {
                return new Locator(channel,value.startsWith("+") ? value : "+"+value);
            }
            throw new IllegalArgumentException("Invalid Logto contact");
        }
        @Override public String toString(){return "Logto contact";}
    }
    public record Lookup(boolean complete,Set<String> subjects,boolean capacityLimited) {
        public Lookup { subjects=complete?Set.copyOf(subjects):Set.of(); }
        public static Lookup unknown(){return new Lookup(false,Set.of(),false);}
        public static Lookup busy(){return new Lookup(false,Set.of(),true);}
        public static Lookup complete(Set<String> subjects){return new Lookup(true,subjects,false);}
    }
    @FunctionalInterface public interface Directory {
        Lookup lookup(Locator locator);
        default Lookup lookup(Locator locator,boolean startingCode){return lookup(locator);}
        default Lookup google(String subject){return Lookup.unknown();}
        default GoogleLinkStatus googleLinkStatus(Locator locator,String ownerSubject,String googleSubject){return GoogleLinkStatus.UNKNOWN;}
    }
    public record Choice(Kind kind,String issuer,String subjectHash,String owner,String canonicalHash) {
        public boolean allowed(){return issuer!=null;}
        public boolean newAccount(){return kind==Kind.NEW;}
        public boolean recovery(){return kind==Kind.RECOVERY;}
        @Override public String toString(){return kind.name();}
    }
    public record GoogleLinkProof(Locator locator,Choice choice,String googleSubject,String socialVerification,
                                  LogtoNativeClient.Interaction.Snapshot flow,long createdAt) {
        @Override public String toString(){return "Pending Google link";}
    }
    enum GoogleLinkMethod { DISABLED, OWNER_SESSION, VERIFIED_GMAIL, LEGACY_EMAIL_CODE }
    private record Binding(String issuer,String subjectHash,String canonicalHash,String creator,String migratedFrom) {}
    private record RecoveryPin(String locatorHash,String subjectHash) {
        static RecoveryPin parse(String setting,String localIssuer) {
            if(setting.isBlank())return null;
            String[] values=setting.strip().split("\\s+");
            if(values.length!=3 || !localIssuer.equals(values[0]) || !values[1].matches("[0-9a-f]{64}")
                || !values[2].matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid Logto canary recovery pin");
            return new RecoveryPin(values[1],values[2]);
        }
    }
    private record Owner(String id,boolean conflict) {
        boolean matches(String creator){return !conflict && Objects.equals(id,creator);}
    }

    private final String cloudIssuer,localIssuer;
    private final Directory cloud,local;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LogtoIdentityService identities;
    private final LogtoSubjectBridge bridge;
    private final LogtoNativeClient localClient;
    private final byte[] contactKey;
    private final boolean historicalPhoneCoverage;
    private final boolean registrationEnabled;
    private final Function<String,String> newRegistration;
    private final RecoveryPin recoveryPin;
    private final LogtoCanary recoveryCanary;
    private SharedLoginState sharedGoogleLinks;
    private NewRegistrationRollout googleRegistrationRollout;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useSharedGoogleLinks(SharedLoginState state){if(sharedGoogleLinks==null)this.sharedGoogleLinks=state;}

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useGoogleRegistrationRollout(NewRegistrationRollout rollout) { googleRegistrationRollout=rollout; }

    public LogtoAccountRouter(String cloudIssuer,String localIssuer,Directory cloud,Directory local,JdbcTemplate db,
            TransactionTemplate tx,LogtoIdentityService identities,LogtoSubjectBridge bridge,LogtoNativeClient localClient,
            String contactKey,boolean historicalPhoneCoverage,boolean registrationEnabled,
            String recoverySetting,LogtoCanary recoveryCanary) {
        this(cloudIssuer,localIssuer,cloud,local,db,tx,identities,bridge,localClient,contactKey,historicalPhoneCoverage,
            registrationEnabled,recoverySetting,recoveryCanary,hash->"");
    }

    public LogtoAccountRouter(String cloudIssuer,String localIssuer,Directory cloud,Directory local,JdbcTemplate db,
            TransactionTemplate tx,LogtoIdentityService identities,LogtoSubjectBridge bridge,LogtoNativeClient localClient,
            String contactKey,boolean historicalPhoneCoverage,boolean registrationEnabled,
            String recoverySetting,LogtoCanary recoveryCanary,Function<String,String> newRegistration) {
        if(cloudIssuer.equals(localIssuer) || !bridge.compatibleWithRouting(cloudIssuer,localIssuer))
            throw new IllegalStateException("Inconsistent Logto routing issuers");
        this.cloudIssuer=cloudIssuer;this.localIssuer=localIssuer;this.cloud=cloud;this.local=local;this.db=db;
        this.tx=tx;this.identities=identities;this.bridge=bridge;this.localClient=localClient;
        this.contactKey=Base64.getDecoder().decode(contactKey);
        if(this.contactKey.length!=32)throw new IllegalStateException("Logto routing requires a 256-bit contact key");
        this.historicalPhoneCoverage=historicalPhoneCoverage;
        this.registrationEnabled=registrationEnabled;
        this.newRegistration=Objects.requireNonNull(newRegistration);
        this.recoveryCanary=recoveryCanary;
        this.sharedGoogleLinks=recoveryCanary==null?null:recoveryCanary.state();
        recoveryPin=recoveryCanary==null?null:RecoveryPin.parse(recoverySetting,localIssuer);
        db.query("SELECT locator_hash,issuer,subject_hash,canonical_hash,creator_id,migrated_from_hash,verified_at "+
            "FROM logto_login_route WHERE 1=0",(row,n)->row.getString(1));
    }

    public LogtoNativeClient localClient(){return localClient;}
    public String stateNamespace(){return cloudIssuer+"|native-routed|"+localIssuer;}

    public IdentityApi.Session signInHostedCloud(String token,String browser,String issuer,String subject,
                                                String email,String phone,String name) {
        if(!cloudIssuer.equals(issuer) || subject==null || subject.isBlank() || subject.length()>255)
            throw failure(Kind.REVIEW);
        String hash=subjectHash(cloudIssuer,subject);
        return tx.execute(status -> {
            var routes=db.query("""
                SELECT issuer,subject_hash,canonical_hash,creator_id,migrated_from_hash
                FROM logto_login_route WHERE subject_hash=? OR migrated_from_hash=? FOR UPDATE
                """,(row,n)->new Binding(row.getString(1),row.getString(2),row.getString(3),row.getString(4),row.getString(5)),hash,hash);
            Owner known=owner(hash);
            if(known.id()==null || known.conflict() || routes.stream().anyMatch(row->
                    !cloudIssuer.equals(row.issuer()) || !known.id().equals(row.creator()) || !valid(row)))
                throw failure(Kind.REVIEW);
            var signed=identities.signInExistingCloud(token,browser,issuer,subject,email,phone,name);
            if(!known.id().equals(signed.creatorId()))throw failure(Kind.REVIEW);
            return signed;
        });
    }

    IdentityApi.Session signInWithGoogle(String token,String browser,String subject,String verifiedEmail,
                                       String credential,String connectorId) {
        return signInWithGoogle(token,browser,subject,verifiedEmail,credential,connectorId,GoogleLinkMethod.DISABLED,()->false);
    }

    IdentityApi.Session signInWithGoogle(String token,String browser,String subject,String verifiedEmail,
                                       String credential,String connectorId,GoogleLinkMethod linking,BooleanSupplier linkAllowed) {
        var locator=Locator.of("email",verifiedEmail);
        var choice=resolve(locator);
        if(!choice.allowed()||!localIssuer.equals(choice.issuer()))throw failure(choice.kind());
        var historicGoogle=cloud.google(subject);
        if(!historicGoogle.complete()&&choice.newAccount())throw failure(Kind.UNKNOWN);
        if(!historicGoogle.subjects().isEmpty()){
            String oldHash=one(historicGoogle,cloudIssuer);
            boolean verifiedMigration=choice.kind()==Kind.LOCAL&&oldHash!=null&&oldHash.equals(choice.canonicalHash())
                &&!oldHash.equals(choice.subjectHash());
            if(!verifiedMigration)throw failure(Kind.REVIEW);
        }
        Function<String,String> googleAdmission=googleRegistrationRollout==null
            ? newRegistration : googleRegistrationRollout::explicitlyAllowedRevision;
        checkRegistrationAdmission(locator,choice,googleAdmission);
        var flow=localClient.beginGoogle(credential);
        String verification=localClient.verifyGoogle(flow,connectorId,credential);
        try {
            localClient.identify(flow,verification);
            if(choice.newAccount())throw failure(Kind.REVIEW);
        } catch(LogtoNativeClient.ProviderFailure error) {
            if(!"user.identity_not_exist".equals(error.code()))throw error;
            if(!choice.newAccount()) {
                if(error.status()!=404)throw error;
                if(linking==GoogleLinkMethod.DISABLED || linking==GoogleLinkMethod.LEGACY_EMAIL_CODE
                    || sharedGoogleLinks==null || !historicalGoogleEmpty(historicGoogle))throw failure(Kind.REVIEW);
                var proof=new GoogleLinkProof(locator,choice,subject,verification,flow.snapshot(),System.currentTimeMillis());
                return finishGoogleLink(proof,flow,token,browser,linking,linkAllowed);
            }
            return withGoogleSubjectLock(subject,claim->{
                if(!historicalGoogleEmpty(cloud.google(subject)))throw failure(Kind.REVIEW);
                confirmNew(locator,choice,googleAdmission);
                localClient.switchToRegister(flow);
                return register(locator,choice,()->{
                    if(claim!=null)claim.ensureOwned();
                    localClient.identify(flow,verification);
                },()->localClient.complete(flow),
                    user->complete(locator,choice,token,browser,user.subject(),user.email(),user.phone(),user.name()),googleAdmission);
            });
        }
        var user=localClient.complete(flow);
        return complete(locator,choice,token,browser,user.subject(),user.email(),user.phone(),user.name());
    }

    public LogtoNativeClient.Interaction beginGoogleLink(GoogleLinkProof proof) {
        validateGoogleLink(proof);
        requireGoogleLinkOwner(proof.locator(),proof.choice(),false);
        return LogtoNativeClient.Interaction.restore(proof.flow(),localIssuer);
    }

    public IdentityApi.Session finishGoogleLink(GoogleLinkProof proof,LogtoNativeClient.Interaction flow,String token,String browser) {
        return finishGoogleLink(proof,flow,token,browser,GoogleLinkMethod.LEGACY_EMAIL_CODE,()->true);
    }

    private IdentityApi.Session finishGoogleLink(GoogleLinkProof proof,LogtoNativeClient.Interaction flow,String token,String browser,
                                                  GoogleLinkMethod method,BooleanSupplier linkAllowed) {
        validateGoogleLink(proof);
        String owner=proof.choice().owner();
        if(browser==null || !proof.flow().state().equals(flow.snapshot().state()) || !identities.mayLinkGoogle(token,browser,owner))
            throw failure(Kind.REVIEW);
        return withGoogleSubjectLock(proof.googleSubject(),claim->tx.execute(status->{
            requireGoogleLinkOwner(proof.locator(),proof.choice(),true);
            requireNoLegacyGoogle(proof.choice().owner(),proof.googleSubject());
            if(!historicalGoogleEmpty(cloud.google(proof.googleSubject())))throw failure(Kind.REVIEW);
            if(method==GoogleLinkMethod.OWNER_SESSION && !identities.hasRecentOwnerSession(token,browser,owner))
                throw failure(Kind.REVIEW);
            if(method==GoogleLinkMethod.VERIFIED_GMAIL)requireVerifiedGmailOwner(proof);
            boolean alreadyVerified=method!=GoogleLinkMethod.LEGACY_EMAIL_CODE;
            if(!linkAllowed.getAsBoolean())throw failure(Kind.REVIEW);
            if(alreadyVerified)localClient.identifyRelatedGoogle(flow,proof.socialVerification());
            String identified=localClient.identifiedSignInSubject(flow);
            if(!proof.choice().subjectHash().equals(subjectHash(localIssuer,identified)))throw failure(Kind.REVIEW);
            GoogleLinkStatus link=googleLinkStatus(proof,identified);
            if(!identities.mayLinkGoogle(token,browser,owner)
                || (method==GoogleLinkMethod.OWNER_SESSION && !identities.hasRecentOwnerSession(token,browser,owner)))
                throw failure(Kind.REVIEW);
            if(link==GoogleLinkStatus.EMPTY && !alreadyVerified) {
                localClient.stageGoogleLink(flow,proof.socialVerification());
                if(googleLinkStatus(proof,identified)!=GoogleLinkStatus.EMPTY)throw failure(Kind.REVIEW);
            }
            if(!linkAllowed.getAsBoolean())throw failure(Kind.REVIEW);
            claim.ensureOwned();
            var signed=localClient.complete(flow);
            if(!identified.equals(signed.subject()) || signed.email()==null
                || !proof.locator().value().equalsIgnoreCase(signed.email())
                || googleLinkStatus(proof,identified)!=GoogleLinkStatus.LINKED)throw failure(Kind.REVIEW);
            var session=complete(proof.locator(),proof.choice(),token,browser,signed.subject(),signed.email(),signed.phone(),signed.name());
            if(!proof.choice().owner().equals(session.creatorId()))throw failure(Kind.REVIEW);
            return session;
        }));
    }

    private void validateGoogleLink(GoogleLinkProof proof) {
        long age=System.currentTimeMillis()-proof.createdAt();
        if(sharedGoogleLinks==null || age<0 || age>GOOGLE_LINK_TTL_MS || !"email".equals(proof.locator().channel())
            || proof.googleSubject()==null || proof.googleSubject().length()>255 || proof.googleSubject().isBlank()
            || proof.socialVerification()==null || proof.socialVerification().isBlank())throw failure(Kind.REVIEW);
    }

    private void requireGoogleLinkOwner(Locator locator,Choice choice,boolean lock) {
        var row=binding(locator,lock);
        if(row==null || row.migratedFrom()!=null || choice.kind()!=Kind.LOCAL || !localIssuer.equals(row.issuer())
            || !valid(row) || !choice.equals(verified(row)))throw failure(Kind.REVIEW);
    }

    private void requireVerifiedGmailOwner(GoogleLinkProof proof) {
        var old=cloud.lookup(proof.locator(),false);
        if(old==null || !old.complete())throw failure(old!=null && old.capacityLimited()?Kind.BUSY:Kind.UNKNOWN);
        if(!old.subjects().isEmpty())throw failure(Kind.REVIEW);
        var choice=proof.choice();
        // The existing route and native subject must already have a verified primary email on record.
        var previous=db.queryForList("SELECT LOWER(email) FROM creator_oidc_identity WHERE subject_hash=? AND creator_id=?",
            String.class,choice.subjectHash(),choice.owner());
        if(!previous.equals(List.of(proof.locator().value()))
            || !historicalEmailOwners(proof.locator()).equals(List.of(choice.owner())))throw failure(Kind.REVIEW);
    }

    private void requireNoLegacyGoogle(String creator,String subject) {
        if(subject==null || subject.isBlank() || subject.length()>255 || !subject.chars().allMatch(c->c>=33&&c<=126)
            || !db.query("SELECT creator_id FROM creator_google_identity WHERE subject_hash=? OR creator_id=? LIMIT 1",
                (row,n)->row.getString(1),subjectHash(GOOGLE_ISSUER,subject),creator).isEmpty())throw failure(Kind.REVIEW);
    }

    private static boolean historicalGoogleEmpty(Lookup lookup) {
        if(lookup==null || !lookup.complete())throw failure(lookup!=null&&lookup.capacityLimited()?Kind.BUSY:Kind.UNKNOWN);
        return lookup.subjects().isEmpty();
    }

    private GoogleLinkStatus googleLinkStatus(GoogleLinkProof proof,String identified) {
        var status=local.googleLinkStatus(proof.locator(),identified,proof.googleSubject());
        var matches=local.google(proof.googleSubject());
        if(status==GoogleLinkStatus.UNKNOWN || matches==null || !matches.complete())throw failure(Kind.UNKNOWN);
        if(status==GoogleLinkStatus.EMPTY && matches.subjects().isEmpty())return status;
        if(status==GoogleLinkStatus.LINKED && Set.of(identified).equals(matches.subjects()))return status;
        throw failure(Kind.REVIEW);
    }

    private <T>T withGoogleSubjectLock(String subject,Function<SharedLoginState.Claim,T> action) {
        if(sharedGoogleLinks==null)return action.apply(null);
        SharedLoginState.Claim claim;
        try{claim=sharedGoogleLinks.take(subjectHash("google-social-mutation",subject));}
        catch(SharedLoginState.Busy busy){throw failure(Kind.BUSY);}
        try{return action.apply(claim);}
        finally{claim.finish(null,0);}
    }
    public LogtoNativeClient client(Choice choice,LogtoNativeClient cloudClient) {
        if(!choice.allowed())throw failure(choice.kind());
        if(localIssuer.equals(choice.issuer()))return localClient;
        if(cloudIssuer.equals(choice.issuer()))return cloudClient;
        throw failure(Kind.REVIEW);
    }

    public Choice resolve(Locator contact) {
        return resolve(contact,false,false);
    }

    public Choice resolveEmailOtp(Locator contact) {
        return resolve(contact,true,false);
    }

    public Choice resolveForCode(Locator contact,boolean emailSignIn) {
        return resolve(contact,emailSignIn,true);
    }

    private Choice resolve(Locator contact,boolean emailOtp,boolean startingCode) {
        Binding binding=binding(contact,false);
        if(binding!=null && !valid(binding))return stopped(Kind.REVIEW);
        if(binding!=null && binding.migratedFrom()!=null)return verified(binding);

        Lookup old=cloud.lookup(contact,startingCode), next=probe(local,contact);
        if(old==null)old=Lookup.unknown();
        if(old.subjects().size()>1 || next.subjects().size()>1)return stopped(Kind.REVIEW);
        String oldHash=one(old,cloudIssuer),nextHash=one(next,localIssuer);
        if(binding==null && recoveryContact(contact)) {
            if(!old.complete() || !next.complete())return incomplete(old);
            if(emailOtp && oldHash==null && nextHash!=null && recoveryAllowed(contact,nextHash)
                && owner(nextHash).matches(null) && !historical(contact) && !recordedSubject(nextHash))
                return new Choice(Kind.RECOVERY,localIssuer,nextHash,null,nextHash);
            return stopped(Kind.REVIEW);
        }
        if(oldHash!=null && nextHash!=null) {
            var migration=bridge.migration(cloudIssuer,localIssuer,nextHash);
            if(migration==null || !migration.oldHash().equals(oldHash) || !owner(oldHash).matches(migration.creator())
                || conflicts(nextHash,migration.creator()) || (binding!=null && !cloudIssuer.equals(binding.issuer())))
                return stopped(Kind.REVIEW);
            Choice migrated=migratedByCloudSubject(oldHash);
            return migrated==null?new Choice(Kind.CLOUD,cloudIssuer,oldHash,migration.creator(),oldHash):migrated;
        }

        if(binding!=null) {
            Lookup home=cloudIssuer.equals(binding.issuer())?old:next;
            String hit=cloudIssuer.equals(binding.issuer())?oldHash:nextHash;
            String other=cloudIssuer.equals(binding.issuer())?nextHash:oldHash;
            if(other!=null || (home.complete() && !binding.subjectHash().equals(hit)))return stopped(Kind.REVIEW);
            Choice migrated=cloudIssuer.equals(binding.issuer())?migratedByCloudSubject(binding.subjectHash()):null;
            return migrated==null?verified(binding):migrated;
        }
        if(oldHash!=null && next.complete())return candidate(Kind.CLOUD,cloudIssuer,oldHash);
        if(nextHash!=null) {
            var choice=candidate(Kind.LOCAL,localIssuer,nextHash);
            if(choice.owner()!=null)return choice;
            if(!old.complete())return incomplete(old);
            return stopped(Kind.REVIEW);
        }
        if(!old.complete() || !next.complete())return incomplete(old);
        if(historical(contact))return stopped(Kind.REVIEW);
        if(!registrationEnabled)return stopped(Kind.UNKNOWN);
        return new Choice(Kind.NEW,localIssuer,null,null,null);
    }

    /** Existing Cloud owner verifies its explicitly approved local subject without registering an account. */
    public Choice migration(Locator contact,String creator) {
        Choice current=resolve(contact);
        if(current.kind()==Kind.LOCAL && Objects.equals(current.owner(),creator))return current;
        if(current.kind()!=Kind.CLOUD || !Objects.equals(current.owner(),creator))throw failure(Kind.REVIEW);
        Lookup accounts=probe(local,contact);
        if(!accounts.complete())throw failure(Kind.UNKNOWN);
        String localHash=one(accounts,localIssuer);
        var migration=localHash==null?null:bridge.migration(cloudIssuer,localIssuer,localHash);
        if(migration==null || !migration.creator().equals(creator) || !migration.oldHash().equals(current.subjectHash())
            || !owner(migration.oldHash()).matches(creator) || conflicts(localHash,creator))throw failure(Kind.REVIEW);
        return new Choice(Kind.MIGRATION,localIssuer,localHash,creator,migration.oldHash());
    }

    public String issuerForOwner(String creator) {
        var rows=db.query("""
            SELECT DISTINCT issuer,subject_hash,canonical_hash,creator_id,migrated_from_hash
            FROM logto_login_route WHERE creator_id=?
            """,(row,n)->new Binding(row.getString(1),row.getString(2),row.getString(3),row.getString(4),row.getString(5)),creator);
        var checked=rows.stream().filter(this::valid).toList();
        if(checked.stream().anyMatch(row->row.migratedFrom()!=null))return localIssuer;
        var issuers=checked.stream().map(Binding::issuer).distinct().toList();
        if(issuers.size()!=1)throw failure(Kind.REVIEW);
        return issuers.get(0);
    }

    public Choice forPhoneBinding(Locator contact,String creator) {
        String issuer=issuerForOwner(creator);
        Choice route=resolve(contact);
        if(route.newAccount())return new Choice(Kind.NEW,issuer,null,creator,null);
        if(route.allowed() && issuer.equals(route.issuer()) && creator.equals(route.owner()))return route;
        throw failure(route.kind()==Kind.UNKNOWN||route.kind()==Kind.BUSY?route.kind():Kind.REVIEW);
    }

    public void completePhoneBinding(Locator locator,Choice choice,String token,String creator,String subject,String phone) {
        String actual=subjectHash(choice.issuer(),subject);
        if(!creator.equals(choice.owner()) || !locator.equals(Locator.of("phone",phone))
            || (!choice.newAccount() && !actual.equals(choice.subjectHash())))throw failure(Kind.REVIEW);
        tx.executeWithoutResult(status->{
            Binding prior=binding(locator,true);
            if(prior!=null && (!valid(prior) || !compatible(prior,choice,actual)))throw failure(Kind.REVIEW);
            String canonical=choice.canonicalHash()==null?actual:choice.canonicalHash();
            boolean migrated=!actual.equals(canonical);
            identities.bindPhoneRouted(token,creator,choice.issuer(),subject,phone,migrated);
            store(locator,new Binding(choice.issuer(),actual,canonical,creator,migrated?canonical:null),prior);
        });
    }

    public void confirmNew(Locator contact,Choice selected) {
        confirmNew(contact,selected,newRegistration);
    }

    private void confirmNew(Locator contact,Choice selected,Function<String,String> admission) {
        if(!selected.newAccount())throw failure(Kind.REVIEW);
        Kind current=resolve(contact).kind();
        if(current!=Kind.NEW)throw failure(current==Kind.UNKNOWN||current==Kind.BUSY?current:Kind.REVIEW);
        checkRegistrationAdmission(contact,selected,admission);
    }

    private boolean isRegistration(Choice choice) { return choice.newAccount() && choice.owner()==null; }

    private String checkRegistrationAdmission(Locator contact,Choice selected,Function<String,String> admission) {
        if(!isRegistration(selected))return "";
        String revision=admission.apply(locatorHash(contact));
        if(revision==null)
            throw new DomainException("LOGIN_REGISTRATION_CLOSED","新用户注册暂未开放，请稍后再试");
        return revision;
    }

    /** Logto 1.45 creates the provider user when it identifies a Register interaction. */
    public IdentityApi.Session register(Locator locator,Choice choice,Runnable identify,
            Supplier<LogtoNativeClient.VerifiedUser> token,Function<LogtoNativeClient.VerifiedUser,IdentityApi.Session> bind) {
        return register(locator,choice,identify,token,bind,newRegistration);
    }

    private IdentityApi.Session register(Locator locator,Choice choice,Runnable identify,
            Supplier<LogtoNativeClient.VerifiedUser> token,Function<LogtoNativeClient.VerifiedUser,IdentityApi.Session> bind,
            Function<String,String> admission) {
        if(!isRegistration(choice))throw failure(Kind.REVIEW);
        String revision=checkRegistrationAdmission(locator,choice,admission);
        String attempt=UUID.randomUUID().toString().replace("-", "");
        enrollment("attempt",revision,attempt);
        try {
            identify.run();
        } catch(LogtoNativeClient.ProviderFailure failed) {
            // A missing or 5xx response cannot tell us whether Logto created the account.
            enrollment(failed.status()>=500?"ownership_rejected":"provider_error",revision,attempt);
            throw failed;
        } catch(RuntimeException failed) {
            enrollment("ownership_rejected",revision,attempt);
            throw failed;
        }
        try {
            var result=bind.apply(token.get());
            enrollment("success",revision,attempt);
            return result;
        } catch(RuntimeException failed) {
            enrollment("ownership_rejected",revision,attempt);
            throw failed;
        }
    }

    private static void enrollment(String event,String revision,String attempt) {
        if(revision.isEmpty())return;
        if("attempt".equals(event)||"success".equals(event))
            LOG.info("logto_signup_{} revision={} attempt={}",event,revision,attempt);
        else LOG.warn("logto_signup_{} revision={} attempt={}",event,revision,attempt);
    }

    public IdentityApi.Session complete(Locator locator,Choice choice,String token,String browser,
                                         String subject,String email,String phone,String name) {
        return bindVerified(locator,choice,token,browser,subject,email,phone,name);
    }

    private IdentityApi.Session bindVerified(Locator locator,Choice choice,String token,String browser,
                                             String subject,String email,String phone,String name) {
        if(!choice.allowed() || subject==null || subject.isBlank() || subject.length()>255
            || !locator.equals(Locator.of(locator.channel(),locator.channel().equals("email")?email:phone)))
            throw failure(Kind.REVIEW);
        String actual=subjectHash(choice.issuer(),subject);
        if(!choice.newAccount() && !actual.equals(choice.subjectHash()))throw failure(Kind.REVIEW);
        if(choice.kind()==Kind.MIGRATION && !browser.equals(choice.owner()))throw failure(Kind.REVIEW);
        if(choice.recovery()){
            var current=resolveEmailOtp(locator);
            if(current.kind()==Kind.UNKNOWN||current.kind()==Kind.BUSY)throw failure(Kind.UNKNOWN);
            if(!current.recovery() || !current.subjectHash().equals(actual))throw failure(Kind.REVIEW);
        }
        try {
            return completeOnce(locator,choice,token,browser,subject,email,phone,name,actual);
        } catch (org.springframework.dao.DuplicateKeyException | org.springframework.dao.PessimisticLockingFailureException conflict) {
            return completeOnce(locator,choice,token,browser,subject,email,phone,name,actual);
        }
    }

    private IdentityApi.Session completeOnce(Locator locator,Choice choice,String token,String browser,String subject,
                                               String email,String phone,String name,String actual) {
        return tx.execute(status -> {
            Binding prior=binding(locator,true);
            if(prior!=null && (!valid(prior) || !compatible(prior,choice,actual)))throw failure(Kind.REVIEW);
            if(choice.newAccount() && historical(locator) && (prior==null || !prior.subjectHash().equals(actual)))
                throw failure(Kind.REVIEW);
            if(choice.recovery() && (prior!=null || historical(locator) || recordedSubject(actual)))
                throw failure(Kind.REVIEW);
            var signed=choice.recovery()?identities.recoverRoutedEmail(token,browser,choice.issuer(),subject,email,name,
                    ()->recoveryAllowed(locator,actual))
                :identities.signInRouted(token,browser,choice.issuer(),subject,email,phone,name,
                choice.kind()==Kind.MIGRATION || !actual.equals(choice.canonicalHash()) && !choice.newAccount(),
                choice.newAccount());
            if(choice.owner()!=null && !choice.owner().equals(signed.creatorId()))throw failure(Kind.REVIEW);
            String canonical=choice.canonicalHash()==null?actual:choice.canonicalHash();
            String migrated=localIssuer.equals(choice.issuer()) && !actual.equals(canonical)?canonical:null;
            store(locator,new Binding(choice.issuer(),actual,canonical,signed.creatorId(),migrated),prior);
            return signed;
        });
    }

    public static DomainException failure(Kind kind) {
        if(kind==Kind.BUSY)return new DomainException("LOGIN_DIRECTORY_BUSY","登录请求较多，请稍后重试");
        if(kind==Kind.UNKNOWN)return new DomainException("LOGIN_UNAVAILABLE","暂时无法核实账号，请稍后重试");
        return new DomainException("LOGIN_ACCOUNT_REVIEW","无法确认账号归属，请使用原登录方式或联系支持");
    }

    private static Choice incomplete(Lookup cloud) {
        return stopped(cloud.capacityLimited()?Kind.BUSY:Kind.UNKNOWN);
    }

    private static Choice stopped(Kind kind){return new Choice(kind,null,null,null,null);}
    private Choice candidate(Kind kind,String issuer,String subject) {
        Owner owner=owner(subject);
        if(owner.conflict())return stopped(Kind.REVIEW);
        if(kind==Kind.LOCAL && owner.id()==null)return stopped(Kind.REVIEW);
        return new Choice(kind,issuer,subject,owner.id(),subject);
    }

    private boolean recoveryContact(Locator locator) {
        return recoveryPin!=null && "email".equals(locator.channel())
            && recoveryPin.locatorHash().equals(locatorHash(locator)) && recoveryCanary.includes(locator.value());
    }

    private boolean recoveryAllowed(Locator locator,String subject) {
        return recoveryContact(locator) && registrationEnabled
            && recoveryPin.subjectHash().equals(subject) && recoveryCanary.active();
    }

    private boolean recordedSubject(String hash) {
        return !db.query("""
            SELECT creator_id FROM logto_login_route WHERE subject_hash=? OR canonical_hash=? OR migrated_from_hash=? LIMIT 1
            """,(row,n)->row.getString(1),hash,hash,hash).isEmpty();
    }
    private Choice verified(Binding row) {
        return new Choice(cloudIssuer.equals(row.issuer())?Kind.CLOUD:Kind.LOCAL,row.issuer(),
            row.subjectHash(),row.creator(),row.canonicalHash());
    }
    private boolean valid(Binding row) {
        if(!owner(row.canonicalHash()).matches(row.creator()))return false;
        if(row.migratedFrom()==null)
            return (row.issuer().equals(cloudIssuer)||row.issuer().equals(localIssuer)) && row.subjectHash().equals(row.canonicalHash());
        var migration=bridge.migration(cloudIssuer,row.issuer(),row.subjectHash());
        return migration!=null && row.issuer().equals(localIssuer) && migration.creator().equals(row.creator())
            && migration.oldHash().equals(row.migratedFrom()) && migration.oldHash().equals(row.canonicalHash())
            && !conflicts(row.subjectHash(),row.creator());
    }
    private boolean compatible(Binding row,Choice choice,String actual) {
        return (row.issuer().equals(choice.issuer()) && row.subjectHash().equals(actual))
            || (!actual.equals(choice.canonicalHash()) && localIssuer.equals(choice.issuer())
                && cloudIssuer.equals(row.issuer()) && row.creator().equals(choice.owner())
                && row.subjectHash().equals(choice.canonicalHash()));
    }
    private Choice migratedByCloudSubject(String cloudHash) {
        return db.query("""
            SELECT DISTINCT issuer,subject_hash,canonical_hash,creator_id,migrated_from_hash
            FROM logto_login_route WHERE migrated_from_hash=?
            """,(row,n)->new Binding(row.getString(1),row.getString(2),row.getString(3),row.getString(4),row.getString(5)),cloudHash)
            .stream().filter(this::valid).findFirst().map(this::verified).orElse(null);
    }
    private Owner owner(String hash) {
        List<String> owners=db.query("SELECT creator_id FROM creator_oidc_identity WHERE subject_hash=? UNION SELECT creator_id FROM creator_phone_binding WHERE subject_hash=?",
            (row,n)->row.getString(1),hash,hash);
        return new Owner(owners.size()==1?owners.get(0):null,owners.size()>1);
    }
    private boolean conflicts(String hash,String creator) {
        Owner owner=owner(hash);
        return owner.conflict() || (owner.id()!=null && !owner.id().equals(creator));
    }
    private List<String> historicalEmailOwners(Locator email) {
        return db.queryForList("""
            SELECT creator_id FROM creator_oidc_identity WHERE LOWER(email)=?
            UNION SELECT creator_id FROM creator_google_identity WHERE LOWER(email)=?
            UNION SELECT creator_id FROM creator_authing_identity WHERE LOWER(email)=?
            """,String.class,email.value(),email.value(),email.value());
    }

    private boolean historical(Locator key) {
        if(key.channel().equals("email"))return !historicalEmailOwners(key).isEmpty();
        if(historicalPhoneCoverage)return false;
        String suffix=key.value().substring(key.value().length()-4);
        return !db.queryForList("""
            SELECT creator_id FROM creator_phone_binding WHERE RIGHT(phone_masked,4)=?
            UNION SELECT creator_id FROM creator_oidc_identity WHERE RIGHT(phone_masked,4)=?
            """,String.class,suffix,suffix).isEmpty();
    }
    private Binding binding(Locator locator,boolean locked) {
        return db.query("SELECT issuer,subject_hash,canonical_hash,creator_id,migrated_from_hash FROM logto_login_route WHERE locator_hash=?"
            +(locked?" FOR UPDATE":""),(row,n)->new Binding(row.getString(1),row.getString(2),row.getString(3),
            row.getString(4),row.getString(5)),locatorHash(locator)).stream().findFirst().orElse(null);
    }
    private void store(Locator contact,Binding next,Binding prior) {
        String hash=locatorHash(contact);
        if(prior==null) {
            db.update("INSERT INTO logto_login_route(locator_hash,issuer,subject_hash,canonical_hash,creator_id,migrated_from_hash) VALUES(?,?,?,?,?,?)",
                hash,next.issuer(),next.subjectHash(),next.canonicalHash(),next.creator(),next.migratedFrom());
        } else if(!prior.equals(next)) {
            db.update("UPDATE logto_login_route SET issuer=?,subject_hash=?,canonical_hash=?,creator_id=?,migrated_from_hash=?,verified_at=CURRENT_TIMESTAMP WHERE locator_hash=?",
                next.issuer(),next.subjectHash(),next.canonicalHash(),next.creator(),next.migratedFrom(),hash);
        }
    }
    boolean explicitlyAllowsGoogleLink(NewRegistrationRollout enrollment,String email) {
        return enrollment.explicitlyAllows(locatorHash(Locator.of("email",email)));
    }

    private String locatorHash(Locator key) {
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(contactKey,"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("logto-route\0"+key.channel()+"\0"+key.value()).getBytes(StandardCharsets.UTF_8)));
        }catch(java.security.GeneralSecurityException error){throw new IllegalStateException("Missing contact hashing algorithm",error);}
    }
    static String subjectHash(String issuer,String subject) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((issuer+"\0"+subject).getBytes(StandardCharsets.UTF_8)));
        }catch(java.security.NoSuchAlgorithmException error){throw new IllegalStateException(error);}
    }
    private static Lookup probe(Directory source,Locator contact) {
        Lookup result=source.lookup(contact);
        return result==null || !result.complete()?Lookup.unknown():result;
    }
    private static String one(Lookup result,String issuer) {
        return result.subjects().size()==1?subjectHash(issuer,result.subjects().iterator().next()):null;
    }
}
