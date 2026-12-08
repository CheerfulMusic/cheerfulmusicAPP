package com.qingfeng.music.infrastructure.storage;

import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.media.application.ImportedAudioKey;
import com.qingfeng.music.common.exception.DomainException;
import com.aliyun.oss.OSS;
import com.aliyun.oss.ClientException;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.common.utils.CRC64;
import com.aliyun.oss.model.*;
import java.io.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.CheckedInputStream;

/** 先在本地暂存并验证容器及大小，再上传私有对象；播放仍经过应用授权。 */
public final class OssMediaFileStore implements MediaFileStore {
    private static final java.util.Set<String> TRANSIENT_CLIENT_ERRORS=java.util.Set.of("ConnectionTimeout","SocketTimeout","SocketException","ConnectionRefused");
    private static final java.util.Set<String> TRANSIENT_OSS_ERRORS=java.util.Set.of("InternalError","ServiceUnavailable","RequestTimeout","SlowDown","TooManyRequests");
    private final OSS client;
    private final String bucket,prefix;
    private final LocalMediaFileStore staging;
    private final OssAudioMultipart multipart;
    private final int partBytes;
    private final boolean verifyUploadCrc;
    public OssMediaFileStore(OSS client,String bucket,String prefix,LocalMediaFileStore staging){
        this(client,bucket,prefix,staging,0);
    }
    public OssMediaFileStore(OSS client,String bucket,String prefix,LocalMediaFileStore staging,int partBytes){
        this(client,bucket,prefix,staging,partBytes,false);
    }
    public OssMediaFileStore(OSS client,String bucket,String prefix,LocalMediaFileStore staging,int partBytes,boolean verifyUploadCrc){
        if(!bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")||!prefix.matches("[a-zA-Z0-9/_-]{1,100}/")||prefix.contains(".."))throw new IllegalArgumentException("OSS存储配置无效");
        this.client=client;this.bucket=bucket;this.prefix=prefix;this.staging=staging;
        this.partBytes=partBytes;
        this.verifyUploadCrc=verifyUploadCrc;
        this.multipart=partBytes==0?null:new OssAudioMultipart(client,bucket,partBytes);
    }
    public Saved save(InputStream input)throws IOException{return save(input,(stage,elapsed)->{});}
    public Saved save(InputStream input,java.util.function.BiConsumer<Stage,Long> observe)throws IOException{
        return uploadStaged(staging.save(input, observe), false, observe);
    }
    @Override public Saved saveImported(InputStream input)throws IOException{
        return uploadStaged(staging.save(input), true, (stage, elapsed) -> {});
    }
    @Override public Saved saveToOss(InputStream input, long maxBytes)throws IOException{
        return uploadStaged(staging.saveOriginal(input, maxBytes), false, (stage, elapsed) -> {});
    }
    @Override public Saved saveImportedToOss(InputStream input,long maxBytes)throws IOException{
        return uploadStaged(staging.saveOriginal(input,maxBytes),true,(stage, elapsed) -> {});
    }
    private Saved uploadStaged(Saved saved, boolean imported, java.util.function.BiConsumer<Stage,Long> observe)throws IOException{
        String destination = imported ? ImportedAudioKey.PREFIX + saved.key() : saved.key();
        String importAttempt = imported ? java.util.UUID.randomUUID().toString() : null;
        try{
            try{return upload(saved,destination,importAttempt,observe);}
            catch(UploadFailure first){
                if(!temporary(first.getCause()))throw first;
                // Reopen the staged file and use the same object key even if the first PUT reached OSS.
                return upload(saved,destination,importAttempt,observe);
            }
        }finally{
            try{staging.discard(saved.key());}
            catch(IOException ignored){java.util.logging.Logger.getLogger(getClass().getName()).warning("audio_staging_cleanup_failed");}
        }
    }
    private Saved upload(Saved saved,String destination,String importAttempt,java.util.function.BiConsumer<Stage,Long> observe)throws UploadFailure{
        long started=System.nanoTime();
        try(var file=staging.open(saved.key())){
            var sha = verifyUploadCrc ? MessageDigest.getInstance("SHA-256") : null;
            var crc = verifyUploadCrc ? new CRC64() : null;
            InputStream content = verifyUploadCrc ? new DigestInputStream(new CheckedInputStream(file,crc),sha) : file;
            var metadata=new ObjectMetadata();metadata.setContentType(saved.contentType());
            metadata.setObjectAcl(CannedAccessControlList.Private);
            metadata.addUserMetadata("qf-sha256",saved.sha256());
            String objectKey=key(destination);
            if (importAttempt==null && multipart!=null && saved.size()>partBytes) {
                multipart.upload(objectKey,saved,content,metadata);
            } else {
                metadata.setContentLength(saved.size());
                var request=new PutObjectRequest(bucket,objectKey,content,metadata);
                if (importAttempt==null) client.putObject(request);
                else putImport(request,saved,importAttempt);
            }
            // A retry/replayed stream may not represent one complete pass. In that case the
            // caller verifies the remote bytes in full, including ambiguous multipart commits.
            if (verifyUploadCrc && HexFormat.of().formatHex(sha.digest()).equalsIgnoreCase(saved.sha256()))
                return new Saved(destination,saved.size(),saved.contentType(),saved.sha256(),crc.getValue());
            return saved.withKey(destination);
        }catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);
        }catch(IOException|RuntimeException failure){throw new UploadFailure(failure);}
        finally{observe.accept(Stage.OSS_UPLOAD,System.nanoTime()-started);}
    }
    private void putImport(PutObjectRequest request,Saved saved,String attempt) {
        request.getMetadata().addUserMetadata("qf-import-attempt",attempt);
        request.addHeader("x-oss-forbid-overwrite","true");
        try {
            client.putObject(request);
        } catch (OSSException conflict) {
            if (!"FileAlreadyExists".equals(conflict.getErrorCode())) throw conflict;
            // A retry may see the object created by its own previous PUT after a lost response.
            var previous=client.getObjectMetadata(bucket,request.getKey());
            if (!attempt.equals(previous.getUserMetadata().get("qf-import-attempt"))
                    || !saved.sha256().equals(previous.getUserMetadata().get("qf-sha256"))
                    || previous.getContentLength()!=saved.size()
                    || !saved.contentType().equals(previous.getContentType())) throw conflict;
        }
    }
    @Override public boolean confirmsFreshUpload(Saved saved) {
        if (!verifyUploadCrc || saved.uploadCrc64() == null) return false;
        try {
            var remote = client.getObjectMetadata(bucket,key(saved.key()));
            return saved.uploadCrc64().equals(remote.getServerCRC()) && saved.size() == remote.getContentLength()
                    && saved.contentType().equals(remote.getContentType())
                    && saved.sha256().equalsIgnoreCase(remote.getUserMetadata().get("qf-sha256"));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
    static boolean temporary(Throwable failure){
        if(failure instanceof ClientException clientFailure){
            String code=clientFailure.getErrorCode();
            return (code!=null && TRANSIENT_CLIENT_ERRORS.contains(code)) || clientFailure.getCause() instanceof java.net.SocketException
                || clientFailure.getCause() instanceof java.net.SocketTimeoutException;
        }
        if(failure instanceof OSSException serviceFailure){
            String code=serviceFailure.getErrorCode();
            return code!=null&&TRANSIENT_OSS_ERRORS.contains(code);
        }
        return false;
    }
    public InputStream open(String value)throws IOException{
        long started=System.nanoTime();
        try{var object=client.getObject(bucket,key(value));
            if (Thread.currentThread().getName().equals("song-share-video"))
                java.util.logging.Logger.getLogger(getClass().getName()).info("share_video_material source=oss status="
                        +(object.getResponse()==null?200:object.getResponse().getStatusCode())
                        +" elapsedMs="+((System.nanoTime()-started)/1_000_000));
            return new FilterInputStream(object.getObjectContent()){
            public void close()throws IOException{object.close();}
        };}catch(RuntimeException e){throw new IOException("云端音频暂不可用",e);}
    }
    public InputStream open(String value,long offset)throws IOException{
        try{var request=new GetObjectRequest(bucket,key(value));request.setRange(offset,-1);
            var object=client.getObject(request);return new FilterInputStream(object.getObjectContent()){
                public void close()throws IOException{object.close();}
            };
        }catch(RuntimeException e){throw new IOException("云端音频暂不可用",e);}
    }
    @Override public InputStream openForPreview(String value)throws IOException{
        try {
            var request=new GetObjectRequest(bucket,key(value));request.setRange(0,-1);
            var object=client.getObject(request);
            return new FilterInputStream(object.getObjectContent()){
                private final java.util.concurrent.atomic.AtomicBoolean closed=new java.util.concurrent.atomic.AtomicBoolean();
                @Override public void close()throws IOException{if(closed.compareAndSet(false,true))object.forcedClose();}
            };
        }catch(RuntimeException failure){throw new IOException("云端音频暂不可用",failure);}
    }
    @Override public void restore(String value, Saved staged) throws IOException {
        if (ImportedAudioKey.matches(value)) throw new IOException("手工导入的音频不能用生成任务覆盖");
        var metadata = new ObjectMetadata();
        metadata.setContentLength(staged.size());
        metadata.setContentType(staged.contentType());
        metadata.setObjectAcl(CannedAccessControlList.Private);
        try (var content = open(staged.key())) {
            client.putObject(new PutObjectRequest(bucket, key(value), content, metadata));
        } catch (RuntimeException failure) { throw new UploadFailure(failure); }
    }
    @Override public boolean readable(String value)throws IOException{
        // Closing a whole-object response may drain the remaining audio. Bound the HTTP response itself.
        var request=new GetObjectRequest(bucket,key(value));request.setRange(0,0);
        try(var object=client.getObject(request)){return object.getObjectContent().read()!=-1;}
        catch(RuntimeException e){throw new IOException("云端音频暂不可用",e);}
    }
    public boolean exists(String value){try{return client.doesObjectExist(bucket,key(value));}catch(RuntimeException e){throw new DomainException("MEDIA_STORAGE_UNAVAILABLE","云端音频暂不可用");}}
    @Override public long size(String value)throws IOException{try{return client.getObjectMetadata(bucket,key(value)).getContentLength();}catch(RuntimeException e){throw new IOException("云端音频暂不可用",e);}}
    public java.util.Optional<String> temporaryReadUrl(String value,java.time.Instant expires){
        if(expires==null||expires.isBefore(java.time.Instant.now().plusSeconds(60))||expires.isAfter(java.time.Instant.now().plusSeconds(21600)))throw new IllegalArgumentException("临时链接有效期不合法");
        try {
            var url=client.generatePresignedUrl(bucket,key(value),java.util.Date.from(expires),com.aliyun.oss.HttpMethod.GET).toURI();
            if(!"https".equalsIgnoreCase(url.getScheme())||url.getHost()==null||!url.getHost().matches("[a-z0-9-]+\\.oss-[a-z0-9-]+\\.aliyuncs\\.com")||url.getHost().contains("-internal."))throw new IllegalStateException("需要公网 HTTPS 音频地址");
            return java.util.Optional.of(url.toString());
        }catch(java.net.URISyntaxException error){throw new IllegalStateException("音频临时链接生成失败");}
    }
    public void discard(String value)throws IOException{try{client.deleteObject(bucket,key(value));}catch(RuntimeException e){throw new IOException("云端音频清理失败");}}
    private String key(String value){if(value==null||(!value.matches("[0-9a-f-]{36}\\.(wav|mp3)")&&!ImportedAudioKey.matches(value)))throw new IllegalArgumentException("非法存储标识");return prefix+value;}
}
