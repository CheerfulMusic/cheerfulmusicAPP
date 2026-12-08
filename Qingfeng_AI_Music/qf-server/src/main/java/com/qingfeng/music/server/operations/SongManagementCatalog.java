package com.qingfeng.music.server.operations;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.cover.application.CoverFileStore;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.lyrics.playback.*;
import com.qingfeng.music.server.web.RecommendationOssRedirect;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Administrative projection only. Never invokes the creator's paid download/unlock path. */
final class SongManagementCatalog {
    enum Source { WORK, UPLOAD, SAMPLE }
    record Song(Source source,String id,String title,String artist,String ownerId,String status,
                long recordings,Instant createdAt,String cover,Double duration,String ownerEmail,boolean awaitingTitle,String selectedRecordingId) {}
    record Page(List<Song> items,boolean hasMore) {}
    record Recording(String id,String title,Integer version,String origin,String contentType,long bytes,
                     Double duration,Instant createdAt,String fingerprint,String audio,boolean nativeWav) {}
    record Detail(Song song,List<Recording> recordings,List<Map<String,Object>> distributions,List<Usage> usage) {}
    record Usage(String placement,boolean draft,boolean published) {}
    record Lyrics(String status,String text,List<PlaybackLyrics.Line> lines,String textSource) {}
    record Resource(Source source,String song,String recording,String fingerprint,String title,
                    String key,String contentType,long bytes,String owner,String lyrics) {}
    private final JdbcTemplate db;
    private final MediaApi media;
    private final MediaFileStore files;
    private final CoverApi covers;
    private final CoverFileStore coverFiles;
    private final PlaybackLyricsRepository timelines;
    private final RecommendationOssRedirect samples;
    private final boolean mysql;
    SongManagementCatalog(JdbcTemplate db,MediaApi media,MediaFileStore files,CoverApi covers,
                          CoverFileStore coverFiles,PlaybackLyricsRepository timelines,RecommendationOssRedirect samples) {
        this.db=db;this.media=media;this.files=files;this.covers=covers;this.coverFiles=coverFiles;this.timelines=timelines;this.samples=samples;
        try(var connection=Objects.requireNonNull(db.getDataSource()).getConnection()) {
            mysql="MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
        } catch(java.sql.SQLException error) {throw new IllegalStateException("Cannot identify song catalog database",error);}
    }
    private String textProjection(String expression) {
        return mysql?"CONVERT("+expression+" USING utf8mb4) COLLATE utf8mb4_unicode_ci":expression;
    }
    static String base(Source source,String id){return "/api/admin/songs/"+source+"/"+id;}
    private static String title(String text){return text==null||text.isBlank()?"未命名歌曲":text;}
    static String fingerprint(String value) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static String audioWhere(String alias) {
        return alias + ".content_type LIKE 'audio/%' AND " + alias + ".byte_size>0 AND NULLIF(TRIM(" + alias + ".storage_key),'') IS NOT NULL"
                + " AND NOT EXISTS(SELECT 1 FROM media_asset_annotation hidden WHERE hidden.asset_id=" + alias + ".id AND hidden.deleted_at IS NOT NULL)"
                + " AND (NOT EXISTS(SELECT 1 FROM section_edit e WHERE e.task_id=" + alias + ".generation_task_id)"
                + " OR EXISTS(SELECT 1 FROM generation_task finished WHERE finished.id=" + alias + ".generation_task_id AND finished.status='SUCCEEDED'))";
    }
    private static String identityValue(String column) {
        return "COALESCE((SELECT NULLIF(TRIM(o."+column+"),'') FROM creator_oidc_identity o WHERE o.creator_id=w.owner_id LIMIT 1),"
                + "(SELECT NULLIF(TRIM(o."+column+"),'') FROM creator_authing_identity o WHERE o.creator_id=w.owner_id LIMIT 1),"
                + "(SELECT NULLIF(TRIM(o."+column+"),'') FROM creator_google_identity o WHERE o.creator_id=w.owner_id LIMIT 1))";
    }
    private static final String RECORDING_TITLE = """
        COALESCE(NULLIF(TRIM(a.finalized_title),''),
          CASE WHEN a.origin='GENERATED' AND TRIM(w.title) NOT IN ('智能创作','照片创作','照片生成','照片写歌') THEN NULLIF(TRIM(w.title),'') END,
          NULLIF(TRIM(g.title),''),
          CASE WHEN TRIM(w.title) IN ('照片创作','照片生成','照片写歌') THEN
            (SELECT NULLIF(TRIM(l.title),'') FROM lyric_revision l WHERE l.work_id=w.id AND l.work_version=w.version ORDER BY l.created_at DESC,l.id DESC LIMIT 1) END,
          NULLIF(TRIM(w.title),''),
          (SELECT NULLIF(TRIM(l.title),'') FROM lyric_revision l WHERE l.work_id=w.id ORDER BY l.created_at DESC,l.id DESC LIMIT 1))
        """;
    private String workProjection() {
        return "SELECT " + textProjection("'WORK'") + " source," + textProjection("w.id") + " id,"
                + textProjection(RECORDING_TITLE) + " title,"
                + textProjection("COALESCE(NULLIF(TRIM(p.stage_name),''),"+identityValue("display_name")+",'')") + " artist,"
                + textProjection("w.owner_id") + " owner_id,"
                + textProjection("CASE WHEN w.deleted_at IS NOT NULL THEN 'DELETED' WHEN EXISTS(SELECT 1 FROM artist_song_release r WHERE r.work_id=w.id AND r.show_on_profile=TRUE) THEN 'PUBLIC' ELSE 'PRIVATE' END") + " song_status,"
                + "(SELECT COUNT(*) FROM media_asset m WHERE m.work_id=w.id AND "+audioWhere("m")+") recordings,w.created_at,"
                + "(SELECT MAX(m.duration_s) FROM media_asset m WHERE m.work_id=w.id AND "+audioWhere("m")+") duration_s,"
                + textProjection(identityValue("email")) + " owner_email,"
                + "CASE WHEN a.origin='GENERATED' AND a.finalization_required=TRUE AND NULLIF(TRIM(a.finalized_title),'') IS NULL THEN TRUE ELSE FALSE END awaiting_title,"
                + textProjection("a.id") + " selected_recording_id," + textProjection("w.title") + " raw_title "
                + "FROM music_work w LEFT JOIN artist_profile p ON p.creator_id=w.owner_id "
                + "LEFT JOIN media_asset a ON a.work_id=w.id AND a.id=COALESCE("
                + "(SELECT m.id FROM work_audio_selection selection JOIN media_asset m ON m.id=selection.asset_id AND m.work_id=selection.work_id WHERE selection.work_id=w.id AND "+audioWhere("m")+" LIMIT 1),"
                + "(SELECT m.id FROM media_asset m WHERE m.work_id=w.id AND "+audioWhere("m")+" AND NOT EXISTS(SELECT 1 FROM section_edit e WHERE e.task_id=m.generation_task_id) ORDER BY m.created_at DESC,m.id DESC LIMIT 1),"
                + "(SELECT m.id FROM media_asset m WHERE m.work_id=w.id AND "+audioWhere("m")+" ORDER BY m.created_at DESC,m.id DESC LIMIT 1)) "
                + "LEFT JOIN generation_task g ON g.id=a.generation_task_id AND g.work_id=w.id";
    }
    private Song songRow(java.sql.ResultSet r,int row) throws java.sql.SQLException {
        var source=Source.valueOf(r.getString("source"));var id=r.getString("id");
        return new Song(source,id,title(r.getString("title")),r.getString("artist"),r.getString("owner_id"),r.getString("song_status"),
                r.getLong("recordings"),r.getTimestamp("created_at").toInstant(),base(source,id)+"/cover",r.getObject("duration_s",Double.class),
                r.getString("owner_email"),r.getBoolean("awaiting_title"),r.getString("selected_recording_id"));
    }
    private static String pattern(String input) {
        return "%"+input.strip().toLowerCase(Locale.ROOT).replace("!","!!").replace("%","!%").replace("_","!_")+"%";
    }
    private static String ownerSearch() {
        return "(LOWER(songs.owner_id) LIKE ? ESCAPE '!' OR LOWER(songs.artist) LIKE ? ESCAPE '!' OR LOWER(songs.owner_email) LIKE ? ESCAPE '!'"
                + " OR EXISTS(SELECT 1 FROM creator_oidc_identity u WHERE u.creator_id=songs.owner_id AND (LOWER(u.display_name) LIKE ? ESCAPE '!' OR LOWER(u.email) LIKE ? ESCAPE '!'))"
                + " OR EXISTS(SELECT 1 FROM creator_authing_identity u WHERE u.creator_id=songs.owner_id AND (LOWER(u.display_name) LIKE ? ESCAPE '!' OR LOWER(u.email) LIKE ? ESCAPE '!'))"
                + " OR EXISTS(SELECT 1 FROM creator_google_identity u WHERE u.creator_id=songs.owner_id AND (LOWER(u.display_name) LIKE ? ESCAPE '!' OR LOWER(u.email) LIKE ? ESCAPE '!')))";
    }
    private static void patterns(List<Object> args,String pattern,int count) { for(int i=0;i<count;i++)args.add(pattern); }
    Page list(String query,String source,String status,Instant after,Instant before,int page) {
        return list(query,"",source,status,after,before,page);
    }
    Page list(String query,String user,String source,String status,Instant after,Instant before,int page) {
        if(query==null||query.length()>320||user==null||user.length()>320||page<0||page>10000)throw bad("搜索词或页码无效");
        if(!source.isBlank()&&!Set.of("WORK","UPLOAD","SAMPLE").contains(source))throw bad("歌曲来源无效");
        if(!status.isBlank()&&!Set.of("PUBLIC","PRIVATE","DELETED").contains(status))throw bad("歌曲状态无效");
        if(after!=null&&before!=null&&!after.isBefore(before))throw bad("结束日期须晚于起始日期");
        var args=new ArrayList<Object>();
        var union=new StringBuilder(workProjection());
        union.append(" UNION ALL SELECT 'UPLOAD',u.id,u.title,u.artist,NULL,'PRIVATE',1,u.uploaded_at,NULL,NULL,FALSE,u.id,u.title FROM ops_uploaded_track u");
        for(var sample:OperationsCatalog.metricSamples()) {
            union.append(" UNION ALL SELECT 'SAMPLE',?,?,?,NULL,'PUBLIC',1,?,NULL,NULL,FALSE,NULL,?");
            Collections.addAll(args,sample.ref().id(),sample.title(),sample.artist(),Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")),sample.title());
        }
        var sql=new StringBuilder("SELECT * FROM ("+union+") songs WHERE ");
        sql.append(status.equals("DELETED")?"song_status='DELETED'":"song_status<>'DELETED' AND recordings>0");
        if(!query.isBlank()) {
            var q=pattern(query);
            sql.append(" AND (LOWER(songs.title) LIKE ? ESCAPE '!' OR LOWER(songs.raw_title) LIKE ? ESCAPE '!' OR LOWER(songs.id) LIKE ? ESCAPE '!' OR "+ownerSearch()
                + " OR (songs.source='WORK' AND (EXISTS(SELECT 1 FROM media_asset m LEFT JOIN generation_task g ON g.id=m.generation_task_id AND g.work_id=m.work_id LEFT JOIN lyric_revision l ON l.id=g.revision_id AND l.work_id=m.work_id"
                + " WHERE m.work_id=songs.id AND "+audioWhere("m")+" AND (LOWER(m.finalized_title) LIKE ? ESCAPE '!' OR LOWER(g.title) LIKE ? ESCAPE '!' OR LOWER(l.title) LIKE ? ESCAPE '!' OR LOWER(m.id) LIKE ? ESCAPE '!'))"
                + " OR EXISTS(SELECT 1 FROM artist_song_release r WHERE r.work_id=songs.id AND (LOWER(r.id) LIKE ? ESCAPE '!' OR LOWER(r.title) LIKE ? ESCAPE '!')))))");
            patterns(args,q,18);
        }
        if(!user.isBlank()) {sql.append(" AND songs.source='WORK' AND "+ownerSearch());patterns(args,pattern(user),9);}
        if(!source.isBlank()){sql.append(" AND source=?");args.add(source);}
        if(!status.isBlank()){sql.append(" AND song_status=?");args.add(status);}
        if(after!=null){sql.append(" AND created_at>=?");args.add(Timestamp.from(after));}
        if(before!=null){sql.append(" AND created_at<?");args.add(Timestamp.from(before));}
        sql.append(" ORDER BY created_at DESC,source,id LIMIT ? OFFSET ?");args.add(31);args.add(page*30);
        var rows=db.query(sql.toString(),this::songRow,args.toArray());
        return new Page(rows.stream().limit(30).toList(),rows.size()>30);
    }
    Song song(Source source,String id) {
        validateId(id);
        if(source==Source.SAMPLE) {
            var t=sample(id);
            return new Song(source,id,t.title(),t.artist(),null,"PUBLIC",1,null,base(source,id)+"/cover",null,null,false,id);
        }
        if(source==Source.UPLOAD)return db.query("SELECT title,artist,uploaded_at FROM ops_uploaded_track WHERE id=?",(r,n)->new Song(source,id,title(r.getString(1)),r.getString(2),null,"PRIVATE",1,r.getTimestamp(3).toInstant(),base(source,id)+"/cover",null,null,false,id),id).stream().findFirst().orElseThrow(SongManagementCatalog::missing);
        return db.query(workProjection()+" WHERE w.id=?",this::songRow,id).stream().findFirst().orElseThrow(SongManagementCatalog::missing);
    }
    Detail detail(Source source,String id) {
        var song=song(source,id);
        var recordings=new ArrayList<Recording>();
        if(source==Source.WORK) {
            if(!song.status().equals("DELETED")) {
                var visible=new HashSet<>(db.queryForList("SELECT m.id FROM media_asset m WHERE m.work_id=? AND "+audioWhere("m"),String.class,id));
                var assets=new ArrayList<>(media.list(song.ownerId(),id));
                assets.sort(Comparator.comparing(asset -> !asset.id().equals(song.selectedRecordingId())));
                for(var asset:assets) {
                    if(!visible.contains(asset.id()))continue;
                    var resource=resource(source,id,asset.id());
                    var duration=db.queryForList("SELECT duration_s FROM media_asset WHERE id=?",Double.class,asset.id()).stream().filter(Objects::nonNull).findFirst().orElse(null);
                    recordings.add(recording(resource,asset.versionNumber(),asset.origin(),duration,asset.createdAt()));
                }
            }
        } else recordings.add(recording(resource(source,id,id),null,source.name(),null,song.createdAt()));
        var distribution=new ArrayList<Map<String,Object>>();
        if(source==Source.WORK)for(var row:db.queryForList("SELECT id,payload FROM distribution_order WHERE creator_id=? ORDER BY created_at DESC LIMIT 200",song.ownerId())) {
            var order=new tools.jackson.databind.ObjectMapper().readTree(row.get("payload").toString());
            if(id.equals(order.path("recording").path("workId").asString()))distribution.add(Map.of("id",row.get("id"),"status",order.path("reviewStatus").asString("DRAFT")));
        }
        return new Detail(song,recordings,distribution,usage(source,id));
    }
    private Recording recording(Resource r,Integer version,String origin,Double duration,Instant at) {
        return new Recording(r.recording(),r.title(),version,origin,r.contentType(),r.bytes(),duration,at,r.fingerprint(),base(r.source(),r.song())+"/recordings/"+r.recording()+"/audio",r.contentType().equals("audio/wav")||r.contentType().equals("audio/x-wav"));
    }
    private List<Usage> usage(Source source,String id) {
        // Deserialize references; substring matching song IDs would expose false usage matches.
        var mapper=new tools.jackson.databind.ObjectMapper();var result=new ArrayList<Usage>();
        for(var row:db.queryForList("SELECT p.placement_key,p.draft_payload,r.payload FROM ops_placement p LEFT JOIN ops_placement_release r ON r.placement_key=p.placement_key AND r.version=p.published_version")) {
            var expected=source==Source.WORK?"PUBLIC_RELEASE":source==Source.UPLOAD?"UPLOADED":"SAMPLE";
            boolean draft=contains(mapper,Objects.toString(row.get("draft_payload"),""),expected,id);
            boolean published=contains(mapper,Objects.toString(row.get("payload"),""),expected,id);
            if(draft||published)result.add(new Usage(row.get("placement_key").toString(),draft,published));
        }
        return result;
    }
    private boolean contains(tools.jackson.databind.ObjectMapper mapper,String payload,String expected,String id) {
        if(payload.isBlank())return false;
        var json=mapper.readTree(payload);
        var ids=new HashSet<String>();ids.add(id);
        if(expected.equals("PUBLIC_RELEASE"))ids.addAll(db.queryForList("SELECT id FROM artist_song_release WHERE work_id=?",String.class,id));
        for(var field:List.of("items","publicItems"))for(var ref:json.path(field))if(expected.equals(ref.path("source").asString())&&ids.contains(ref.path("id").asString()))return true;
        return false;
    }
    Resource resource(Source source,String song,String recording) {
        validateId(recording);var summary=song(source,song);
        if(summary.status().equals("DELETED"))throw new ResponseStatusException(HttpStatus.GONE,"歌曲已删除，仅保留管理记录");
        if(source==Source.WORK) {
            var asset=media.get(summary.ownerId(),song,recording);
            String recordingTitle=db.queryForList("SELECT "+RECORDING_TITLE+" FROM music_work w JOIN media_asset a ON a.work_id=w.id LEFT JOIN generation_task g ON g.id=a.generation_task_id AND g.work_id=w.id WHERE w.id=? AND a.id=? AND "+audioWhere("a"),String.class,song,recording).stream().map(SongManagementCatalog::title).findFirst().orElseThrow(SongManagementCatalog::missing);
            String lyrics=timelines.source(song,recording).map(PlaybackLyricsRepository.Source::lyrics).orElseGet(()->currentLyrics(song));
            return new Resource(source,song,recording,fingerprint(asset.sha256()),recordingTitle,media.locate(summary.ownerId(),song,recording).storageKey(),asset.contentType(),asset.byteSize(),summary.ownerId(),lyrics);
        }
        if(!song.equals(recording))throw missing();
        if(source==Source.UPLOAD)return db.query("SELECT storage_key,lyrics,media_revision FROM ops_uploaded_track WHERE id=?",(r,n)->new Resource(source,song,recording,fingerprint(r.getString(1)),summary.title(),r.getString(1),r.getString(1).endsWith(".wav")?"audio/wav":"audio/mpeg",-1,null,r.getString(2)),song).stream().findFirst().orElseThrow(SongManagementCatalog::missing);
        var track=sample(song);
        String path=com.qingfeng.music.server.hotsong.RecommendationSamples.originalAudioPath(song).orElse(track.audio());
        return new Resource(source,song,recording,fingerprint(path),track.title(),path,"audio/mpeg",-1,null,Objects.toString(track.lyrics(),""));
    }
    private String currentLyrics(String work) {return db.queryForList("SELECT lyrics FROM lyric_revision WHERE work_id=? ORDER BY created_at DESC,id DESC LIMIT 1",String.class,work).stream().findFirst().orElse("");}
    private com.qingfeng.music.operations.EditorialCatalog.Track sample(String id){return OperationsCatalog.metricSamples().stream().filter(t->t.ref().id().equals(id)).findFirst().orElseThrow(SongManagementCatalog::missing);}
    MediaApi.Content open(Resource r) throws IOException {
        if(r.source()==Source.WORK)return media.open(r.owner(),r.song(),r.recording());
        if(r.source()==Source.SAMPLE)return samples.source(r.key());
        return new MediaApi.Content(files.size(r.key()),r.contentType(),filename(r.title(),r.contentType().contains("wav")?"wav":"mp3"),new MediaApi.Source(){public InputStream open()throws IOException{return files.open(r.key());}public InputStream open(long offset)throws IOException{return files.open(r.key(),offset);}});
    }
    Optional<String> temporaryReadUrl(Resource r) {
        if(r.source()==Source.WORK)return media.temporaryReadUrl(r.owner(),r.song(),r.recording(),Instant.now().plusSeconds(21500));
        if(r.source()==Source.SAMPLE)return samples.destination(r.key(),"GET",false).map(java.net.URI::toString);
        return files.temporaryReadUrl(r.key(),Instant.now().plusSeconds(21500));
    }
    Lyrics lyrics(Resource r) {
        String key=r.source()==Source.WORK?r.recording():"ops-upload:"+r.recording();
        if(r.source()==Source.SAMPLE)try{key=com.qingfeng.music.server.lyrics.LyricsPreparation.sampleKey(r.song());}catch(NoSuchElementException ignored){key="ops-sample:"+r.song();}
        var stored=timelines.find(key);
        var lines=stored.filter(t->t.status().equals("READY")).map(t->PlaybackLyrics.lines(t.words())).orElse(List.of());
        String text=r.lyrics().isBlank()?lines.stream().map(PlaybackLyrics.Line::text).collect(java.util.stream.Collectors.joining("\n")):r.lyrics();
        return new Lyrics(stored.map(PlaybackLyricsRepository.Stored::status).orElse("NOT_REQUESTED"),text,lines,r.source()==Source.WORK?"录音关联歌词；无关联时显示作品当前歌词":"素材歌词；空缺时显示已归档时间轴文字");
    }
    Map<String,Object> storage(Resource r) {
        String state;
        try{state=r.source()==Source.SAMPLE?(open(r).source().readable()?"AVAILABLE":"MISSING"):files.exists(r.key())?"AVAILABLE":"MISSING";}
        catch(IOException|RuntimeException error){state="UNAVAILABLE";}
        return Map.of("audio",state,"ossConfigured",files.ossAvailable(),"checkedAt",Instant.now());
    }
    MediaApi.Content cover(Source source,String id) throws IOException {
        var song=song(source,id);
        if(source==Source.WORK) {
            if(!song.status().equals("DELETED")) {
                String selected=db.queryForList("SELECT cover_id FROM work_cover WHERE work_id=? AND cover_id IS NOT NULL",String.class,id).stream().findFirst().orElse(null);
                if(selected!=null)return covers.open(song.ownerId(),id,selected);
            }
        } else if(source==Source.UPLOAD) {
            String key=db.queryForList("SELECT cover_key FROM ops_uploaded_track WHERE id=? AND cover_key IS NOT NULL",String.class,id).stream().findFirst().orElse(null);
            if(key!=null)try(var stream=coverFiles.open(key)){byte[] bytes=stream.readNBytes(5*1024*1024+1);if(bytes.length==0||bytes.length>5*1024*1024)throw new IOException("Invalid cover");return new MediaApi.Content(bytes.length,"image/jpeg","cover.jpg",()->new ByteArrayInputStream(bytes));}
        } else {
            String path=sample(id).cover();
            if(RecommendationOssRedirect.isSamplePath(path))return samples.image(path);
            var local=new org.springframework.core.io.ClassPathResource("static"+path);
            if(local.exists())return new MediaApi.Content(local.contentLength(),path.endsWith(".svg")?"image/svg+xml":path.endsWith(".webp")?"image/webp":"image/jpeg","cover",local::getInputStream);
        }
        var fallback=new org.springframework.core.io.ClassPathResource("static/media/brand-cover-light.svg");
        if(!fallback.exists()) {
            var icon=new org.springframework.core.io.ClassPathResource("share-brand/favicon-symbol-96.png");
            return new MediaApi.Content(icon.contentLength(),"image/png","cover.png",icon::getInputStream);
        }
        return new MediaApi.Content(fallback.contentLength(),"image/svg+xml","cover.svg",fallback::getInputStream);
    }
    static String filename(String title,String format) {
        String safe=title(title).replaceAll("[\\p{Cntrl}\\p{Cf}<>:\"/\\\\|?*]","_").strip().replaceAll("[. ]+$","");
        return safe.codePoints().limit(90).collect(StringBuilder::new,StringBuilder::appendCodePoint,StringBuilder::append).toString()+"."+format;
    }
    static void validateId(String id){if(id==null||!id.matches("[A-Za-z0-9_-]{1,80}"))throw bad("歌曲或录音编号无效");}
    static ResponseStatusException bad(String message){return new ResponseStatusException(HttpStatus.BAD_REQUEST,message);}
    static ResponseStatusException missing(){return new ResponseStatusException(HttpStatus.NOT_FOUND,"歌曲或录音不存在");}
}
