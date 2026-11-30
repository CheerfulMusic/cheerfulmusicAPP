package com.qingfeng.music.server;
import com.aliyun.oss.*;
import com.qingfeng.music.infrastructure.storage.*;
import com.qingfeng.music.media.application.MediaFileStore;
import java.net.URL;
import java.time.Instant;
import java.util.Date;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class OssLyricsAudioUrlTest {
    @Test void signsOnlyTheArchivedCloudObjectAndNeverExportsALocalPath()throws Exception {
        var client=mock(OSS.class);String file="11111111-1111-1111-1111-111111111111.mp3";Instant expires=Instant.now().plusSeconds(7200);
        when(client.generatePresignedUrl(eq("private-bucket"),eq("qingfeng/audio/"+file),eq(Date.from(expires)),eq(HttpMethod.GET))).thenReturn(new URL("https://private-bucket.oss-cn-shenzhen.aliyuncs.com/signed?temporary=1"));
        var cloud=new OssMediaFileStore(client,"private-bucket","qingfeng/audio/",mock(LocalMediaFileStore.class));
        var local=mock(MediaFileStore.class);when(local.temporaryReadUrl(file,expires)).thenReturn(java.util.Optional.empty());var routing=new RoutingMediaFileStore(local,cloud,true);
        assertTrue(routing.temporaryReadUrl("oss:"+file,expires).orElseThrow().startsWith("https://"));assertTrue(routing.temporaryReadUrl("local:"+file,expires).isEmpty());
        assertThrows(IllegalArgumentException.class,()->cloud.temporaryReadUrl("../../private.mp3",expires));
        verify(client,never()).putObject(any(com.aliyun.oss.model.PutObjectRequest.class));verify(client,never()).deleteObject(anyString(),anyString());
    }
}
