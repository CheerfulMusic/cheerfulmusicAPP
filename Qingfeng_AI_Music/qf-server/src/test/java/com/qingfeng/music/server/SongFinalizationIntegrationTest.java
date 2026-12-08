package com.qingfeng.music.server;

import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.application.MediaService;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.query.WorkLibraryQuery;
import com.qingfeng.music.sharing.api.SharingApi;
import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.preview.DistributionPreviewLauncher;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
    "spring.datasource.url=jdbc:h2:mem:song_finalization;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "qingfeng.generation.enabled=true", "qingfeng.invite-gate.enabled=false",
    "qingfeng.distribution.preview-enabled=true", "qingfeng.distribution.preview-media-directory=."
})
@ActiveProfiles("test")
@Import({GenerationSubmissionIntegrationTest.Providers.class, DistributionPreviewLauncher.Fixture.class})
class SongFinalizationIntegrationTest {
    @Autowired IdentityApi identity;
    @Autowired WorkApi works;
    @Autowired LyricsApi lyrics;
    @Autowired GenerationApi generation;
    @Autowired MediaService media;
    @Autowired SharingApi sharing;
    @Autowired ArtistProfileService artists;
    @Autowired WorkLibraryQuery library;
    @Autowired DistributionService distribution;
    @Autowired JdbcTemplate db;
    @Value("${local.server.port}") int port;
    private final ObjectMapper json=new ObjectMapper();
    private final HttpClient client=HttpClient.newHttpClient();

    @Test void finalizesOnlyTheConfirmedVersionAndPreservesTheOriginalShareAfterRegeneration() throws Exception {
        var session=identity.create();
        String owner=session.creatorId();
        db.update("""
            INSERT INTO creator_oidc_identity(subject_hash,creator_id,display_name,created_at,updated_at)
            VALUES(?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """,UUID.randomUUID().toString(),owner,"Test artist");
        var old=works.create(owner,new WorkApi.Draft("","","Old story","","民谣","Old song"));
        var legacy=media.importAudio(owner,old.id(),new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        db.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?",legacy.id());
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V47__music_video_projects.sql"),
            new ClassPathResource("db/migration/V54__song_share_statistics.sql"),
            new ClassPathResource("db/migration/V60__song_finalization.sql"))
            .execute(db.getDataSource());
        assertFalse(media.get(owner,old.id(),legacy.id()).awaitingFinalization());
        assertFalse(library.list(owner,0).stream().filter(item -> item.work().id().equals(old.id()))
            .findFirst().orElseThrow().awaitingFinalization());

        var work=works.create(owner,new WorkApi.Draft("","","Photo story","","民谣","The tide"));
        var first=lyrics.save(owner,work.id(),work.version(),"The tide","[Verse]\nThe first tide");
        lyrics.confirm(owner,work.id(),first.id());
        String root="/api/app/works/"+work.id();
        var rejectPublic=post(session.token(),root+"/generations",Map.of(
            "revisionId",first.id(),"requestKey",UUID.randomUUID().toString(),"publishToDiscover",true));
        blocked(rejectPublic);
        assertTrue(generation.list(owner,work.id()).isEmpty());

        var task=generation.submit(owner,work.id(),first.id(),UUID.randomUUID().toString());
        String asset=archive(task);
        String finalize=root+"/audio/"+asset+"/finalize";
        var finish=Map.of("version",1,"workVersion",work.version(),"title","The tide");
        assertTrue(media.get(owner,work.id(),asset).awaitingFinalization());
        assertEquals(409,post(session.token(),finalize,finish).statusCode());
        db.update("UPDATE generation_task SET status='SAVING' WHERE id=?", task.id());
        assertTrue(library.list(owner,0).stream().filter(item -> asset.equals(item.audioId()))
            .findFirst().orElseThrow().awaitingFinalization());
        assertEquals(404,post(identity.create().token(),finalize,finish).statusCode());
        assertEquals(409,post(session.token(),finalize,Map.of("version",2,"workVersion",work.version(),"title","The tide")).statusCode());
        assertEquals(409,post(session.token(),finalize,Map.of("version",1,"workVersion",99,"title","The tide")).statusCode());

        var share=Map.of("assetId",asset,"revisionId",first.id(),"publicSong",true);
        String publishPath="/api/app/artist-profile/releases/"+work.id()+"/publication";
        var publish=Map.of("assetId",asset,"title","The tide","stageName","Test artist");
        var order=Map.of("workId",work.id(),"assetId",asset,"requestKey",UUID.randomUUID().toString(),
            "platforms",List.of("spotify"),"termsVersion",DistributionService.TERMS);
        blocked(post(session.token(),root+"/shares",share));
        blocked(send(session.token(),"PUT",publishPath,publish));
        blocked(post(session.token(),"/api/app/distribution/orders",order));
        assertTrue(distribution.songs(owner,work.id(),0).recordings().isEmpty());

        assertEquals("The tide",value(post(session.token(),finalize,finish),"finalizedTitle"));
        assertEquals("SAVING", db.queryForObject("SELECT status FROM generation_task WHERE id=?", String.class, task.id()));
        completeTask(task,asset);
        assertFalse(library.list(owner,0).stream().filter(item -> asset.equals(item.audioId()))
            .findFirst().orElseThrow().awaitingFinalization());
        assertEquals("The tide",value(post(session.token(),finalize,finish),"finalizedTitle"));
        assertEquals(409,post(session.token(),finalize,Map.of("version",1,"workVersion",work.version(),"title","Changed")).statusCode());
        assertNull(artists.selection(owner,work.id()).song());
        String rename = root+"/audio/"+asset+"/title";
        var renameRequest = Map.of("workVersion",work.version(),"previousTitle","The tide","title","Evening tide");
        assertEquals(404, send(identity.create().token(),"PUT",rename,renameRequest).statusCode());
        var renamed = send(session.token(),"PUT",rename,renameRequest);
        assertEquals(200,renamed.statusCode(),renamed.body());
        assertEquals("Evening tide",json.readTree(renamed.body()).path("asset").path("finalizedTitle").asText());
        assertEquals("Evening tide",library.list(owner,0).stream().filter(item->item.work().id().equals(work.id())).findFirst().orElseThrow().finalizedTitle());
        assertEquals(409,send(session.token(),"PUT",rename,renameRequest).statusCode());
        assertEquals(200,send(session.token(),"PUT",rename,Map.of("workVersion",work.version(),"previousTitle","Evening tide","title","The tide")).statusCode());
        String token=value(post(session.token(),root+"/shares",share),"token");
        var released=send(session.token(),"PUT",publishPath,Map.of("assetId",asset,"title","Another name","stageName","Test artist"));
        assertEquals(200,released.statusCode(),released.body());
        assertEquals(asset,artists.selection(owner,work.id()).song().assetId());
        assertEquals("The tide",artists.selection(owner,work.id()).song().title());
        var publicRename = send(session.token(),"PUT",rename,renameRequest);
        assertEquals(200,publicRename.statusCode(),publicRename.body());
        assertEquals("Evening tide",artists.selection(owner,work.id()).song().title());
        assertEquals(200,send(session.token(),"PUT",rename,Map.of("workVersion",work.version(),"previousTitle","Evening tide","title","The tide")).statusCode());
        assertEquals("The tide",distribution.songs(owner,work.id(),0).recordings().get(0).title());
        assertFalse(value(post(session.token(),"/api/app/distribution/orders",order),"id").isBlank());

        var draft=lyrics.save(owner,work.id(),work.version(),"The tide","[Verse]\nA different tide",first.id());
        blockedRevision(post(session.token(),root+"/shares",Map.of("assetId",asset,"revisionId",draft.id())));
        lyrics.confirm(owner,work.id(),draft.id());
        var next=generation.submit(owner,work.id(),draft.id(),UUID.randomUUID().toString());
        String second=archive(next);
        completeTask(next,second);
        assertTrue(media.get(owner,work.id(),second).awaitingFinalization());
        blocked(post(session.token(),root+"/shares",Map.of("assetId",second,"revisionId",draft.id())));
        assertEquals(asset,artists.selection(owner,work.id()).song().assetId());
        assertEquals(first.id(),media.generatedRevision(owner,work.id(),asset).orElseThrow());
        assertEquals("[Verse]\nThe first tide",sharing.get(token).lyrics());
        assertEquals("The tide",sharing.get(token).title());
        var pendingWork=works.create(owner,new WorkApi.Draft("","","Another photo","","民谣","照片创作"));
        var pendingLyrics=lyrics.save(owner,pendingWork.id(),0,"海风的信","[Verse]\n海风吹过");
        lyrics.confirm(owner,pendingWork.id(),pendingLyrics.id());
        var pendingTask=generation.submit(owner,pendingWork.id(),pendingLyrics.id(),UUID.randomUUID().toString());
        String pendingAsset=archive(pendingTask);
        var draftRename=send(session.token(),"PUT","/api/app/works/"+pendingWork.id()+"/audio/"+pendingAsset+"/title",
            Map.of("workVersion",0,"title","海风寄来的信"));
        assertEquals(200,draftRename.statusCode(),draftRename.body());
        assertEquals("海风寄来的信",works.get(owner,pendingWork.id()).title());
        assertTrue(media.get(owner,pendingWork.id(),pendingAsset).awaitingFinalization());
        try (var stream=sharing.audio(token).source().open()) {
            assertArrayEquals(new GiftWorkflowIntegrationTest().wav(),stream.readAllBytes());
        }
        var previous = artists.selection(owner,work.id()).song();
        var response = post(session.token(),root+"/audio/"+second+"/finalize-publication",Map.of(
            "version",2,"workVersion",work.version(),"title","The tide","requestId",UUID.randomUUID().toString(),
            "previousAssetId",previous.assetId(),"previousReleaseVersion",previous.version()));
        assertEquals(200,response.statusCode(),response.body());
        var published = json.readTree(response.body());
        assertEquals("The tide",published.path("asset").path("finalizedTitle").asText());
        assertEquals(second,published.path("publication").path("song").path("assetId").asText());
        assertTrue(published.path("publication").path("song").path("onDiscover").asBoolean());
        assertTrue(published.path("intent").isNull());
        assertEquals("[Verse]\nThe first tide", sharing.get(token).lyrics());
        artists.makePrivate(owner,work.id());
        var privateRename=send(session.token(),"PUT",root+"/audio/"+second+"/title",Map.of(
            "workVersion",work.version(),"previousTitle","The tide","title","A new tide"));
        assertEquals(200,privateRename.statusCode(),privateRename.body());
        assertEquals("A new tide",media.get(owner,work.id(),second).finalizedTitle());
        assertEquals("The tide",media.get(owner,work.id(),asset).finalizedTitle());
        assertEquals("The tide",sharing.get(token).title());
    }

    private String archive(GenerationApi.Task task) throws Exception {
        return media.store(task.id(),task.workId(),new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
    }

    private void completeTask(GenerationApi.Task task,String asset) {
        db.update("UPDATE generation_task SET status='SUCCEEDED',asset_id=? WHERE id=?",asset,task.id());
    }

    private void blocked(HttpResponse<String> response) {
        assertEquals(409,response.statusCode(),response.body());
        assertTrue(response.body().contains("SONG_FINALIZATION_REQUIRED"),response.body());
    }

    private void blockedRevision(HttpResponse<String> response) {
        assertEquals(409,response.statusCode(),response.body());
        assertTrue(response.body().contains("LYRICS_NOT_CONFIRMED"),response.body());
    }

    private String value(HttpResponse<String> response,String field) {
        assertEquals(200,response.statusCode(),response.body());
        return json.readTree(response.body()).path(field).asText();
    }

    private HttpResponse<String> post(String token,String path,Map<String,?> data) throws Exception {
        return send(token,"POST",path,data);
    }

    private HttpResponse<String> send(String token,String method,String path,Map<String,?> data) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path))
            .header("Cookie","QF_SESSION="+token+"; XSRF-TOKEN=finalization-fixture")
            .header("X-XSRF-TOKEN","finalization-fixture")
            .header("Content-Type","application/json")
            .method(method,HttpRequest.BodyPublishers.ofString(json.writeValueAsString(data))).build(),
            HttpResponse.BodyHandlers.ofString());
    }
}
