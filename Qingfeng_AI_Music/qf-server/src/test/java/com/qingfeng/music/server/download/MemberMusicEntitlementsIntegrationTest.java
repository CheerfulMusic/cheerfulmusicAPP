package com.qingfeng.music.server.download;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.credits.CreditsLedger;
import com.qingfeng.music.generation.api.GenerationApi.Task;
import com.qingfeng.music.generation.application.port.GeneratedAudioArchive;
import com.qingfeng.music.generation.domain.GenerationStatus;
import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.infrastructure.persistence.generation.MyBatisTaskRepository;
import com.qingfeng.music.infrastructure.persistence.generation.TaskMapper;
import com.qingfeng.music.lyrics.api.LyricsApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.web.app.MediaController;
import com.qingfeng.music.work.api.WorkApi;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:member_audio_access;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "qingfeng.membership.access-enabled=true"})
@ActiveProfiles("test")
class MemberMusicEntitlementsIntegrationTest {
    @Autowired IdentityApi accounts;
    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @Autowired MediaController audio;
    @Autowired GeneratedAudioArchive archive;
    @Autowired LyricsApi lyrics;
    @Autowired TaskMapper tasks;
    @Autowired SharedDownloadGrants shares;
    @Autowired CreditsLedger credits;
    @Autowired JdbcTemplate db;

    private String account() {
        String owner=accounts.create().creatorId();
        db.update("INSERT INTO creator_google_identity(subject_hash,creator_id,created_at,updated_at) VALUES(?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                UUID.randomUUID().toString(),owner);
        return owner;
    }
    private void activate(String owner) {
        db.update("INSERT INTO membership_period(owner_id,starts_at,ends_at) VALUES(?,DATEADD(SECOND,-1,CURRENT_TIMESTAMP),DATEADD(DAY,1,CURRENT_TIMESTAMP))",owner);
    }
    private void expire(String owner) {
        db.update("UPDATE membership_period SET ends_at=CURRENT_TIMESTAMP(6) WHERE owner_id=?",owner);
    }
    private static ByteArrayInputStream wav() {
        byte[] bytes=ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".getBytes()).putInt(40)
                .put("WAVEfmt ".getBytes()).putInt(16).putShort((short)1).putShort((short)1).putInt(8000)
                .putInt(16000).putShort((short)2).putShort((short)16).put("data".getBytes()).putInt(4).putInt(0).array();
        return new ByteArrayInputStream(bytes);
    }
    private static void membershipRequired(Runnable operation) {
        assertEquals("MEMBERSHIP_REQUIRED",assertThrows(DomainException.class,operation::run).code());
    }
    private String share(String work,String asset) throws Exception {
        String token=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8)));
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        db.update("""
            INSERT INTO share_link(id,work_id,token_hash,asset_id,title,recipient,message,lyrics,audio_origin,active,created_at,expires_at)
            VALUES(?,?,?,?,'song','','','','IMPORTED',TRUE,CURRENT_TIMESTAMP,DATEADD(DAY,1,CURRENT_TIMESTAMP))
            """,UUID.randomUUID().toString(),work,hash,asset);
        return token;
    }
    @BeforeEach void ensureMembershipPeriods() {
        // This profile uses the V44 base schema. The fenced-ledger suite also runs the V69 chain on MySQL.
        db.execute("CREATE TABLE IF NOT EXISTS membership_period(owner_id VARCHAR(36),starts_at TIMESTAMP(6),ends_at TIMESTAMP(6))");
    }

    @Test void ownersListenForFreeWhileEditingAndDownloadsFollowThePaidPeriod() throws Exception {
        String owner=account(),buyer=account();
        var principal=new CreatorPrincipal(owner);
        var draft=new WorkApi.Draft("","","story","","","song");
        var work=works.create(owner,draft);
        works.update(owner,work.id(),work.version(),draft);
        String first=media.importAudio(owner,work.id(),wav()).id();
        long balanceBeforePreview=credits.balance(owner);
        var preview=audio.audio(principal,work.id(),first,false);
        assertEquals(200,preview.getStatusCode().value());
        assertTrue(preview.getHeaders().getContentDisposition().isInline());
        try(var stream=preview.getBody().getInputStream()){
            assertArrayEquals(wav().readAllBytes(),stream.readAllBytes());
        }
        assertEquals(balanceBeforePreview,credits.balance(owner));
        assertEquals("WORK_NOT_FOUND",assertThrows(DomainException.class,
                ()->audio.audio(new CreatorPrincipal(buyer),work.id(),first,false,"bytes=0-1")).code());
        membershipRequired(()->audio.audio(principal,work.id(),first,true));
        membershipRequired(()->media.saveNote(owner,work.id(),first,"note",0));
        membershipRequired(()->works.update(owner,work.id(),works.get(owner,work.id()).version(),draft));
        membershipRequired(()->audio.unlockDownload(principal,work.id(),first));
        assertEquals(1,media.list(owner,work.id()).size());
        activate(owner);
        assertEquals(206,audio.audio(principal,work.id(),first,false,"bytes=0-1").getStatusCode().value());
        String second=media.importAudio(owner,work.id(),wav()).id();
        credits.credit(owner,80,"owner-credit");
        assertEquals(15,audio.downloadStatus(principal,work.id(),first).price());
        assertEquals("DOWNLOAD_LOCKED",assertThrows(DomainException.class,
                ()->audio.audio(principal,work.id(),first,true)).code());
        audio.unlockDownload(principal,work.id(),first);
        assertEquals(65,credits.balance(owner));
        assertFalse(audio.downloadStatus(principal,work.id(),second).unlocked());
        credits.debitDownload(owner,19,DownloadEntitlements.assetReference(owner,second));
        assertTrue(audio.downloadStatus(principal,work.id(),second).unlocked());
        audio.unlockDownload(principal,work.id(),second);
        assertEquals(46,credits.balance(owner));
        expire(owner);
        var resumed=audio.audio(principal,work.id(),second,false,"bytes=8-11");
        assertEquals(206,resumed.getStatusCode().value());
        assertEquals("bytes 8-11/48",resumed.getHeaders().getFirst("Content-Range"));
        try(var stream=resumed.getBody().getInputStream()){
            assertArrayEquals("WAVE".getBytes(StandardCharsets.US_ASCII),stream.readAllBytes());
        }
        assertEquals(46,credits.balance(owner));
        membershipRequired(()->audio.audio(principal,work.id(),first,true));
        activate(owner);
        assertTrue(audio.downloadStatus(principal,work.id(),first).unlocked());
        String firstGift=share(work.id(),first),secondGift=share(work.id(),second);
        activate(buyer);
        credits.credit(buyer,50,"recipient-credit");
        shares.unlock(buyer,firstGift);
        shares.unlock(buyer,firstGift);
        assertEquals(35,credits.balance(buyer));
        assertEquals(15,shares.price(buyer,secondGift));
        String saved=shares.list(buyer).get(0).id();
        expire(buyer);
        membershipRequired(()->shares.content(buyer,saved));
        membershipRequired(()->shares.contentForToken(buyer,firstGift));
        activate(buyer);
        assertTrue(shares.content(buyer,saved).size()>0);
        credits.debitDownload(buyer,15,DownloadEntitlements.reference(buyer,work.id()));
        assertEquals(0,shares.price(buyer,secondGift));
        shares.unlock(buyer,secondGift);
        assertEquals(20,credits.balance(buyer));
    }

    @Test void nonMembersCanSwitchBetweenGeneratedCandidatesButStillNeedDownloadAccess() {
        String owner=account(), other=account();
        var principal=new CreatorPrincipal(owner);
        var work=works.create(owner,new WorkApi.Draft("","","story","","","song"));
        var revision=lyrics.save(owner,work.id(),work.version(),"song","lyrics");
        lyrics.confirm(owner,work.id(),revision.id());
        String task=UUID.randomUUID().toString();
        new MyBatisTaskRepository(tasks).insertOrRead(new Task(task,work.id(),revision.id(),0,UUID.randomUUID().toString(),
                "song","lyrics","pop","offline",GenerationStatus.SUCCEEDED,Instant.now()));
        String first=archive.storeCandidate(task,work.id(),"primary",null,wav());
        String second=archive.storeCandidate(task,work.id(),"second",null,wav());
        long balance=credits.balance(owner);

        var initial=audio.selection(principal,work.id());
        assertEquals(first,initial.assetId());
        var next=audio.select(principal,work.id(),new MediaController.SelectionRequest(second,initial.version()));
        assertEquals(second,next.assetId());
        assertEquals(second,audio.selection(principal,work.id()).assetId());
        assertEquals(206,audio.audio(principal,work.id(),second,false,"bytes=0-1").getStatusCode().value());
        assertEquals(first,audio.select(principal,work.id(),new MediaController.SelectionRequest(first,next.version())).assetId());
        assertEquals(balance,credits.balance(owner));

        membershipRequired(()->audio.audio(principal,work.id(),second,true));
        assertEquals("WORK_NOT_FOUND",assertThrows(DomainException.class,()->audio.select(new CreatorPrincipal(other),work.id(),
                new MediaController.SelectionRequest(second,next.version()))).code());
    }
}
