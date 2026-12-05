package com.qingfeng.music.server.security;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** Short-lived, authenticated server-side state for login replicas. */
public final class SharedLoginState {
    private static final int MAX_PAYLOAD=65536;
    private static final long FLOW_TTL_MS=600_000;
    // Upstream calls are bounded; an interrupted in-flight operation requires a fresh code.
    private static final long MUTATION_TTL_MS=300_000;
    private static final DefaultRedisScript<String> TAKE=new DefaultRedisScript<>("""
        if not redis.call('SET',KEYS[1],ARGV[1],'NX','PX',ARGV[2]) then return 'busy' end
        local value=redis.call('GET',KEYS[2])
        redis.call('DEL',KEYS[2])
        return 'ok:' .. (value or '')
        """,String.class);
    private static final DefaultRedisScript<Long> RENEW=new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1]) ~= ARGV[1] then return 0 end
        return redis.call('PEXPIRE',KEYS[1],ARGV[2])
        """,Long.class);
    private static final DefaultRedisScript<Long> FINISH=new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1]) ~= ARGV[1] then return 0 end
        if tonumber(ARGV[3]) > 0 then redis.call('PSETEX',KEYS[2],ARGV[3],ARGV[2]) end
        redis.call('DEL',KEYS[1])
        return 1
        """,Long.class);
    private static final DefaultRedisScript<String> MATCH=new DefaultRedisScript<>("""
        local value=redis.call('GET',KEYS[1])
        if not value or string.sub(value,1,64)~=ARGV[1] then return nil end
        if ARGV[2]=='1' then redis.call('DEL',KEYS[1]) end
        return string.sub(value,66)
        """,String.class);
    private static final DefaultRedisScript<Long> CANARY_OPEN=new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1]) == 'open' and redis.call('PTTL',KEYS[1]) > 0 then return 1 end
        return 0
        """,Long.class);
    private final StringRedisTemplate redis;
    private final SecretKeySpec key;
    private final SecureRandom random=new SecureRandom();

    public SharedLoginState(StringRedisTemplate redis,String base64Key){
        this.redis=Objects.requireNonNull(redis);
        byte[] bytes=Base64.getDecoder().decode(base64Key.trim());
        if (bytes.length!=32) throw new IllegalArgumentException("Shared native login needs a 256-bit encryption key");
        key=new SecretKeySpec(bytes,"AES");
        Arrays.fill(bytes,(byte)0);
    }
    public static final class Busy extends RuntimeException {}

    boolean canaryLeaseActive(String leaseId) {
        try {
            return Long.valueOf(1).equals(redis.execute(CANARY_OPEN,List.of("qingfeng:login:canary:lease:"+leaseId)));
        } catch(DataAccessException unavailable) {
            return false;
        }
    }

    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE)
    public static final class Unavailable extends RuntimeException {
        Unavailable(){super("Shared identity state unavailable");}
    }
    public final class Claim {
        private final List<String> keys;
        private final String owner;
        private final byte[] original;
        private boolean used;
        private Claim(List<String> keys,String owner,byte[] original){this.keys=keys;this.owner=owner;this.original=original;}
        public byte[] original(){return original;}
        public void ensureOwned(){
            if(used)throw new Unavailable();
            try {
                if (!Long.valueOf(1).equals(redis.execute(RENEW,List.of(keys.get(0)),owner,Long.toString(MUTATION_TTL_MS))))
                    throw new Unavailable();
            } catch(DataAccessException failure){throw new Unavailable();}
        }
        public void finish(byte[] next,long expiresAt){
            if(used)throw new IllegalStateException("Login claim already finished");
            used=true;
            long ttl=next==null ? 0 : Math.min(FLOW_TTL_MS,expiresAt-System.currentTimeMillis());
            String encoded;
            try {
                encoded=ttl>0 ? encrypt(keys.get(1),next) : "";
            } catch(Unavailable failure) {
                try { redis.execute(FINISH,keys,owner,"","0"); } catch(DataAccessException ignored) { /* TTL releases ownership. */ }
                throw failure;
            }
            try {
                Long ok=redis.execute(FINISH,keys,owner,encoded,Long.toString(Math.max(0,ttl)));
                if (!Long.valueOf(1).equals(ok) && ttl>0) throw new Unavailable();
            } catch(DataAccessException failure){
                // TAKE already removed the old state. A lost unlock cannot replay a completed authentication.
                if (ttl>0) throw new Unavailable();
            }
        }
    }
    public Claim take(String binding){
        if(!binding.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("Invalid login binding");
        String prefix="qingfeng:{native-login:"+binding+"}";
        List<String> keys=List.of(prefix+":lock",prefix+":pending");
        String owner=UUID.randomUUID().toString();
        try {
            String result=redis.execute(TAKE,keys,owner,Long.toString(MUTATION_TTL_MS));
            if ("busy".equals(result)) throw new Busy();
            if (result==null || !result.startsWith("ok:")) throw new Unavailable();
            try { return new Claim(keys,owner,result.length()==3?null:decrypt(keys.get(1),result.substring(3))); }
            catch(Unavailable invalid){new Claim(keys,owner,null).finish(null,0);throw invalid;}
        } catch(DataAccessException failure){throw new Unavailable();}
    }
    enum Purpose { OAUTH_CALLBACK, GUEST_ASSOCIATION, YOUTUBE_AUTHORIZATION }

    public void saveYoutubeAuthorization(String owner, String nonce, byte[] payload) {
        save(Purpose.YOUTUBE_AUTHORIZATION, owner, nonce, payload, System.currentTimeMillis() + FLOW_TTL_MS);
    }

    public byte[] takeYoutubeAuthorization(String owner, String nonce) {
        return find(Purpose.YOUTUBE_AUTHORIZATION, owner, nonce, true);
    }

    public void saveYoutubeConnection(String owner, byte[] credentials) {
        String record = youtubeConnectionKey(owner);
        try { redis.opsForValue().set(record, encrypt(record, credentials), java.time.Duration.ofDays(30)); }
        catch (DataAccessException failure) { throw new Unavailable(); }
    }

    public byte[] readYoutubeConnection(String owner) {
        String record = youtubeConnectionKey(owner);
        try {
            String value = redis.opsForValue().get(record);
            return value == null ? null : decrypt(record, value);
        } catch (DataAccessException failure) { throw new Unavailable(); }
    }

    public void removeYoutubeConnection(String owner) {
        try { redis.delete(youtubeConnectionKey(owner)); }
        catch (DataAccessException failure) { throw new Unavailable(); }
    }

    private static String youtubeConnectionKey(String owner) {
        return "qingfeng:youtube:connection:" + fingerprint(owner);
    }
    static String fingerprint(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
    void save(Purpose purpose,String subject,String nonce,byte[] payload,long expiresAt) {
        long ttl=Math.min(FLOW_TTL_MS,expiresAt-System.currentTimeMillis());
        if(ttl<=0)throw new Unavailable();
        String record=recordKey(purpose,subject),match=fingerprint(nonce);
        String value=match+"."+encrypt(record+":"+match,payload);
        try { redis.opsForValue().set(record,value,java.time.Duration.ofMillis(ttl)); }
        catch(DataAccessException failure){throw new Unavailable();}
    }
    byte[] find(Purpose purpose,String subject,String nonce,boolean consume) {
        if(subject==null||nonce==null||nonce.isEmpty()||nonce.length()>1024)return null;
        String record=recordKey(purpose,subject),match=fingerprint(nonce);
        try {
            String value=redis.execute(MATCH,List.of(record),match,consume?"1":"0");
            return value==null ? null : decrypt(record+":"+match,value);
        } catch(DataAccessException failure){throw new Unavailable();}
    }
    private static String recordKey(Purpose purpose,String subject) {
        return "qingfeng:login:"+purpose.name()+":"+fingerprint(subject);
    }
    private String encrypt(String binding,byte[] value){
        if(value.length>MAX_PAYLOAD)throw new Unavailable();
        byte[] iv=new byte[12];random.nextBytes(iv);
        try{
            Cipher cipher=cipher(Cipher.ENCRYPT_MODE,binding,iv);
            byte[] ciphertext=cipher.doFinal(value);byte[] envelope=Arrays.copyOf(iv,iv.length+ciphertext.length);
            System.arraycopy(ciphertext,0,envelope,iv.length,ciphertext.length);
            return Base64.getEncoder().encodeToString(envelope);
        }catch(GeneralSecurityException failure){throw new Unavailable();}
    }
    private byte[] decrypt(String binding,String encoded){
        if(encoded.length()>((MAX_PAYLOAD+30)*4/3+4))throw new Unavailable();
        try{
            byte[] envelope=Base64.getDecoder().decode(encoded);
            if(envelope.length<28)throw new Unavailable();
            return cipher(Cipher.DECRYPT_MODE,binding,Arrays.copyOf(envelope,12)).doFinal(envelope,12,envelope.length-12);
        }catch(GeneralSecurityException|IllegalArgumentException failure){throw new Unavailable();}
    }
    private Cipher cipher(int mode,String binding,byte[] iv)throws GeneralSecurityException {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,key,new GCMParameterSpec(128,iv));
        cipher.updateAAD(binding.getBytes(StandardCharsets.US_ASCII));
        return cipher;
    }
}
