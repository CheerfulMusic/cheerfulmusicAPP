package com.qingfeng.music.server.security;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.identity.api.IdentityApi;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.qingfeng.music.server.security.LogtoAccountRouter.GoogleLinkMethod.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GoogleExistingAccountLinkTest {
    private static final String CLOUD="https://cloud.example.test/oidc", LOCAL="https://local.example.test/oidc";
    private static final String EMAIL="verified.user@gmail.com", NATIVE="native-user", GOOGLE="new-google-sub";
    private static final String OWNER="existing-creator", BROWSER="anonymous-browser", SESSION="browser-session";
    private final LogtoAccountRouter.Locator locator=LogtoAccountRouter.Locator.of("email",EMAIL);
    private final String nativeHash=LogtoAccountRouter.subjectHash(LOCAL,NATIVE);
    private final LogtoAccountRouter.Directory cloud=mock(LogtoAccountRouter.Directory.class);
    private final LogtoAccountRouter.Directory local=mock(LogtoAccountRouter.Directory.class);
    private final LogtoNativeClient client=mock(LogtoNativeClient.class);
    private final LogtoNativeClient.Interaction flow=mock(LogtoNativeClient.Interaction.class);
    private final LogtoIdentityService identities=mock(LogtoIdentityService.class);
    private LogtoAccountRouter router;
    private JdbcTemplate db;

    @BeforeEach void setup() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db=new JdbcTemplate(source);
        db.execute("CREATE TABLE logto_login_route(locator_hash VARCHAR(64) PRIMARY KEY, issuer VARCHAR(200), "+
            "subject_hash VARCHAR(64),canonical_hash VARCHAR(64),creator_id VARCHAR(36),migrated_from_hash VARCHAR(64),verified_at TIMESTAMP)");
        for(String table:List.of("creator_oidc_identity","creator_phone_binding","creator_google_identity","creator_authing_identity")) {
            db.execute("CREATE TABLE "+table+"(subject_hash VARCHAR(64) PRIMARY KEY,creator_id VARCHAR(36),email VARCHAR(320))");
        }
        db.update("INSERT INTO creator_oidc_identity(subject_hash,creator_id,email) VALUES(?,?,?)",nativeHash,OWNER,EMAIL);
        var key=new byte[32];
        var mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key,"HmacSHA256"));
        String lookup=java.util.HexFormat.of().formatHex(mac.doFinal(("logto-route\0email\0"+EMAIL).getBytes(UTF_8)));
        db.update("INSERT INTO logto_login_route VALUES(?,?,?,?,?,NULL,CURRENT_TIMESTAMP)",lookup,LOCAL,nativeHash,nativeHash,OWNER);
        var bridge=mock(LogtoSubjectBridge.class);
        when(bridge.compatibleWithRouting(CLOUD,LOCAL)).thenReturn(true);
        router=new LogtoAccountRouter(CLOUD,LOCAL,cloud,local,db,new TransactionTemplate(new DataSourceTransactionManager(source)),
            identities,bridge,client,Base64.getEncoder().encodeToString(key),false,true,"",null,hash->"percent-revision");
        var shared=mock(SharedLoginState.class);
        when(shared.take(anyString())).thenReturn(mock(SharedLoginState.Claim.class));
        router.useSharedGoogleLinks(shared);
        when(cloud.lookup(locator,false)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of()));
        when(cloud.google(GOOGLE)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of()));
        when(local.lookup(locator)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of(NATIVE)));
        when(client.beginGoogle("proof")).thenReturn(flow);
        when(client.verifyGoogle(flow,"google-connector","proof")).thenReturn("google-verification");
        when(flow.snapshot()).thenReturn(new LogtoNativeClient.Interaction.Snapshot("https://local.example.test/",
            "state","nonce","verifier",List.of()));
        doThrow(new LogtoNativeClient.ProviderFailure(404,"user.identity_not_exist"))
            .when(client).identify(flow,"google-verification");
        when(identities.mayLinkGoogle(SESSION,BROWSER,OWNER)).thenReturn(true);
        when(client.identifiedSignInSubject(flow)).thenReturn(NATIVE);
    }

    @Test void legacyProofCannotMutateAConflictingOrWrongOwner() {
        assertThrows(DomainException.class,()->signIn(DISABLED));
        var proof=legacyProof();
        assertEquals(OWNER,proof.choice().owner());
        when(client.identifiedSignInSubject(flow)).thenReturn("different-user");
        assertThrows(DomainException.class,()->router.finishGoogleLink(proof,flow,SESSION,BROWSER));
        when(client.identifiedSignInSubject(flow)).thenReturn(NATIVE);
        when(identities.mayLinkGoogle(SESSION,BROWSER,OWNER)).thenReturn(false);
        assertThrows(DomainException.class,()->router.finishGoogleLink(proof,flow,SESSION,BROWSER));
        when(identities.mayLinkGoogle(SESSION,BROWSER,OWNER)).thenReturn(true);
        when(local.googleLinkStatus(locator,NATIVE,GOOGLE)).thenReturn(LogtoAccountRouter.GoogleLinkStatus.CONFLICT);
        when(local.google(GOOGLE)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of()));
        assertThrows(DomainException.class,()->router.finishGoogleLink(proof,flow,SESSION,BROWSER));
        verify(client,never()).stageGoogleLink(any(),anyString());
        verify(client,never()).switchToRegister(any());
        verify(client,never()).complete(any());
    }

    @Test void confirmedVendorLinkSignsIntoOnlyThePinnedExistingOwnerWithoutRegistration() {
        var proof=legacyProof();
        var committed=new AtomicBoolean();
        when(local.googleLinkStatus(locator,NATIVE,GOOGLE)).thenAnswer(call->committed.get()
            ?LogtoAccountRouter.GoogleLinkStatus.LINKED:LogtoAccountRouter.GoogleLinkStatus.EMPTY);
        when(local.google(GOOGLE)).thenAnswer(call->LogtoAccountRouter.Lookup.complete(committed.get()?Set.of(NATIVE):Set.of()));
        when(client.complete(flow)).thenAnswer(call->{
            committed.set(true);
            return new LogtoNativeClient.VerifiedUser(NATIVE,EMAIL,null,null);
        });
        when(identities.signInRouted(SESSION,BROWSER,LOCAL,NATIVE,EMAIL,null,null,false,false))
            .thenReturn(new IdentityApi.Session("existing-owner-session",OWNER));
        var signed=router.finishGoogleLink(proof,flow,SESSION,BROWSER);
        assertEquals(OWNER,signed.creatorId());
        verify(client).stageGoogleLink(flow,"google-verification");
        verify(client,never()).switchToRegister(any());
        verify(identities).signInRouted(SESSION,BROWSER,LOCAL,NATIVE,EMAIL,null,null,false,false);
    }

    @Test void emailPercentageCannotAdmitAnUnlistedNewGoogleAccount() {
        var fresh=LogtoAccountRouter.Locator.of("email","fresh@example.test");
        when(cloud.lookup(fresh,false)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of()));
        when(local.lookup(fresh)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of()));
        router.useGoogleRegistrationRollout(mock(NewRegistrationRollout.class));
        var choice=router.resolve(fresh);
        assertTrue(choice.newAccount());
        assertDoesNotThrow(()->router.confirmNew(fresh,choice));
        var denied=assertThrows(DomainException.class,()->router.signInWithGoogle(SESSION,BROWSER,GOOGLE,
            fresh.value(),"proof","google-connector"));
        assertEquals("LOGIN_REGISTRATION_CLOSED",denied.code());
        verify(client,never()).beginGoogle(anyString());
        assertEquals("LOGIN_ACCOUNT_REVIEW",assertThrows(DomainException.class,()->signIn(OWNER_SESSION)).code());
    }

    @Test void withdrawingGoogleAllowlistAfterProviderLoginCannotCreateAnAccount() {
        var fresh=LogtoAccountRouter.Locator.of("email","fresh@example.test");
        when(cloud.lookup(fresh,false)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of()));
        when(local.lookup(fresh)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of()));
        var enrollment=mock(NewRegistrationRollout.class);
        when(enrollment.explicitlyAllowedRevision(anyString())).thenReturn("canary-revision","canary-revision",null);
        router.useGoogleRegistrationRollout(enrollment);
        var denied=assertThrows(DomainException.class,()->router.signInWithGoogle(SESSION,BROWSER,GOOGLE,
            fresh.value(),"proof","google-connector"));
        assertEquals("LOGIN_REGISTRATION_CLOSED",denied.code());
        verify(client).identify(flow,"google-verification");
        verify(client,never()).complete(any());
    }

    @Test void aRecentOriginalOwnerCanLinkWithGoogleWithoutAnotherEmailCode() {
        when(identities.hasRecentOwnerSession(SESSION,OWNER,OWNER)).thenReturn(true);
        when(identities.mayLinkGoogle(SESSION,OWNER,OWNER)).thenReturn(true);
        var committed=new AtomicBoolean();
        when(local.googleLinkStatus(locator,NATIVE,GOOGLE)).thenAnswer(call->committed.get()
            ?LogtoAccountRouter.GoogleLinkStatus.LINKED:LogtoAccountRouter.GoogleLinkStatus.EMPTY);
        when(local.google(GOOGLE)).thenAnswer(call->LogtoAccountRouter.Lookup.complete(committed.get()?Set.of(NATIVE):Set.of()));
        when(client.complete(flow)).thenAnswer(call->{
            committed.set(true);
            return new LogtoNativeClient.VerifiedUser(NATIVE,EMAIL,null,null);
        });
        when(identities.signInRouted(SESSION,OWNER,LOCAL,NATIVE,EMAIL,null,null,false,false))
            .thenReturn(new IdentityApi.Session("owner-session",OWNER));
        var signed=router.signInWithGoogle(SESSION,OWNER,GOOGLE,EMAIL,"proof","google-connector",OWNER_SESSION,()->true);
        assertEquals(OWNER,signed.creatorId());
        verify(client).identifyRelatedGoogle(flow,"google-verification");
        verify(client,never()).sendCode(any(),anyString(),anyString(),anyString());
        verify(client,never()).stageGoogleLink(any(),anyString());
        verify(client,never()).switchToRegister(any());
        verify(identities).signInRouted(SESSION,OWNER,LOCAL,NATIVE,EMAIL,null,null,false,false);
    }

    @Test void matchingEmailWithAnAnonymousSessionStillRequiresIndependentVerification() {
        assertEquals("LOGIN_ACCOUNT_REVIEW",assertThrows(DomainException.class,()->signIn(OWNER_SESSION)).code());
        verify(client,never()).identifyRelatedGoogle(any(),anyString());
        verify(client,never()).complete(any());
    }

    @Test void mismatchedRelatedSubjectCannotBeSubmittedEvenWithRecentOwnerSession() {
        when(identities.hasRecentOwnerSession(SESSION,OWNER,OWNER)).thenReturn(true);
        when(identities.mayLinkGoogle(SESSION,OWNER,OWNER)).thenReturn(true);
        when(client.identifiedSignInSubject(flow)).thenReturn("different-local-subject");
        assertThrows(DomainException.class,()->router.signInWithGoogle(SESSION,OWNER,GOOGLE,EMAIL,"proof","google-connector",OWNER_SESSION,()->true));
        verify(client,never()).complete(any());
        verify(client,never()).stageGoogleLink(any(),anyString());
    }

    @Test void independentOwnerSessionMustAlsoBeRecentAndUnrevoked() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db=new JdbcTemplate(source);
        db.execute("CREATE TABLE creator_session(token_hash VARCHAR(64) PRIMARY KEY,creator_id VARCHAR(36),expires_at TIMESTAMP)");
        var sessions=mock(IdentityApi.class);
        when(sessions.resolve(SESSION)).thenReturn(java.util.Optional.of(OWNER));
        var service=new LogtoIdentityService(db,sessions,null,null);
        String hash=java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(SESSION.getBytes(UTF_8)));
        Instant standardExpiry=Instant.now().plus(30,ChronoUnit.DAYS);
        db.update("INSERT INTO creator_session VALUES(?,?,?)",hash,OWNER,Timestamp.from(standardExpiry.minusSeconds(30)));
        assertTrue(service.hasRecentOwnerSession(SESSION,OWNER,OWNER));
        assertFalse(service.hasRecentOwnerSession(SESSION,BROWSER,OWNER));
        db.update("UPDATE creator_session SET expires_at=?",Timestamp.from(standardExpiry.minus(11,ChronoUnit.MINUTES)));
        assertFalse(service.hasRecentOwnerSession(SESSION,OWNER,OWNER));
        when(sessions.resolve(SESSION)).thenReturn(java.util.Optional.empty());
        assertFalse(service.hasRecentOwnerSession(SESSION,OWNER,OWNER));
    }

    @Test void verifiedPersonalGmailRestoresTheExistingOwnerWithoutSendingAnEmail() {
        var committed=new AtomicBoolean();
        when(local.googleLinkStatus(locator,NATIVE,GOOGLE)).thenAnswer(call->committed.get()
            ?LogtoAccountRouter.GoogleLinkStatus.LINKED:LogtoAccountRouter.GoogleLinkStatus.EMPTY);
        when(local.google(GOOGLE)).thenAnswer(call->LogtoAccountRouter.Lookup.complete(committed.get()?Set.of(NATIVE):Set.of()));
        when(client.complete(flow)).thenAnswer(call->{
            committed.set(true);
            return new LogtoNativeClient.VerifiedUser(NATIVE,EMAIL,null,null);
        });
        when(identities.signInRouted(SESSION,BROWSER,LOCAL,NATIVE,EMAIL,null,null,false,false))
            .thenReturn(new IdentityApi.Session("owner-session",OWNER));
        assertEquals(OWNER,signIn(VERIFIED_GMAIL).creatorId());
        verify(client).identifyRelatedGoogle(flow,"google-verification");
        verify(client,never()).sendCode(any(),anyString(),anyString(),anyString());
        verify(client,never()).switchToRegister(any());
        verify(client,never()).stageGoogleLink(any(),anyString());
        verify(identities,never()).hasRecentOwnerSession(anyString(),anyString(),anyString());
        verify(identities).signInRouted(SESSION,BROWSER,LOCAL,NATIVE,EMAIL,null,null,false,false);
    }

    @Test void verifiedGmailCannotMutateWhenCloudOwnerLookupIsIncompleteOrFindsAnAccount() {
        var noCloudOwner=LogtoAccountRouter.Lookup.complete(Set.of());
        when(cloud.lookup(locator,false)).thenReturn(noCloudOwner,LogtoAccountRouter.Lookup.unknown(),
            noCloudOwner,LogtoAccountRouter.Lookup.complete(Set.of("cloud-owner")));
        assertEquals("LOGIN_UNAVAILABLE",assertThrows(DomainException.class,()->signIn(VERIFIED_GMAIL)).code());
        assertEquals("LOGIN_ACCOUNT_REVIEW",assertThrows(DomainException.class,()->signIn(VERIFIED_GMAIL)).code());
        verify(client,never()).identifyRelatedGoogle(any(),anyString());
        verify(client,never()).complete(any());
    }

    @Test void withdrawalOfExplicitScopeStopsTheGoogleBindingBeforeSubmission() {
        when(local.googleLinkStatus(locator,NATIVE,GOOGLE)).thenReturn(LogtoAccountRouter.GoogleLinkStatus.EMPTY);
        when(local.google(GOOGLE)).thenReturn(LogtoAccountRouter.Lookup.complete(Set.of()));
        var admitted=new AtomicBoolean(true);
        var denied=assertThrows(DomainException.class,()->router.signInWithGoogle(SESSION,BROWSER,GOOGLE,
            EMAIL,"proof","google-connector",VERIFIED_GMAIL,()->admitted.getAndSet(false)));
        assertEquals("LOGIN_ACCOUNT_REVIEW",denied.code());
        verify(client).identifyRelatedGoogle(flow,"google-verification");
        verify(client,never()).complete(any());
    }

    @Test void verifiedGmailCannotMutateWhenAnIndependentHistoricalOwnerHasTheSameEmail() {
        db.update("INSERT INTO creator_authing_identity(subject_hash,creator_id,email) VALUES(?,?,?)",
            "historic-subject","different-creator",EMAIL);
        assertEquals("LOGIN_ACCOUNT_REVIEW",assertThrows(DomainException.class,()->signIn(VERIFIED_GMAIL)).code());
        verify(client,never()).identifyRelatedGoogle(any(),anyString());
        verify(client,never()).complete(any());
    }

    private LogtoAccountRouter.GoogleLinkProof legacyProof() {
        return new LogtoAccountRouter.GoogleLinkProof(locator,router.resolve(locator),GOOGLE,
            "google-verification",flow.snapshot(),System.currentTimeMillis());
    }

    private IdentityApi.Session signIn(LogtoAccountRouter.GoogleLinkMethod link) {
        return router.signInWithGoogle(SESSION,BROWSER,GOOGLE,EMAIL,"proof","google-connector",link,()->true);
    }
}
