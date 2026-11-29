package com.qingfeng.music.infrastructure.persistence.identity;

import org.apache.ibatis.annotations.*;
import java.time.Instant;

@Mapper
public interface IdentityMapper {
    @Insert("INSERT INTO creator(id,created_at) VALUES(#{id},#{now})") void insertCreator(@Param("id") String id, @Param("now") Instant now);
    @Insert("INSERT INTO creator_session(token_hash,creator_id,expires_at) VALUES(#{hash},#{id},#{expires})") void insertSession(@Param("hash") String hash, @Param("id") String id, @Param("expires") Instant expires);
    @Select("SELECT creator_id FROM creator_session WHERE token_hash=#{hash} AND expires_at>#{now}") String find(@Param("hash") String hash, @Param("now") Instant now);
    @Select("SELECT s.creator_id,a.subject_id FROM creator_session s LEFT JOIN diagnostic_authorization a ON a.token_hash=#{diagnosticHash} AND a.creator_id=s.creator_id AND a.revoked_at IS NULL AND a.expires_at>CURRENT_TIMESTAMP(6) WHERE s.token_hash=#{hash} AND s.expires_at>#{now}")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    java.util.Map<String,Object> findDiagnostic(@Param("hash")String hash,@Param("diagnosticHash")String diagnosticHash,@Param("now")Instant now);
    @Select("SELECT id FROM creator WHERE id=#{id} FOR UPDATE") String lockCreator(String id);
    @Select("SELECT creator_id FROM creator_google_identity WHERE subject_hash=#{hash}") String googleCreator(String hash);
    @Select("SELECT subject_hash,email,display_name AS name FROM creator_google_identity WHERE creator_id=#{id}") com.qingfeng.music.identity.api.IdentityApi.GoogleIdentity googleIdentity(String id);
    @Insert("INSERT INTO creator_google_identity(subject_hash,creator_id,email,display_name,created_at,updated_at) VALUES(#{hash},#{id},#{email},#{name},#{now},#{now})")
    void bindGoogle(@Param("id")String id,@Param("hash")String hash,@Param("email")String email,@Param("name")String name,@Param("now")Instant now);
    @Update("UPDATE creator_google_identity SET email=#{email},display_name=#{name},updated_at=#{now} WHERE subject_hash=#{hash}")
    void updateGoogle(@Param("hash")String hash,@Param("email")String email,@Param("name")String name,@Param("now")Instant now);
    @Select("SELECT (SELECT COUNT(*) FROM music_work WHERE owner_id=#{id}) + (SELECT COUNT(*) FROM model_usage_reservation WHERE owner_id=#{id}) + (SELECT COUNT(*) FROM credit_ledger WHERE owner_id=#{id}) + (SELECT COUNT(*) FROM payment_order WHERE creator_id=#{id})") long contentCount(String id);
    @Select("SELECT (SELECT COUNT(*) FROM creator_oidc_identity WHERE creator_id=#{id}) + (SELECT COUNT(*) FROM creator_authing_identity WHERE creator_id=#{id})") long otherIdentityCount(String id);
    @Select("SELECT (SELECT COUNT(*) FROM credit_ledger WHERE owner_id=#{id}) + (SELECT COUNT(*) FROM payment_order WHERE creator_id=#{id})") long financialCount(String id);
    @Update("UPDATE music_work SET owner_id=#{target} WHERE owner_id=#{source}") void moveWorks(@Param("source")String source,@Param("target")String target);
    @Update("UPDATE model_usage_reservation SET owner_id=#{target} WHERE owner_id=#{source}") void moveUsage(@Param("source")String source,@Param("target")String target);
    @Select("SELECT media_bytes FROM creator WHERE id=#{id}") long mediaBytes(String id);
    @Update("UPDATE creator SET media_bytes=media_bytes+#{bytes} WHERE id=#{id}") void addMediaBytes(@Param("id")String id,@Param("bytes")long bytes);
    @Update("UPDATE creator SET media_bytes=0 WHERE id=#{id}") void clearMediaBytes(String id);
    @Delete("DELETE FROM creator_session WHERE creator_id=#{id}") void deleteCreatorSessions(String id);
    @Delete("DELETE FROM creator_session WHERE token_hash=#{hash}") void deleteSession(String hash);
}
