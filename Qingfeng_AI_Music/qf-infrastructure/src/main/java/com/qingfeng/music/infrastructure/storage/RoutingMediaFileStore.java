package com.qingfeng.music.infrastructure.storage;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.common.exception.DomainException;
import java.io.*;
/** 存储类型随资源写入，不因切换新上传位置而破坏历史本地音频。 */
public final class RoutingMediaFileStore implements MediaFileStore {
    private final MediaFileStore local,oss;
    private final boolean cloud,separateImportWrites;
    public RoutingMediaFileStore(MediaFileStore local,MediaFileStore oss,boolean cloud){this(local,oss,cloud,false);}
    public RoutingMediaFileStore(MediaFileStore local,MediaFileStore oss,boolean cloud,boolean separateImportWrites){
        if(cloud&&oss==null)throw new IllegalArgumentException("OSS尚未配置");
        this.local=local;this.oss=oss;this.cloud=cloud;this.separateImportWrites=separateImportWrites;
    }
    @Override public Saved saveImported(InputStream input)throws IOException{
        if (!cloud || !separateImportWrites) return save(input);
        var saved=oss.saveImported(input);
        return saved.withKey("oss:"+saved.key());
    }
    public Saved save(InputStream input)throws IOException{return save(input,(stage,elapsed)->{});}
    public Saved save(InputStream input,java.util.function.BiConsumer<Stage,Long> observe)throws IOException{
        var saved=(cloud?oss:local).save(input,observe);
        return saved.withKey((cloud?"oss:":"local:")+saved.key());
    }
    @Override public boolean confirmsFreshUpload(Saved saved) {
        return store(saved.key()).confirmsFreshUpload(saved.withKey(value(saved.key())));
    }
    @Override public boolean ossAvailable() { return oss != null; }
    @Override public Saved saveImportedToOss(InputStream input,long maxBytes)throws IOException{
        if (!separateImportWrites) return saveToOss(input,maxBytes);
        if (!ossAvailable()) throw new UploadFailure(null);
        var saved=oss.saveImportedToOss(input,maxBytes);
        return saved.withKey("oss:"+saved.key());
    }
    @Override public Saved saveToOss(InputStream input, long maxBytes) throws IOException {
        if (!ossAvailable()) throw new UploadFailure(null);
        var saved = oss.saveToOss(input, maxBytes);
        return saved.withKey("oss:" + saved.key());
    }
    private MediaFileStore store(String key){if(key.startsWith("oss:")){if(oss==null)throw new DomainException("MEDIA_STORAGE_UNAVAILABLE","此音频需要已配置的OSS存储");return oss;}return local;}
    private String value(String key){return key.startsWith("oss:")?key.substring(4):key.startsWith("local:")?key.substring(6):key;}
    @Override public Saved stageRepair(String key, InputStream bytes) throws IOException {
        var backend = store(key);
        var saved = backend.save(bytes);
        return new Saved((backend == local ? "local:" : "oss:") + saved.key(), saved.size(), saved.contentType(), saved.sha256());
    }
    @Override public void restore(String key, Saved staged) throws IOException {
        var backend = store(key);
        if (backend == store(staged.key())) {
            backend.restore(value(key), new Saved(value(staged.key()), staged.size(), staged.contentType(), staged.sha256()));
            return;
        }
        try (var bytes = open(staged.key())) {
            var copy = backend.save(bytes);
            try {
                if (copy.size() != staged.size() || !copy.sha256().equalsIgnoreCase(staged.sha256()))
                    throw new IOException("跨存储恢复时录音内容变化");
                backend.restore(value(key), copy);
            } finally { backend.discard(copy.key()); }
        }
    }
    public InputStream open(String key)throws IOException{return store(key).open(value(key));}
    public InputStream openForPreview(String key)throws IOException{return store(key).openForPreview(value(key));}
    public InputStream open(String key,long offset)throws IOException{return store(key).open(value(key),offset);}
    public boolean readable(String key)throws IOException{return store(key).readable(value(key));}
    public boolean exists(String key){return store(key).exists(value(key));}
    public long size(String key)throws IOException{return store(key).size(value(key));}
    public java.util.Optional<String> temporaryReadUrl(String key,java.time.Instant expires){return store(key).temporaryReadUrl(value(key),expires);}
    public void discard(String key)throws IOException{store(key).discard(value(key));}
}
