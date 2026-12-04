package com.qingfeng.music.media.application;

import com.qingfeng.music.media.api.*;
import com.qingfeng.music.generation.application.port.GeneratedAudioArchive;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.common.exception.DomainException;
import java.io.*;
import java.time.Instant;
import java.util.*;

public class MediaService implements MediaApi, SharedMediaAccess, GeneratedAudioArchive {
    private java.util.function.Consumer<Content> archiveObserver = ignored -> {};
    public void onArchived(java.util.function.Consumer<Content> observer) { archiveObserver = Objects.requireNonNull(observer); }
    private static final java.util.logging.Logger LOG=java.util.logging.Logger.getLogger(MediaService.class.getName());
    private static final long MAX_AUDIO=20L*1024*1024;
    private final WorkApi works;
    private final MediaRepository repository;
    private final MediaFileStore files;
    private final long capacity;
    public MediaService(WorkApi works,MediaRepository repository,MediaFileStore files,long capacity){
        if(capacity<MAX_AUDIO)throw new IllegalArgumentException("个人容量不能小于单文件上限");
        this.works=works;this.repository=repository;this.files=files;this.capacity=capacity;
    }
    public Asset importAudio(String owner,String work,InputStream input){
        works.requireAdjustmentAccess(owner,work);
        works.get(owner,work);return save(work,"IMPORTED",null,input);}
    public String store(String task,String work,InputStream input){
        return storeCandidate(task,work,"primary",null,input);
    }

    public Optional<String> existingCandidate(String task,String candidate) {
        return repository.findGenerated(task,candidate).filter(this::intact).map(row -> row.asset().id());
    }

    public boolean needsRepair(String work, String task) {
        return repository.repairCandidates(work,task).stream().anyMatch(row -> !intact(row));
    }

    public String storeCandidate(String task,String work,String candidate,com.qingfeng.music.generation.application.port.MusicProvider.AudioInfo source,InputStream input) {
        var existing = repository.findGenerated(task, candidate);
        if (existing.isEmpty()) return save(work,"GENERATED",task,input,candidate,source).id();
        var row = existing.get();
        if (!work.equals(row.asset().workId())) throw new IllegalStateException("音频归档任务与作品不匹配");
        if (intact(row)) return row.asset().id();
        try {
            var staged = files.stageRepair(row.storageKey(), input);
            try { restore(row, staged); }
            finally { files.discard(staged.key()); }
            return row.asset().id();
        } catch (IOException error) { throw unavailable(error); }
    }

    private void restore(MediaRepository.Stored row, MediaFileStore.Saved staged) throws IOException {
        var asset = row.asset();
        if (staged.size() != asset.byteSize() || !asset.sha256().equalsIgnoreCase(staged.sha256())
                || !asset.contentType().equals(staged.contentType()))
            throw new DomainException("ARCHIVE_CONTENT_CHANGED","供应商返回的音频与原录音不符，请核对原任务。");
        files.restore(row.storageKey(), staged);
        if (!intact(row)) throw new IOException("恢复后音频完整性核验失败");
    }

    private boolean intact(MediaRepository.Stored row) {
        if (!files.exists(row.storageKey())) return false;
        try (var input = files.open(row.storageKey())) {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            long size = 0;
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                size += count;
                if (size > row.asset().byteSize()) return false;
                hash.update(buffer, 0, count);
            }
            return size == row.asset().byteSize() && HexFormat.of().formatHex(hash.digest()).equalsIgnoreCase(row.asset().sha256());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        } catch (IOException error) { throw unavailable(error); }
    }

    private static DomainException unavailable(IOException error) {
        var failure = new DomainException("MEDIA_STORAGE_UNAVAILABLE","音频归档暂不可用，请稍后重试。");
        failure.initCause(error);
        return failure;
    }
    private Asset save(String work,String origin,String task,InputStream input){
        return save(work,origin,task,input,"primary",null);
    }
    private Asset save(String work,String origin,String task,InputStream input,String candidate,com.qingfeng.music.generation.application.port.MusicProvider.AudioInfo source){
        // Concurrent deliveries of the same generated candidate may reuse the winner even at full quota.
        if(task==null && !repository.hasRoom(work,capacity))throw new DomainException("STORAGE_QUOTA_EXCEEDED","作品音频容量不足，请联系维护人员扩容");
        MediaFileStore.Saved saved=null;boolean registering=false,rollback=false;MediaRepository.Stored effective=null;
        try{
            saved="IMPORTED".equals(origin)?files.saveImported(input):files.save(input,(stage,nanos)->logArchiveStep(task,candidate,stage,nanos));
            var asset=new Asset(UUID.randomUUID().toString(),work,origin,saved.contentType(),saved.size(),saved.sha256(),Instant.now());
            registering=true;
            long registrationStarted=System.nanoTime();
            try{effective=repository.registerWithinCapacity(asset,saved.key(),task,candidate,source,capacity);}
            catch(MediaRepository.RegistrationFailure error){
                rollback=error.rolledBack();
                if(rollback && error.getCause() instanceof DomainException domain) throw domain;
                throw error;
            }
            finally{if(task!=null)logArchiveStep(task,candidate,MediaFileStore.Stage.REGISTER,System.nanoTime()-registrationStarted);}
            if (task != null && !verifiedArchive(task, candidate, effective, saved)) {
                if (effective.storageKey().equals(saved.key())) throw new IOException("新归档未通过完整性核验");
                restore(effective, saved);
            }
            var registered = effective;
            try {
                var recording = registered.asset();
                archiveObserver.accept(new Content(recording.byteSize(), recording.contentType(),
                    recording.id() + ("audio/wav".equals(recording.contentType()) ? ".wav" : ".mp3"), () -> files.open(registered.storageKey())));
            } catch (RuntimeException previewFailure) {
                System.getLogger(MediaService.class.getName()).log(System.Logger.Level.WARNING, "audio_preview_enqueue_failed");
            }
            return effective.asset();
        }catch(IOException e){
            var failure=new DomainException("MEDIA_STORAGE_UNAVAILABLE","音频保存失败，可以稍后重试");
            failure.initCause(e);
            throw failure;
        }
        finally{
            // A lost commit acknowledgement may refer to a durable asset. Keep its bytes for recovery.
            boolean compensate=!registering||rollback;
            try{if(saved!=null&&(compensate||effective!=null&&!effective.storageKey().equals(saved.key())))files.discard(saved.key());}
            catch(IOException cleanup){/* 孤儿文件由停机维护扫描隔离，避免覆盖原始数据库错误。 */}
        }
    }
    private boolean verifiedArchive(String task, String candidate, MediaRepository.Stored row, MediaFileStore.Saved saved) {
        var asset = row.asset();
        long started = System.nanoTime();
        boolean fresh = saved.uploadCrc64() != null && row.storageKey().equals(saved.key())
                && asset.byteSize() == saved.size() && asset.contentType().equals(saved.contentType())
                && asset.sha256().equalsIgnoreCase(saved.sha256()) && files.confirmsFreshUpload(saved);
        try {
            return fresh || intact(row);
        } finally {
            logArchiveStep(task, candidate, fresh ? MediaFileStore.Stage.VERIFY_UPLOAD : MediaFileStore.Stage.VERIFY_READBACK,
                    System.nanoTime() - started);
        }
    }
    private void logArchiveStep(String task,String candidate,MediaFileStore.Stage stage,long nanos){
        LOG.info("music_archive_step task="+task+" candidate="+candidate+" stage="+stage+" elapsedMs="+java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(nanos));
    }
    public Asset get(String owner,String work,String id){works.get(owner,work);return find(work,id).asset();}
    public Optional<String> generatedRevision(String owner,String work,String asset){works.get(owner,work);return repository.generatedRevision(work,asset);}
    public boolean matchesGenerationRevision(String owner,String work,String asset,String revision){return generatedRevision(owner,work,asset).filter(revision::equals).isPresent();}
    public List<Asset> list(String owner,String work){works.get(owner,work);return repository.list(work);}
    public Asset saveNote(String owner,String work,String asset,String note,long version){
        works.requireAdjustmentAccess(owner,work);
        works.get(owner,work);
        if(note==null||note.length()>500||version<0)throw new DomainException("INVALID_AUDIO_NOTE","备注最多 500 个字符。");
        if(!repository.saveNote(work,asset,note.strip(),version))throw new DomainException("AUDIO_NOTE_CONFLICT","备注已修改或版本已删除，请刷新后重试。");
        return find(work,asset).asset();
    }
    public void deleteVersion(String owner,String work,String asset){works.get(owner,work);find(work,asset);repository.deleteVersion(work,asset);}
    @Override public Asset finalizeVersion(String owner,String work,String id,int version,long workVersion,String title){
        works.get(owner,work);
        if (title==null || title.isBlank() || title.length()>100 || title.codePoints().anyMatch(Character::isISOControl))
            throw new DomainException("INVALID_SONG_FINALIZATION","请确认歌名，最多 100 个字符。");
        var asset=find(work,id).asset();
        if (!"GENERATED".equals(asset.origin()) || !asset.finalizationRequired())
            throw new DomainException("INVALID_SONG_FINALIZATION","这个歌曲版本无需确认定稿。");
        if (!repository.finalizeVersion(work,id,version,workVersion,title.strip()))
            throw new DomainException("SONG_FINALIZATION_CONFLICT","歌名或版本已变化，或音频仍在保存。请刷新后重新确认。");
        return find(work,id).asset();
    }
    public Selection selection(String owner,String work){works.get(owner,work);var value=repository.selection(work);return new Selection(value.assetId(),value.version(),value.assetId()==null?null:find(work,value.assetId()).asset());}
    public Selection select(String owner,String work,String asset,long version){
        works.requireAdjustmentAccess(owner,work);
        works.get(owner,work);find(work,asset);if(!repository.select(work,asset,version))throw new DomainException("AUDIO_SELECTION_CONFLICT","当前歌曲版本已改变，请刷新后再选择。");return selection(owner,work);}
    public void keepOriginal(String owner,String work,String asset){works.get(owner,work);find(work,asset);repository.keepOriginal(work,asset);}
    public Content open(String owner,String work,String id){works.get(owner,work);return content(work,id);}
    @Override public Content openForSnapshot(String owner, String work, String id) {
        works.get(owner, work);
        return stream(find(work, id));
    }
    public Optional<String> temporaryReadUrl(String owner,String work,String asset,Instant expires){
        works.get(owner,work);var stored=find(work,asset);
        if(expires==null||expires.isBefore(Instant.now().plusSeconds(60))||expires.isAfter(Instant.now().plusSeconds(21600)))throw new IllegalArgumentException("临时音频链接有效期不合法");
        return files.temporaryReadUrl(stored.storageKey(),expires);
    }
    public MediaRef locate(String creator,String work,String id){works.get(creator,work);return ref(work,id);}
    public MediaRef ref(String work,String id){
        var stored=find(work,id);
        if(!files.exists(stored.storageKey()))throw new DomainException("MEDIA_NOT_FOUND","音频文件不存在，请联系维护人员恢复备份");
        var asset=stored.asset();
        return new MediaRef(stored.storageKey(),asset.byteSize(),asset.contentType(),
            asset.id()+(asset.contentType().equals("audio/wav")?".wav":".mp3"));
    }
    public Content content(String work,String id){
        var stored=find(work,id);if(!files.exists(stored.storageKey()))throw new DomainException("MEDIA_NOT_FOUND","音频文件不存在，请联系维护人员恢复备份");
        return stream(stored);
    }
    private Content stream(MediaRepository.Stored stored) {
        var asset=stored.asset();return new Content(asset.byteSize(),asset.contentType(),asset.id()+(asset.contentType().equals("audio/wav")?".wav":".mp3"),new MediaApi.Source(){
            public InputStream open()throws IOException{return files.open(stored.storageKey());}
            public InputStream open(long offset)throws IOException{return files.open(stored.storageKey(),offset);}
            public boolean readable()throws IOException{return files.readable(stored.storageKey());}
        });
    }
    private MediaRepository.Stored find(String work,String id){return repository.find(work,id).orElseThrow(()->new DomainException("MEDIA_NOT_FOUND","音频不存在"));}
}
