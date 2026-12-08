package com.qingfeng.music.server.operations;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.cover.application.CoverFileStore;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.server.web.RecommendationOssRedirect;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SongManagementTest {
    @TempDir Path temporary;
    JdbcTemplate db;TransactionTemplate tx;SongAudioJobs jobs;SongManagementCatalog catalog;
    MediaApi media;MediaFileStore files;CoverApi covers;PlaybackLyricsRepository timelines;
    final Clock clock=Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"),ZoneOffset.UTC);
    final OpsStaff.Profile admin=new OpsStaff.Profile("staff","管理员",true,true,false,false,true,true,false,false,true,false,false,false,false,false,false,false,true,true,true,true);
    final String fingerprint=SongManagementCatalog.fingerprint("fixed recording bytes");
    SongManagementCatalog.Resource resource;
    @BeforeEach void database() {
        var source=new DriverManagerDataSource("jdbc:h2:mem:songs_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(source);tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        for(String ddl:List.of(
            "CREATE TABLE ops_access_role(id VARCHAR(64) PRIMARY KEY)",
            "CREATE TABLE ops_access_role_permission(role_id VARCHAR(64),permission VARCHAR(64),PRIMARY KEY(role_id,permission))",
            "CREATE TABLE music_work(id VARCHAR(80) PRIMARY KEY,owner_id VARCHAR(36),title VARCHAR(100),created_at TIMESTAMP,deleted_at TIMESTAMP)",
            "CREATE TABLE artist_profile(creator_id VARCHAR(36),stage_name VARCHAR(100))",
            "CREATE TABLE artist_song_release(id VARCHAR(80),work_id VARCHAR(80),show_on_profile BOOLEAN)",
            "CREATE TABLE media_asset(id VARCHAR(80),work_id VARCHAR(80),duration_s DOUBLE)",
            "CREATE TABLE ops_uploaded_track(id VARCHAR(80),title VARCHAR(120),artist VARCHAR(120),lyrics TEXT,storage_key VARCHAR(180),uploaded_at TIMESTAMP,media_revision BIGINT,cover_key VARCHAR(180))",
            "CREATE TABLE distribution_order(id VARCHAR(80),creator_id VARCHAR(36),payload TEXT,created_at TIMESTAMP)",
            "CREATE TABLE lyric_revision(id VARCHAR(80),work_id VARCHAR(80),lyrics TEXT,created_at TIMESTAMP)",
            "CREATE TABLE work_cover(work_id VARCHAR(80),cover_id VARCHAR(80))"))db.execute(ddl);
        db.update("INSERT INTO ops_access_role VALUES ('administrator')");
        new ResourceDatabasePopulator(new ClassPathResource("db/operations/V1__editorial.sql"),
                new ClassPathResource("db/operations/V12__song_management.sql")).execute(source);
        jobs=new SongAudioJobs(db,tx,clock);media=mock(MediaApi.class);files=mock(MediaFileStore.class);covers=mock(CoverApi.class);timelines=mock(PlaybackLyricsRepository.class);
        catalog=new SongManagementCatalog(db,media,files,covers,mock(CoverFileStore.class),timelines,mock(RecommendationOssRedirect.class));
        resource=new SongManagementCatalog.Resource(SongManagementCatalog.Source.UPLOAD,"upload","upload",fingerprint,"歌曲", "oss:imports/v1/source.wav","audio/wav",100,null,"第一句\n第二句");
    }
    @Test void moduleGrantsOnlyExplicitAdministratorSongPermissions() {
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM ops_access_role_permission WHERE role_id='administrator'",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM ops_access_role_permission WHERE role_id<>'administrator'",Integer.class));
    }
    @Test void incompleteModulePreparationDoesNotAdvertiseDownloadsAsReady() {
        assertTrue(jobs.available());db.execute("DROP TABLE ops_song_audio_audit");assertFalse(jobs.available());
    }
    @Test void listIncludesUnpublishedWorksAndUploadsWithoutOpeningMedia() {
        db.update("INSERT INTO music_work VALUES ('private','user-1','未公开新歌',CURRENT_TIMESTAMP,NULL)");
        db.update("INSERT INTO artist_profile VALUES ('user-1','小雨')");
        db.update("INSERT INTO ops_uploaded_track(id,title,artist,lyrics,storage_key,uploaded_at,media_revision) VALUES ('upload','后台歌曲','','','secret.wav',CURRENT_TIMESTAMP,0)");
        assertEquals("private",catalog.list("user-1","","PRIVATE",null,null,0).items().get(0).id());
        assertEquals("private",catalog.list("小雨","WORK","",null,null,0).items().get(0).id());
        assertEquals("upload",catalog.list("后台歌曲","UPLOAD","",null,null,0).items().get(0).id());
        assertFalse(catalog.list("","SAMPLE","PUBLIC",null,null,0).items().isEmpty());
        verifyNoInteractions(media,files,covers);
    }
    @Test void searchIsLiteralAndFiltersBeforePagination() {
        for(int i=0;i<35;i++)db.update("INSERT INTO music_work VALUES (?,?,?,CURRENT_TIMESTAMP,NULL)","w"+i,"user",i==0?"100%完成":"普通歌"+i);
        assertTrue(catalog.list("","WORK","PRIVATE",null,null,0).hasMore());
        assertEquals(5,catalog.list("","WORK","PRIVATE",null,null,1).items().size());
        assertEquals(1,catalog.list("%","WORK","",null,null,0).items().size());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->catalog.list("","WRONG","",null,null,0));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->catalog.list("","","",null,null,-1));
    }
    @Test void detailWithoutRecordingsUsesTheMigratedPublicationTable() {
        db.update("INSERT INTO music_work VALUES ('empty','owner','只有草稿',CURRENT_TIMESTAMP,NULL)");
        var result=catalog.detail(SongManagementCatalog.Source.WORK,"empty");
        assertEquals("empty",result.song().id());
        assertTrue(result.recordings().isEmpty());assertTrue(result.distributions().isEmpty());assertTrue(result.usage().isEmpty());
        verify(media).list("owner","empty");verifyNoInteractions(files,covers);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name='ops_release'",Integer.class));
    }
    @Test void detailDistinguishesPublishedAndDraftReferencesWithoutSubstringMatches() {
        db.update("INSERT INTO ops_uploaded_track(id,title,artist,lyrics,storage_key,uploaded_at,media_revision) VALUES ('upload','上传歌曲','','歌词','oss:imports/v1/song.wav',CURRENT_TIMESTAMP,0)");
        var included="{\"enabled\":true,\"items\":[{\"source\":\"UPLOADED\",\"id\":\"upload\",\"version\":0}]}";
        db.update("UPDATE ops_placement SET published_version=2,draft_payload=? WHERE placement_key='discover.featured'",included);
        db.update("INSERT INTO ops_placement_release(placement_key,version,published_by,published_at,payload,request_id,expected_revision,expected_version) VALUES ('discover.featured',2,'staff',CURRENT_TIMESTAMP,?, ?,0,0)",included,UUID.randomUUID().toString());
        db.update("UPDATE ops_placement SET draft_payload=? WHERE placement_key='discover.carousel'",included);
        db.update("UPDATE ops_placement SET draft_payload=? WHERE placement_key='home.trending.mandopop'",included.replace("\"upload\"","\"upload-other\""));
        var result=catalog.detail(SongManagementCatalog.Source.UPLOAD,"upload");
        assertEquals(1,result.recordings().size());assertTrue(result.recordings().get(0).nativeWav());
        assertEquals(List.of(new SongManagementCatalog.Usage("discover.carousel",true,false),new SongManagementCatalog.Usage("discover.featured",true,true)),result.usage().stream().sorted(Comparator.comparing(SongManagementCatalog.Usage::placement)).toList());
        verifyNoInteractions(media,files,covers);
    }
    @Test void uploadsKeepNativeWavAndAudioFingerprintChangesWhenReplaced() {
        db.update("INSERT INTO ops_uploaded_track(id,title,artist,lyrics,storage_key,uploaded_at,media_revision) VALUES ('upload','上传','','歌词','oss:imports/v1/a.wav',CURRENT_TIMESTAMP,1)");
        var original=catalog.resource(SongManagementCatalog.Source.UPLOAD,"upload","upload");
        assertEquals("audio/wav",original.contentType());
        db.update("UPDATE ops_uploaded_track SET media_revision=2 WHERE id='upload'");
        assertEquals(original.fingerprint(),catalog.resource(SongManagementCatalog.Source.UPLOAD,"upload","upload").fingerprint());
        db.update("UPDATE ops_uploaded_track SET storage_key='oss:imports/v1/b.mp3',media_revision=2 WHERE id='upload'");
        assertNotEquals(original.fingerprint(),catalog.resource(SongManagementCatalog.Source.UPLOAD,"upload","upload").fingerprint());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->catalog.resource(SongManagementCatalog.Source.UPLOAD,"upload","another"));
    }
    @Test void simultaneousApiRequestsCreateOneTaskAndOneCostIntent()throws Exception {
        var otherNode=new SongAudioJobs(db,tx,clock);var pool=Executors.newFixedThreadPool(8);
        try {
            var results=pool.invokeAll(java.util.stream.IntStream.range(0,16).mapToObj(i->(Callable<SongAudioJobs.Job>)()->(i%2==0?jobs:otherNode).request(resource,SongAudioJobs.Kind.WAV,"ffmpeg",admin)).toList());
            var ids=new HashSet<String>();for(var future:results)ids.add(future.get().id());
            assertEquals(1,ids.size());assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM ops_song_audio_job",Integer.class));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM ops_song_audio_audit",Integer.class));
        } finally {pool.shutdownNow();}
    }
    @Test void twoWorkersCannotClaimOneRecordingAndStaleWorkerCannotPublish()throws Exception {
        jobs.request(resource,SongAudioJobs.Kind.SEPARATE,"demucs",admin);
        var other=new SongAudioJobs(db,tx,clock);var pool=Executors.newFixedThreadPool(2);
        try {
            var claims=pool.invokeAll(List.<Callable<SongAudioJobs.Claim>>of(jobs::claim,other::claim));var nonNull=new ArrayList<SongAudioJobs.Claim>();
            for(var claim:claims)if(claim.get()!=null)nonNull.add((SongAudioJobs.Claim)claim.get());
            assertEquals(1,nonNull.size());var claim=nonNull.get(0);
            db.update("UPDATE ops_song_audio_job SET lease_token='new-owner' WHERE id=?",claim.job().id());
            assertFalse(jobs.finish(claim,new SongAudioJobs.Output("x","audio/wav",50,null,null,0,null,"READY",null)));
        }finally{pool.shutdownNow();}
    }
    @Test void expiredUnknownProviderRequestsNeverGetAutomaticallyResubmitted() {
        var job=jobs.request(resource,SongAudioJobs.Kind.TIMELINE,"asr",admin);var claim=jobs.claim();assertNotNull(claim);
        db.update("UPDATE ops_song_audio_job SET lease_until=? WHERE id=?",Timestamp.from(clock.instant().minusSeconds(1)),job.id());
        assertNull(jobs.claim());assertEquals("UNKNOWN",jobs.list(resource.source(),resource.song()).get(0).state());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->jobs.retry(resource,job.id(),admin));
    }
    @Test void rejectedDownloadDoesNotExposeAnotherSongOrAnOlderRecording() {
        var job=jobs.request(resource,SongAudioJobs.Kind.WAV,"ffmpeg",admin);
        var different=new SongManagementCatalog.Resource(resource.source(),"another",resource.recording(),fingerprint,"",null,"",0,null,"");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->jobs.checked(different,job.id()));
        var replaced=new SongManagementCatalog.Resource(resource.source(),resource.song(),resource.recording(),SongManagementCatalog.fingerprint("replaced"),"",null,"",0,null,"");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->jobs.checked(replaced,job.id()));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->jobs.download(resource,job.id(),false));
    }
    @Test void timestampsRequireReviewAndNeverOverwriteNativeTimeline() {
        var job=jobs.request(resource,SongAudioJobs.Kind.TIMELINE,"asr",admin);var claim=jobs.claim();
        assertTrue(jobs.finish(claim,new SongAudioJobs.Output(null,null,0,null,null,0,"[{\"text\":\"歌词\",\"start\":12.35,\"end\":14.5}]","REVIEW",null)));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->jobs.timeline(resource,job.id(),true));
        assertEquals("READY",jobs.approve(resource,job.id(),admin).state());
        assertTrue(jobs.timeline(resource,job.id(),true).contains("12.35"));
        assertEquals("[00:12.350] 歌词\r\n",new String(SongManagementController.timedText(List.of(new PlaybackLyrics.Line("歌词",12.35,14.5))),java.nio.charset.StandardCharsets.UTF_8));
        verifyNoInteractions(timelines);
    }
    @Test void failedTaskRetryIsExplicitAndRetainsReceipt() {
        var job=jobs.request(resource,SongAudioJobs.Kind.MP3,"ffmpeg",admin);var claim=jobs.claim();jobs.fail(claim,"ENCODER_FAILED",false);
        assertEquals(job.id(),jobs.retry(resource,job.id(),admin).id());assertEquals("QUEUED",jobs.list(resource.source(),resource.song()).get(0).state());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->jobs.retry(resource,job.id(),admin));
    }
    @Test void timelineTaskFreezesTheAuthoredTranscriptBeforeAnyLaterMetadataEdit() {
        var job=jobs.request(resource,SongAudioJobs.Kind.TIMELINE,"asr",admin);
        var edited=new SongManagementCatalog.Resource(resource.source(),resource.song(),resource.recording(),fingerprint,resource.title(),resource.key(),resource.contentType(),resource.bytes(),null,"后来改过的歌词");
        assertEquals(job.id(),jobs.request(edited,SongAudioJobs.Kind.TIMELINE,"asr",admin).id());
        assertEquals("第一句\n第二句",jobs.claim().lyrics());
    }
    @Test void knownProviderReceiptCanBeReconciledWithoutCreatingAnotherRequest() {
        var job=jobs.request(resource,SongAudioJobs.Kind.TIMELINE,"asr",admin);var claim=jobs.claim();
        jobs.accepted(claim,"provider-receipt");jobs.fail(claim,"CONNECTION_LOST",true);
        assertEquals("WAITING",jobs.reconcile(resource,job.id(),admin).state());
        var next=jobs.claim();assertEquals("provider-receipt",next.providerTask());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM ops_song_audio_job",Integer.class));
    }
    @Test void importedAudioSizeUsesMetadataAndRangeKeepsTheCorrectRecording()throws Exception {
        var staff=mock(OpsStaff.class);when(staff.require(any())).thenReturn(admin);
        var projection=mock(SongManagementCatalog.class);when(projection.resource(resource.source(),resource.song(),resource.recording())).thenReturn(resource);
        byte[] wav=wav();when(projection.open(resource)).thenReturn(new MediaApi.Content(wav.length,"audio/wav","source.wav",()->new ByteArrayInputStream(wav)));
        MockMvc http=MockMvcBuilders.standaloneSetup(new SongManagementController(staff,projection,jobs,mock(SongAudioProcessor.class),files)).build();
        var auth=UsernamePasswordAuthenticationToken.authenticated("staff","",List.of());
        String path="/api/admin/songs/UPLOAD/upload/recordings/upload/audio?download=true&fingerprint="+fingerprint;
        http.perform(get(path).principal(auth).header("Range","bytes=0-43")).andExpect(status().isPartialContent())
            .andExpect(header().string("Content-Type","audio/wav")).andExpect(header().string("Content-Length","44"))
            .andExpect(content().bytes(Arrays.copyOf(wav,44)));
        http.perform(get(path.replace(fingerprint,"b".repeat(64))).principal(auth)).andExpect(status().isConflict());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM ops_song_audio_audit WHERE action='DOWNLOAD_ORIGINAL'",Integer.class));
    }
    @Test @EnabledIfSystemProperty(named="test.ffmpeg",matches=".+")
    void processorRegistersVerifiedOutputAndDeletesItWhenLeaseWasLost()throws Exception {
        var projection=mock(SongManagementCatalog.class);when(projection.resource(resource.source(),resource.song(),resource.recording())).thenReturn(resource);
        byte[] wav=wav();when(projection.open(resource)).thenReturn(new MediaApi.Content(wav.length,"audio/wav","source.wav",()->new ByteArrayInputStream(wav)));
        when(files.ossAvailable()).thenReturn(true);when(files.confirmsFreshUpload(any())).thenReturn(true);
        when(files.saveImportedToOss(any(),anyLong())).thenAnswer(invocation->{byte[] bytes=((InputStream)invocation.getArgument(0)).readAllBytes();assertTrue(bytes.length>44);return new MediaFileStore.Saved("oss:imports/v1/output.mp3",bytes.length,"audio/mpeg","digest");});
        var worker=new SongAudioProcessor(projection,files,jobs,mock(AudioTranscriptionProvider.class),temporary,System.getProperty("test.ffmpeg"),"ffprobe","",true,false);
        var requested=jobs.request(resource,SongAudioJobs.Kind.MP3,worker.processor(SongAudioJobs.Kind.MP3),admin);
        assertTrue(worker.processOnce());var result=jobs.list(resource.source(),resource.song()).get(0);assertEquals("READY",result.state());
        assertEquals("oss:imports/v1/output.mp3",jobs.download(resource,requested.id(),false).key());
        verify(files,never()).discard(any());
        assertEquals(0,Files.list(temporary).count());
    }
    @Test void changedSourceNeverStartsEncoderOrReadsReplacementBytes()throws Exception {
        var projection=mock(SongManagementCatalog.class);
        when(projection.resource(resource.source(),resource.song(),resource.recording())).thenReturn(new SongManagementCatalog.Resource(resource.source(),resource.song(),resource.recording(),"changed","",null,"audio/wav",1,null,""));
        when(files.ossAvailable()).thenReturn(true);
        var worker=new SongAudioProcessor(projection,files,jobs,mock(AudioTranscriptionProvider.class),temporary,"ffmpeg","ffprobe","",true,false);
        jobs.request(resource,SongAudioJobs.Kind.WAV,worker.processor(SongAudioJobs.Kind.WAV),admin);
        assertTrue(worker.processOnce());assertEquals("SOURCE_CHANGED",jobs.list(resource.source(),resource.song()).get(0).error());
        verify(projection,never()).open(any());
    }
    @Test void readonlyStaffCannotReadPrivateCatalogDownloadOrProcess()throws Exception {
        var staff=mock(OpsStaff.class);when(staff.require(any())).thenReturn(new OpsStaff.Profile("viewer","运营",true,true,false,false));
        var processor=mock(SongAudioProcessor.class);var catalog=mock(SongManagementCatalog.class);
        MockMvc http=MockMvcBuilders.standaloneSetup(new SongManagementController(staff,catalog,jobs,processor,files)).build();
        var auth=UsernamePasswordAuthenticationToken.authenticated("staff","",List.of());
        http.perform(get("/api/admin/songs").principal(auth)).andExpect(status().isForbidden());
        http.perform(get("/api/admin/songs/UPLOAD/upload/recordings/upload/audio?download=true&fingerprint="+fingerprint).principal(auth)).andExpect(status().isForbidden());
        http.perform(post("/api/admin/songs/UPLOAD/upload/recordings/upload/tasks").principal(auth).contentType("application/json").content("{\"kind\":\"WAV\",\"fingerprint\":\""+fingerprint+"\"}")).andExpect(status().isForbidden());
        verifyNoInteractions(catalog,files,processor);
    }
    @Test void explicitViewPermissionDoesNotGrantExportOrProcessing()throws Exception {
        var actor=mock(OpsStaff.Profile.class);when(actor.canViewSongs()).thenReturn(true);
        var staff=mock(OpsStaff.class);when(staff.require(any())).thenReturn(actor);
        var projection=mock(SongManagementCatalog.class);when(projection.list("","","",null,null,0)).thenReturn(new SongManagementCatalog.Page(List.of(),false));
        MockMvc http=MockMvcBuilders.standaloneSetup(new SongManagementController(staff,projection,jobs,mock(SongAudioProcessor.class),files)).build();
        http.perform(get("/api/admin/songs")).andExpect(status().isOk());
        http.perform(get("/api/admin/songs/UPLOAD/upload/recordings/upload/audio?download=true&fingerprint="+fingerprint)).andExpect(status().isForbidden());
        http.perform(post("/api/admin/songs/UPLOAD/upload/recordings/upload/tasks").contentType("application/json").content("{\"kind\":\"WAV\",\"fingerprint\":\""+fingerprint+"\"}")).andExpect(status().isForbidden());
        verify(projection,never()).resource(any(),any(),any());
    }
    @Test void actualStaffLookupMapsNewPermissionsIndependentlyOfLegacyEditingFlags() {
        db.execute("CREATE TABLE ops_access_employee(staff_id VARCHAR(36),revision BIGINT)");
        db.execute("CREATE TABLE ops_access_employee_role(staff_id VARCHAR(36),role_id VARCHAR(64))");
        db.execute("CREATE TABLE ops_access_employee_permission(staff_id VARCHAR(36),permission VARCHAR(64))");
        db.execute("CREATE TABLE ops_access_state(id INT,initialized BOOLEAN)");db.update("INSERT INTO ops_access_state VALUES (1,TRUE)");
        db.update("INSERT INTO ops_staff VALUES ('reader',?,'只读员工',TRUE,TRUE,TRUE,FALSE,FALSE)",OpsStaff.identityKey(LocalOperationsLogin.ISSUER,LocalOperationsLogin.USERNAME));
        db.update("INSERT INTO ops_access_employee VALUES ('reader',0)");db.update("INSERT INTO ops_access_employee_permission VALUES ('reader','SONGS_VIEW')");
        var rbac=new OpsRbac(db,tx,new tools.jackson.databind.ObjectMapper(),"",null);var staff=new OpsStaff(db,rbac,null);
        var user=new LocalOperationsLogin.StaffUser("test-encoded-password");
        var profile=staff.require(UsernamePasswordAuthenticationToken.authenticated(user,"",user.getAuthorities()));
        assertTrue(profile.canViewSongs());assertFalse(profile.canDownloadSongs());assertFalse(profile.canProcessSongs());assertFalse(profile.canEditSongs());
    }
    @Test void boundedCopyRejectsEmptyAndOversizedFiles()throws Exception {
        assertThrows(IOException.class,()->SongAudioProcessor.copy(new ByteArrayInputStream(new byte[0]),new ByteArrayOutputStream(),100));
        assertThrows(IOException.class,()->SongAudioProcessor.copy(new ByteArrayInputStream(new byte[101]),new ByteArrayOutputStream(),100));
    }
    @Test void storageRoutingPreservesUploadVerificationReceiptAndReadsMetadataOnly()throws Exception {
        var local=mock(MediaFileStore.class);var cloud=mock(MediaFileStore.class);
        var saved=new MediaFileStore.Saved("imports/v1/file.wav",88244,"audio/wav","sha",1234L);
        when(cloud.saveToOss(any(),anyLong())).thenReturn(saved);when(cloud.size("imports/v1/file.wav")).thenReturn(88244L);
        var routing=new com.qingfeng.music.infrastructure.storage.RoutingMediaFileStore(local,cloud,true);
        var result=routing.saveToOss(new ByteArrayInputStream(wav()),128L*1024*1024);
        assertEquals(1234L,result.uploadCrc64());assertEquals("oss:imports/v1/file.wav",result.key());
        assertEquals(88244L,routing.size(result.key()));verify(cloud,never()).open(any());verifyNoInteractions(local);
    }
    @Test void deletedWorkKeepsAdministrativeMetadataAndCannotOpenAnAudioVersion()throws Exception {
        db.update("INSERT INTO music_work VALUES ('deleted','user-1','旧歌',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        assertEquals("DELETED",catalog.list("旧歌","WORK","DELETED",null,null,0).items().get(0).status());
        assertTrue(catalog.detail(SongManagementCatalog.Source.WORK,"deleted").recordings().isEmpty());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->catalog.resource(SongManagementCatalog.Source.WORK,"deleted","asset"));
        assertTrue(catalog.cover(SongManagementCatalog.Source.WORK,"deleted").size()>0);verifyNoInteractions(media,covers);
    }
    @Test @EnabledIfSystemProperty(named="test.ffmpeg",matches=".+")
    void realEncoderProducesWavAndMp3FilesInsteadOfJson()throws Exception {
        byte[] wav=wav();Path input=temporary.resolve("录音 source.wav");Files.write(input,wav);
        var processor=new SongAudioProcessor(catalog,files,jobs,mock(AudioTranscriptionProvider.class),temporary,System.getProperty("test.ffmpeg"),"ffprobe","",true,false);
        Path mp3=temporary.resolve("output.mp3"),output=temporary.resolve("output.wav");
        processor.encode(input,mp3,"mp3",temporary);processor.encode(input,output,"wav",temporary);
        assertTrue(Files.size(mp3)>100);assertTrue(Files.size(output)>44);
        assertEquals("RIFF",new String(Files.readAllBytes(output),0,4,java.nio.charset.StandardCharsets.US_ASCII));
        assertEquals("WAVE",new String(Files.readAllBytes(output),8,4,java.nio.charset.StandardCharsets.US_ASCII));
        assertFalse(new String(Files.readAllBytes(mp3),0,Math.min(50,(int)Files.size(mp3)),java.nio.charset.StandardCharsets.ISO_8859_1).contains("{\""));
    }
    @Test @EnabledIfSystemProperty(named="test.demucs",matches=".+")
    void realDemucsSeparatesAndRegistersTwoIndependentWavFiles()throws Exception {
        var projection=mock(SongManagementCatalog.class);when(projection.resource(resource.source(),resource.song(),resource.recording())).thenReturn(resource);
        byte[] original=wav();when(projection.open(resource)).thenReturn(new MediaApi.Content(original.length,"audio/wav","source.wav",()->new ByteArrayInputStream(original)));
        when(files.ossAvailable()).thenReturn(true);when(files.confirmsFreshUpload(any())).thenReturn(true);
        var results=new ArrayList<byte[]>();
        when(files.saveImportedToOss(any(),anyLong())).thenAnswer(invocation->{byte[] data=((InputStream)invocation.getArgument(0)).readAllBytes();assertEquals("RIFF",new String(data,0,4));results.add(data);return new MediaFileStore.Saved("oss:imports/v1/separation-"+results.size()+".wav",data.length,"audio/wav","sha");});
        var worker=new SongAudioProcessor(projection,files,jobs,mock(AudioTranscriptionProvider.class),Path.of(System.getProperty("test.separation.staging",temporary.toString())),System.getProperty("test.ffmpeg","ffmpeg"),System.getProperty("test.ffprobe","ffprobe"),System.getProperty("test.demucs"),true,true);
        var job=jobs.request(resource,SongAudioJobs.Kind.SEPARATE,worker.processor(SongAudioJobs.Kind.SEPARATE),admin);
        assertTrue(worker.processOnce());var row=jobs.list(resource.source(),resource.song()).get(0);assertEquals("READY",row.state(),row.error());
        assertEquals(2,results.size());assertNotEquals(jobs.download(resource,job.id(),false).key(),jobs.download(resource,job.id(),true).key());
        assertFalse(Arrays.equals(results.get(0),results.get(1)));verify(projection,times(1)).open(resource);
    }
    static byte[] wav(){int samples=22050*2;var data=ByteBuffer.allocate(44+samples*2).order(ByteOrder.LITTLE_ENDIAN);data.put("RIFF".getBytes()).putInt(36+samples*2).put("WAVEfmt ".getBytes()).putInt(16).putShort((short)1).putShort((short)1).putInt(22050).putInt(44100).putShort((short)2).putShort((short)16).put("data".getBytes()).putInt(samples*2);for(int i=0;i<samples;i++)data.putShort((short)(Math.sin(i*2*Math.PI*440/22050)*12000));return data.array();}
}
