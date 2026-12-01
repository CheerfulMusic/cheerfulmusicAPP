package com.qingfeng.music.server.security;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class LogtoSubjectBridgeFileTest {
    private static final String PREFIX="qingfeng.auth.logto.subject-bridge.";
    private static final String HEADER="new_subject_hash,old_subject_hash,creator_id\n";
    private static final String CREATOR="01000000-0000-0000-0000-000000000001";
    private static final String OLD="https://old.example.test/oidc", NEW="https://new.example.test/oidc";
    @TempDir Path directory;

    @Test void stampedAllowlistCanBeEmptyAndDisabledNeedsNoFile() throws Exception {
        var disabled=new LogtoSubjectBridge(settings(new HashMap<>()));
        assertFalse(disabled.explicitlyTrusts(NEW));
        var enabled=new LogtoSubjectBridge(settings(configuration(HEADER)));
        assertTrue(enabled.explicitlyTrusts(NEW));
        assertTrue(enabled.explicitlyTrusts(OLD));
        assertFalse(enabled.explicitlyTrusts("https://another.example.test/oidc"));
    }
    @Test void aChangedFileCannotBeUsedEvenWhenRowsStillLookValid() throws Exception {
        var cfg=configuration(HEADER);
        Files.writeString(Path.of((String) cfg.get(PREFIX+"mapping-file")),HEADER+row('a','b'));
        assertThrows(IllegalStateException.class,()->new LogtoSubjectBridge(settings(cfg)));
    }
    @Test void rejectsMalformedDuplicateOrChainedMappings() throws Exception {
        for(String rows:new String[]{"not a csv header",HEADER+"email,name,phone\n",
            HEADER+row('a','b')+row('a','c'),HEADER+row('a','b')+row('c','b'),
            HEADER+row('a','b')+row('b','c'),HEADER+row('a','a')}){
            var cfg=configuration(rows);
            assertThrows(IllegalStateException.class,()->new LogtoSubjectBridge(settings(cfg)));
        }
    }
    @Test void cannotStartWithAmbiguousOrUntrustedActiveIssuer() throws Exception {
        var cfg=configuration(HEADER);
        cfg.put("qingfeng.auth.logto.issuer","https://another.example.test/oidc");
        assertThrows(IllegalStateException.class,()->new LogtoSubjectBridge(settings(cfg)));
        cfg.remove("qingfeng.auth.logto.issuer");
        for(String bad:new String[]{OLD,"http://new.example.test/oidc","https://user@new.example.test/oidc","https://new.example.test/oidc?x=1"}){
            cfg.put(PREFIX+"target-issuer",bad);
            assertThrows(IllegalStateException.class,()->new LogtoSubjectBridge(settings(cfg)));
        }
    }
    private HashMap<String,Object> configuration(String data) throws Exception {
        Path file=directory.resolve("snapshot.csv");
        Files.writeString(file,data,StandardCharsets.UTF_8);
        var cfg=new HashMap<String,Object>();
        cfg.put(PREFIX+"enabled","true");cfg.put(PREFIX+"source-issuer",OLD);cfg.put(PREFIX+"target-issuer",NEW);
        cfg.put(PREFIX+"mapping-file",file.toString());
        cfg.put(PREFIX+"mapping-sha256",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
        return cfg;
    }
    private static String row(char from,char to){return (""+from).repeat(64)+","+(""+to).repeat(64)+","+CREATOR+"\n";}
    private static StandardEnvironment settings(HashMap<String,Object> options){
        var environment=new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("explicit-test-settings",options));
        return environment;
    }
}
