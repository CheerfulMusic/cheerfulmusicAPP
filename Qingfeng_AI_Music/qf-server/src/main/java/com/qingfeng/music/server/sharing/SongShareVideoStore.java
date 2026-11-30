package com.qingfeng.music.server.sharing;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.CannedAccessControlList;
import com.aliyun.oss.model.GetObjectRequest;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.oss.model.PutObjectRequest;
import com.qingfeng.music.media.api.MediaApi.Content;
import com.qingfeng.music.media.api.MediaApi.Source;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class SongShareVideoStore {
    private final Path root;
    private final OSS oss;
    private final String bucket;
    private final String prefix;

    public SongShareVideoStore(Path root, OSS oss, String bucket, String prefix) {
        this.root = root.toAbsolutePath().normalize();
        this.oss = oss;
        this.bucket = bucket;
        this.prefix = prefix;
    }

    Path temporary() throws IOException {
        Files.createDirectories(root);
        return Files.createTempDirectory(root, "render-");
    }

    boolean ready(String key) {
        return oss == null ? Files.isRegularFile(path(key, false))
                : oss.doesObjectExist(bucket, objectKey(key, false));
    }

    void save(String key, Path video, Path audio) throws IOException {
        // The video is published last and acts as the completion marker for both files.
        if (oss == null) {
            Files.createDirectories(path(key, false).getParent());
            Files.move(audio, path(key, true), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Files.move(video, path(key, false), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } else {
            upload(objectKey(key, true), audio, "audio/mp4");
            upload(objectKey(key, false), video, "video/mp4");
        }
    }

    private void upload(String object, Path file, String type) throws IOException {
        var metadata = new ObjectMetadata();
        metadata.setContentType(type);
        metadata.setContentLength(Files.size(file));
        metadata.setObjectAcl(CannedAccessControlList.Private);
        try (var input = Files.newInputStream(file)) {
            oss.putObject(new PutObjectRequest(bucket, object, input, metadata));
        }
    }

    Content file(String key, boolean audio) throws IOException {
        String type = audio ? "audio/mp4" : "video/mp4";
        String filename = audio ? "song-preview.m4a" : "song-share.mp4";
        if (oss == null) {
            Path file = path(key, audio);
            if (!Files.isRegularFile(file)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            return new Content(Files.size(file), type, filename, () -> Files.newInputStream(file));
        }
        String object = objectKey(key, audio);
        long size;
        try {
            size = oss.getObjectMetadata(bucket, object).getContentLength();
        } catch (com.aliyun.oss.OSSException failure) {
            if ("NoSuchKey".equals(failure.getErrorCode())) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            throw failure;
        }
        return new Content(size, type, filename, new Source() {
            @Override public InputStream open() { return open(0); }

            @Override public InputStream open(long offset) {
                var request = new GetObjectRequest(bucket, object);
                if (offset > 0) request.setRange(offset, -1);
                var response = oss.getObject(request);
                return new FilterInputStream(response.getObjectContent()) {
                    @Override public void close() throws IOException { response.close(); }
                };
            }
        });
    }

    private Path path(String key, boolean audio) {
        return root.resolve(key + (audio ? ".m4a" : ".mp4"));
    }

    private String objectKey(String key, boolean audio) {
        return prefix + key + (audio ? ".m4a" : ".mp4");
    }
}