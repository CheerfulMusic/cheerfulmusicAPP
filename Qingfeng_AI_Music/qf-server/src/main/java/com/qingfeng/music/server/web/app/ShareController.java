package com.qingfeng.music.server.web.app;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.sharing.api.SharingApi;
import com.qingfeng.music.media.api.MediaApi;
import java.io.IOException;
import java.time.Instant;
import com.qingfeng.music.server.sharing.SongShareVideos;
import com.qingfeng.music.server.sharing.YoutubePublisher;
import org.springframework.beans.factory.ObjectProvider;
import com.qingfeng.music.server.web.AudioResponse;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.publicapi.PublicSongShortLinks;
import com.qingfeng.music.server.web.util.SongShareTitle;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController @Profile({"mysql","test"})
@RequestMapping("/api/app/works/{work}/shares")
public class ShareController {
 private final SharingApi sharing;
 private final MediaApi media;
 private final com.qingfeng.music.server.download.MusicMembershipAccess membership;
 private final JdbcTemplate db;
 private final PublicSongShortLinks shortLinks;
 private final SongShareVideos videos;
 private final ObjectProvider<YoutubePublisher> youtube;
 public ShareController(SharingApi sharing, MediaApi media, JdbcTemplate db, PublicSongShortLinks shortLinks,
         SongShareVideos videos, com.qingfeng.music.server.download.MusicMembershipAccess membership,
         ObjectProvider<YoutubePublisher> youtube) {
     this.youtube = youtube;
     this.membership=membership;
     this.sharing = sharing;
     this.media = media;
     this.db = db;
     this.shortLinks = shortLinks;
     this.videos = videos;
 }
 public record Request(@Pattern(regexp="\\S+") String revisionId,@NotBlank String assetId,@Size(max=100) String workTitle, Boolean publicSong){}
 public record Result(String id,String token,java.time.Instant expiresAt,String songId){}
 @org.springframework.transaction.annotation.Transactional
 @PostMapping public Result create(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work,@Valid @RequestBody Request request){
     boolean publicSong = Boolean.TRUE.equals(request.publicSong());
     if (publicSong) requireVisibleVersion(creator.id(), work, request.assetId(), true);
     var share = request.workTitle()==null ? sharing.create(creator.id(),work,request.revisionId(),request.assetId())
             : sharing.createWithWorkTitle(creator.id(),work,request.revisionId(),request.assetId(),request.workTitle());
     String songId = publicSong ? sharing.enablePublicSong(share,request.assetId()) : null;
     return new Result(share.id(),share.token(),share.expiresAt(),songId);
 }

 public record Card(String songId, String title, String lyrics, boolean hasCover, Instant expiresAt,
                    String timelineTitle, String creator, String shortCode) {
     private Card withShortCode(String code) {
         return new Card(songId, title, lyrics, hasCover, expiresAt, timelineTitle, creator, code);
     }
 }
 public record ShareStatus(String status, Card card, long views, long plays) {}
 private record LatestShare(ShareStatus status, String cover) {}

 public record VideoRequest(@jakarta.validation.constraints.Min(0)
                            @jakarta.validation.constraints.Max(3_600_000) int startMillis, Boolean full) {}

 @PostMapping("/{asset}/video")
 public SongShareVideos.Status createVideo(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String work,
         @PathVariable String asset, @Valid @RequestBody VideoRequest request) {
     return submitVideo(creator, work, asset, request, null);
 }

 @PostMapping("/{asset}/video/card")
 public SongShareVideos.Status createCardVideo(@AuthenticationPrincipal CreatorPrincipal creator,
         @PathVariable String work, @PathVariable String asset, @RequestParam int startMillis,
         @RequestPart("card") MultipartFile card) {
     if (startMillis < 0 || startMillis > 3_600_000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
     return submitVideo(creator, work, asset, new VideoRequest(startMillis, false), card);
 }

 private SongShareVideos.Status submitVideo(CreatorPrincipal creator, String work, String asset,
         VideoRequest request, MultipartFile image) {
     boolean full = Boolean.TRUE.equals(request.full());
     if (full) {
         youtubePublisher();
         membership.requireMember(creator.id());
     }
     var mediaAsset = requireVisibleVersion(creator.id(), work, asset, false);
     var share = latestShare(creator.id(), work, asset);
     var card = share.status().card();
     if (card == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
     var song = new SongShareVideos.Song(card.title(), card.creator(), share.cover(), card.songId(), card.shortCode());
     if (image == null) return videos.submit(creator.id(), work, mediaAsset, song, request.startMillis(), full);
     if (!"image/png".equals(image.getContentType()) || image.isEmpty() || image.getSize() > 9 * 1024 * 1024) {
         throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a PNG share card");
     }
     try {
         return videos.submitCard(creator.id(), work, mediaAsset, song, request.startMillis(), image.getBytes());
     } catch (IOException invalidImage) {
         throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid PNG share card");
     }
 }

 @GetMapping("/{asset}/video/source")
 public ResponseEntity<Resource> videoSource(@AuthenticationPrincipal CreatorPrincipal creator,
         @PathVariable String work, @PathVariable String asset) {
     requireVideoAccess(creator.id(), work, asset);
     return AudioResponse.from(media.open(creator.id(), work, asset), false);
 }

 @GetMapping("/{asset}/video/{video}")
 public ResponseEntity<SongShareVideos.Status> videoStatus(@AuthenticationPrincipal CreatorPrincipal creator,
         @PathVariable String work, @PathVariable String asset, @PathVariable String video) {
     requireVideoAccess(creator.id(), work, asset);
     return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(videos.status(creator.id(), work, asset, video));
 }

 @GetMapping("/{asset}/video/{video}/file")
 public ResponseEntity<Resource> videoFile(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String work,
         @PathVariable String asset, @PathVariable String video, @RequestParam(defaultValue = "false") boolean audio,
         @RequestParam(defaultValue = "false") boolean download, @RequestParam(defaultValue = "false") boolean transfer,
         @RequestHeader(value = "Range", required = false) String range)
         throws IOException {
     requireVideoAccess(creator.id(), work, asset);
     if (!download && !audio && !transfer) {
         var url=videos.cdnUrl(creator.id(),work,asset,video);
         if (url.isPresent()) return AudioResponse.redirect(url.get());
     }
     return AudioResponse.from(videos.open(creator.id(), work, asset, video, audio), download, range);
 }

 public ResponseEntity<Resource> videoFile(CreatorPrincipal creator,String work,String asset,String video,
         boolean audio,boolean download,String range) throws IOException {
     return videoFile(creator,work,asset,video,audio,download,true,range);
 }

 public record YoutubeRequest(@NotBlank @Size(max=200) String title, @jakarta.validation.constraints.NotNull
         @Size(max=5000) String description, @NotBlank @Pattern(regexp="private|unlisted|public") String privacy,
         @jakarta.validation.constraints.NotNull Boolean madeForKids,
         @NotBlank @Pattern(regexp="[A-Za-z0-9_-]{24}") String channelId) {}

 @PostMapping("/{asset}/video/{video}/youtube")
 public ResponseEntity<YoutubePublisher.Upload> uploadToYoutube(@AuthenticationPrincipal CreatorPrincipal creator,
         @PathVariable String work, @PathVariable String asset, @PathVariable String video,
         @Valid @RequestBody YoutubeRequest request) throws IOException {
     var publisher = youtubePublisher();
     requireVideoAccess(creator.id(), work, asset);
     membership.requireMember(creator.id());
     var status = publisher.uploadStatus(creator.id(), work, asset, video, request.channelId());
     if ("NEW".equals(status.state())) {
         var file = videos.open(creator.id(), work, asset, video, false);
         status = publisher.submit(creator.id(), work, asset, video, file,
                 new YoutubePublisher.Metadata(request.title(), request.description(), request.privacy(),
                         request.madeForKids(), request.channelId()));
     }
     return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status);
 }

 @GetMapping("/{asset}/video/{video}/youtube")
 public ResponseEntity<YoutubePublisher.Upload> youtubeStatus(@AuthenticationPrincipal CreatorPrincipal creator,
         @PathVariable String work, @PathVariable String asset, @PathVariable String video, @RequestParam String channel) {
     var publisher = youtubePublisher();
     requireVideoAccess(creator.id(), work, asset);
     if (!channel.matches("[A-Za-z0-9_-]{24}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
     return ResponseEntity.ok().cacheControl(CacheControl.noStore())
             .body(publisher.uploadStatus(creator.id(), work, asset, video, channel));
 }

 private YoutubePublisher youtubePublisher() {
     var publisher = youtube.getIfAvailable();
     if (publisher == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
     return publisher;
 }

 private void requireVideoAccess(String owner, String work, String asset) {
     requireVisibleVersion(owner, work, asset, false);
     if (latestShare(owner, work, asset).status().card() == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
 }


 @GetMapping("/{asset}")
 public ResponseEntity<ShareStatus> status(@AuthenticationPrincipal CreatorPrincipal creator,
         @PathVariable String work, @PathVariable String asset) {
     requireVisibleVersion(creator.id(), work, asset, false);
     var status = latestShare(creator.id(), work, asset).status();
     if (status.card() != null) {
         var code = shortLinks.codeFor(status.card().songId());
         if (code.isPresent()) status = new ShareStatus(status.status(), status.card().withShortCode(code.get()), status.views(), status.plays());
     }
     return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status);
 }

 private LatestShare latestShare(String owner, String work, String asset) {
     var latest = db.query("""
         SELECT public_song_id, title, lyrics, cover_id, expires_at,
                COALESCE((SELECT stage_name FROM artist_profile WHERE creator_id=? AND published=TRUE),'匿名创作者') AS public_artist,
                CASE WHEN active=FALSE THEN 'REVOKED' WHEN expires_at<=CURRENT_TIMESTAMP THEN 'EXPIRED'
                     ELSE 'SHAREABLE' END AS share_status,
                SUM(page_views) OVER () AS total_views, SUM(playback_starts) OVER () AS total_plays
         FROM share_link
         WHERE work_id=? AND asset_id=? AND public_song_id IS NOT NULL
         ORDER BY CASE WHEN active=TRUE AND expires_at>CURRENT_TIMESTAMP THEN 0 ELSE 1 END, created_at DESC, id DESC
         LIMIT 1
         """, (row, n) -> {
             String status = row.getString("share_status");
             Card card = "SHAREABLE".equals(status) ? new Card(row.getString("public_song_id"), row.getString("title"),
                     row.getString("lyrics"), row.getString("cover_id") != null, row.getTimestamp("expires_at").toInstant(),
                     SongShareTitle.forTimeline(row.getString("title"), row.getString("public_artist")), row.getString("public_artist"), null) : null;
             return new LatestShare(new ShareStatus(status, card, row.getLong("total_views"), row.getLong("total_plays")),
                     row.getString("cover_id"));
         }, owner, work, asset);
     return latest.isEmpty() ? new LatestShare(new ShareStatus("PRIVATE", null, 0, 0), null) : latest.get(0);
 }

 private MediaApi.Asset requireVisibleVersion(String creator, String work, String asset, boolean forUpdate) {
     var mediaAsset = media.get(creator, work, asset);
     // Public grant creation locks the same row as version deletion.
     var visible = db.query("""
         SELECT m.id FROM media_asset m
         LEFT JOIN media_asset_annotation v ON v.asset_id=m.id
         WHERE m.work_id=? AND m.id=? AND v.deleted_at IS NULL
         """ + (forUpdate ? " FOR UPDATE" : ""), (row, n) -> row.getString(1), work, asset);
     if (visible.isEmpty()) throw new DomainException("MEDIA_NOT_FOUND", "音频不存在");
     return mediaAsset;
 }

 @DeleteMapping("/{asset}")
 public void revokeVersion(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String work, @PathVariable String asset) {
     media.get(creator.id(), work, asset);
     db.update("""
         UPDATE share_link SET active=FALSE
         WHERE work_id=? AND asset_id=? AND public_song_id IS NOT NULL AND active=TRUE
         """, work, asset);
 }

 @DeleteMapping public void revoke(@AuthenticationPrincipal CreatorPrincipal creator,@PathVariable String work){sharing.revokeAll(creator.id(),work);}
}
