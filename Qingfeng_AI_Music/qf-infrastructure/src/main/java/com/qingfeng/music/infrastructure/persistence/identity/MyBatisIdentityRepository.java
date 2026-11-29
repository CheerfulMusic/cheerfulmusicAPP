package com.qingfeng.music.infrastructure.persistence.identity;

import com.qingfeng.music.identity.application.IdentityRepository;
import java.time.Instant;
import java.util.Optional;

public class MyBatisIdentityRepository implements IdentityRepository {
    private final IdentityMapper mapper;
    public MyBatisIdentityRepository(IdentityMapper mapper) { this.mapper = mapper; }
    public void create(String id, String hash, Instant now, Instant expires) { mapper.insertCreator(id, now); mapper.insertSession(hash,id,expires); }
    public Optional<String> findCreator(String hash, Instant now) { return Optional.ofNullable(mapper.find(hash, now)); }
    @Override public Optional<com.qingfeng.music.identity.api.IdentityApi.DiagnosticIdentity> findCreatorAndDiagnostic(String hash,String diagnosticHash,Instant now){var row=mapper.findDiagnostic(hash,diagnosticHash,now);return row==null?Optional.empty():Optional.of(new com.qingfeng.music.identity.api.IdentityApi.DiagnosticIdentity((String)row.get("creator_id"),(String)row.get("subject_id")));}
    public void addSession(String creator,String hash,Instant expires){mapper.insertSession(hash,creator,expires);}
    public boolean lockCreator(String creator){return mapper.lockCreator(creator)!=null;}
    public Optional<String> googleCreator(String hash){return Optional.ofNullable(mapper.googleCreator(hash));}
    public Optional<com.qingfeng.music.identity.api.IdentityApi.GoogleIdentity> googleIdentity(String creator){return Optional.ofNullable(mapper.googleIdentity(creator));}
    public void bindGoogle(String creator,String hash,String email,String name,Instant now){mapper.bindGoogle(creator,hash,email,name,now);}
    public void updateGoogle(String hash,String email,String name,Instant now){mapper.updateGoogle(hash,email,name,now);}
    public boolean hasContent(String creator){return mapper.contentCount(creator)>0;}
    public boolean hasOtherIdentity(String creator){return mapper.otherIdentityCount(creator)>0;}
    public boolean hasFinancialHistory(String creator){return mapper.financialCount(creator)>0;}
    public void moveGuestWorks(String source,String target){
        mapper.moveWorks(source,target);mapper.moveUsage(source,target);
        // Include bytes reserved by an in-flight audio archive, not just registered assets.
        mapper.addMediaBytes(target,mapper.mediaBytes(source));mapper.clearMediaBytes(source);
        mapper.deleteCreatorSessions(source);
    }
    public void deleteSession(String hash){mapper.deleteSession(hash);}
}
