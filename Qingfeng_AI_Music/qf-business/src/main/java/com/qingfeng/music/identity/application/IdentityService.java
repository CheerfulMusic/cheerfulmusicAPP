package com.qingfeng.music.identity.application;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.credits.FirstLoginCredits;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.transaction.annotation.Transactional;

public class IdentityService implements IdentityApi {
    private static final java.util.regex.Pattern SESSION_TOKEN=java.util.regex.Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final java.util.regex.Pattern DIAGNOSTIC_TOKEN=java.util.regex.Pattern.compile("[a-f0-9-]{72}");
    private final IdentityRepository repository;
    private final FirstLoginCredits firstLoginCredits;
    private final SecureRandom random = new SecureRandom();
    public IdentityService(IdentityRepository repository, FirstLoginCredits firstLoginCredits) {
        this.repository = repository;
        this.firstLoginCredits = firstLoginCredits;
    }
    @Transactional
    public Session create() {
        byte[] bytes = new byte[32]; random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String id = UUID.randomUUID().toString(); Instant now = Instant.now();
        repository.create(id, hash(token), now, now.plus(30, ChronoUnit.DAYS));
        return new Session(token, id);
    }
    public Optional<String> resolve(String token) {
        if (token == null || !SESSION_TOKEN.matcher(token).matches()) return Optional.empty();
        return repository.findCreator(hash(token), Instant.now());
    }
    @Override public Optional<DiagnosticIdentity> resolveForDiagnostics(String token,String diagnosticToken){
        if(token==null||!SESSION_TOKEN.matcher(token).matches())return Optional.empty();
        if(diagnosticToken==null||!DIAGNOSTIC_TOKEN.matcher(diagnosticToken).matches())return resolve(token).map(id->new DiagnosticIdentity(id,null));
        return repository.findCreatorAndDiagnostic(hash(token),hash(diagnosticToken),Instant.now());
    }
    @Transactional
    public void logout(String token){
        if(token==null||!token.matches("[A-Za-z0-9_-]{43}"))return;
        resolve(token).ifPresent(repository::lockCreator);
        repository.deleteSession(hash(token));
    }
    private static String hash(String token) {

        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private String randomToken(){byte[] bytes=new byte[32];random.nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    public Optional<GoogleIdentity> googleIdentity(String creatorId){return repository.googleIdentity(creatorId);}
    @Transactional
    public Session signInWithGoogle(String currentToken,String expectedCreator,String subject,String email,String name){
        return signInGoogle(currentToken,expectedCreator,subject,email,name,true);
    }
    @Transactional
    public Session signInWithExistingGoogle(String currentToken,String expectedCreator,String subject,String email,String name){
        return signInGoogle(currentToken,expectedCreator,subject,email,name,false);
    }
    private Session signInGoogle(String currentToken,String expectedCreator,String subject,String email,String name,boolean allowRegistration){
        if(subject==null||subject.isBlank()||subject.length()>255||!subject.chars().allMatch(c->c>=33&&c<=126))throw googleFailure("GOOGLE_LOGIN_FAILED");
        if(expectedCreator==null||!repository.lockCreator(expectedCreator)||resolve(currentToken).filter(expectedCreator::equals).isEmpty())throw googleFailure("GOOGLE_SESSION_CHANGED");
        // Hashing the issuer/sub key preserves case sensitivity under MySQL's default collation.
        String subjectHash=hash("https://accounts.google.com\u0000"+subject);
        var owner=repository.googleCreator(subjectHash);
        String target=expectedCreator;
        if(owner.isPresent()){
            target=owner.get();
            if(!target.equals(expectedCreator)&&!claimGuestWorks(currentToken,expectedCreator,target))throw googleFailure("GOOGLE_ACCOUNT_CONFLICT");
        }else{
            if(!allowRegistration)throw googleFailure("GOOGLE_VERIFICATION_REQUIRED");
            if(repository.googleIdentity(expectedCreator).isPresent())throw googleFailure("GOOGLE_ACCOUNT_CONFLICT");
            boolean firstLogin = !repository.hasOtherIdentity(expectedCreator);
            repository.bindGoogle(expectedCreator,subjectHash,profile(email,320),profile(name,200),Instant.now());
            if(firstLogin)firstLoginCredits.grant(expectedCreator);
        }
        repository.updateGoogle(subjectHash,profile(email,320),profile(name,200),Instant.now());
        String token=randomToken();repository.addSession(target,hash(token),Instant.now().plus(30,ChronoUnit.DAYS));
        repository.deleteSession(hash(currentToken));
        return new Session(token,target);
    }
    @Transactional
    public boolean claimGuestWorks(String currentToken,String source,String target) {
        if(source==null||target==null||!repository.lockCreator(source)
            ||resolve(currentToken).filter(source::equals).isEmpty())return false;
        if(source.equals(target))return true;
        if(!mayClaimGuestWorks(source))return false;
        if(!repository.lockCreator(target))return false;
        repository.moveGuestWorks(source,target);
        return true;
    }

    @Override
    public boolean mayClaimGuestWorks(String creator) {
        return repository.googleIdentity(creator).isEmpty()
            && !repository.hasOtherIdentity(creator) && !repository.hasFinancialHistory(creator);
    }

    private String profile(String value,int limit){return value==null?null:value.substring(0,Math.min(value.length(),limit));}
    private com.qingfeng.music.common.exception.DomainException googleFailure(String code){return new com.qingfeng.music.common.exception.DomainException(code,"Google登录未完成，当前作品和身份已保留");}
}
