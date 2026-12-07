package com.qingfeng.music.media.application;
import java.io.*;
public interface MediaFileStore {
    default java.util.Optional<String> temporaryReadUrl(String key,java.time.Instant expires){return java.util.Optional.empty();}
    Saved save(InputStream input)throws IOException;
    default Saved saveImported(InputStream input)throws IOException { return save(input); }
    default boolean ossAvailable() { return false; }
    default Saved saveToOss(InputStream input, long maxBytes) throws IOException { throw new UploadFailure(null); }
    default Saved saveImportedToOss(InputStream input,long maxBytes)throws IOException { return saveToOss(input,maxBytes); }
    default Saved save(InputStream input,java.util.function.BiConsumer<Stage,Long> observe)throws IOException{return save(input);}
    enum Stage { VALIDATE, STAGE_FILE, OSS_UPLOAD, REGISTER, VERIFY_UPLOAD, VERIFY_READBACK }
    /** Confirms this individual upload against a checksum independently computed by the store. */
    default boolean confirmsFreshUpload(Saved saved) { return false; }
    final class UploadFailure extends IOException {
        public UploadFailure(Throwable cause){super("云端音频保存失败",cause);}
    }
    InputStream open(String key)throws IOException;
    default InputStream openForPreview(String key)throws IOException{return open(key);}
    /** Check readable bytes without transferring a whole remote recording. */
    default boolean readable(String key)throws IOException{try(var input=open(key)){return input.read()!=-1;}}
    default InputStream open(String key,long offset)throws IOException{var input=open(key);try{input.skipNBytes(offset);return input;}catch(IOException e){input.close();throw e;}}
    boolean exists(String key);
    /** Metadata only; used for authorized range downloads of imported audio. */
    default long size(String key)throws IOException { throw new IOException("音频存储未提供大小信息"); }
    default Saved stageRepair(String key, InputStream bytes) throws IOException { return save(bytes); }
    /** Replace a registered object's bytes atomically with a staged and verified recording. */
    default void restore(String key, Saved staged) throws IOException {
        throw new IOException("存储器不支持恢复已登记音频");
    }
    void discard(String key)throws IOException;
    record Saved(String key,long size,String contentType,String sha256, Long uploadCrc64) {
        public Saved(String key,long size,String contentType,String sha256) {
            this(key,size,contentType,sha256,null);
        }
        public Saved withKey(String value) { return new Saved(value,size,contentType,sha256,uploadCrc64); }
    }
}
