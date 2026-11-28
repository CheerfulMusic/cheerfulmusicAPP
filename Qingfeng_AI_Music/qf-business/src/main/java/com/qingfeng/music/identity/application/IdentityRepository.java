package com.qingfeng.music.identity.application;

import java.time.Instant;
import java.util.Optional;

public interface IdentityRepository {
    void create(String creatorId, String tokenHash, Instant createdAt, Instant expiresAt);
    Optional<String> findCreator(String tokenHash, Instant now);
    default Optional<com.qingfeng.music.identity.api.IdentityApi.DiagnosticIdentity> findCreatorAndDiagnostic(String tokenHash,String diagnosticHash,Instant now){return findCreator(tokenHash,now).map(id->new com.qingfeng.music.identity.api.IdentityApi.DiagnosticIdentity(id,null));}
    void addSession(String creator,String hash,Instant expires);
    boolean lockCreator(String creator);
    Optional<String> googleCreator(String subjectHash);
    Optional<com.qingfeng.music.identity.api.IdentityApi.GoogleIdentity> googleIdentity(String creator);
    void bindGoogle(String creator,String subjectHash,String email,String name,Instant now);
    void updateGoogle(String subjectHash,String email,String name,Instant now);
    boolean hasContent(String creator);
    boolean hasFinancialHistory(String creator);
    void moveGuestWorks(String source, String target);
    boolean hasOtherIdentity(String creator);
    void deleteSession(String tokenHash);
}
