package com.qingfeng.music.infrastructure.storage;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.model.*;
import com.qingfeng.music.media.application.MediaFileStore;
import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Bounded memory per upload. Only the private object's completion makes it visible. */
final class OssAudioMultipart {
    private final OSS client;
    private final String bucket;
    private final int partBytes;

    OssAudioMultipart(OSS client, String bucket, int partBytes) {
        if (partBytes < 102400 || partBytes > 4 * 1024 * 1024)
            throw new IllegalArgumentException("OSS audio parts must be between 100 KiB and 4 MiB");
        this.client=client;
        this.bucket=bucket;
        this.partBytes=partBytes;
    }

    void upload(String key, MediaFileStore.Saved saved, InputStream staged, ObjectMetadata metadata) throws IOException {
        String uploadId=client.initiateMultipartUpload(new InitiateMultipartUploadRequest(bucket,key,metadata)).getUploadId();
        try {
            var parts=new ArrayList<PartETag>();
            long remaining=saved.size();
            while (remaining>0) {
                int count=(int)Math.min(partBytes,remaining);
                byte[] bytes=staged.readNBytes(count);
                if (bytes.length!=count) throw new EOFException("Staged audio truncated");
                parts.add(sendPart(key,uploadId,parts.size()+1,bytes));
                remaining-=count;
            }
            if (staged.read()!=-1) throw new IOException("Staged audio length changed");
            var complete=new CompleteMultipartUploadRequest(bucket,key,uploadId,parts);
            complete.setObjectACL(CannedAccessControlList.Private);
            complete.addHeader("x-oss-forbid-overwrite","true");
            client.completeMultipartUpload(complete);
        } catch (IOException|RuntimeException failure) {
            // The receipt can be lost after the server has published the object.
            boolean published=false;
            try {
                var remote=client.getObjectMetadata(bucket,key);
                published=remote.getContentLength()==saved.size()
                        && saved.sha256().equals(remote.getUserMetadata().get("qf-sha256"))
                        && client.getObjectAcl(bucket,key).getPermission()==ObjectPermission.Private;
            } catch (RuntimeException lookup) { failure.addSuppressed(lookup); }
            try { client.abortMultipartUpload(new AbortMultipartUploadRequest(bucket,key,uploadId)); }
            catch (OSSException abort) { if (!"NoSuchUpload".equals(abort.getErrorCode())) failure.addSuppressed(abort); }
            catch (RuntimeException abort) { failure.addSuppressed(abort); }
            if (!published) throw failure;
        }
    }

    private PartETag sendPart(String key,String uploadId,int number,byte[] bytes) throws IOException {
        byte[] md5;
        try { md5=MessageDigest.getInstance("MD5").digest(bytes); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        for (int attempt=0; ;attempt++) {
            var request=new UploadPartRequest(bucket,key,uploadId,number,new ByteArrayInputStream(bytes),bytes.length);
            request.setMd5Digest(Base64.getEncoder().encodeToString(md5));
            try {
                PartETag part=client.uploadPart(request).getPartETag();
                if (part==null || !HexFormat.of().formatHex(md5).equalsIgnoreCase(part.getETag()) || part.getPartNumber()!=number)
                    throw new IOException("OSS part integrity check failed");
                return part;
            } catch (RuntimeException failure) {
                if (attempt>=1 || !OssMediaFileStore.temporary(failure)) throw failure;
            }
        }
    }
}
