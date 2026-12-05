package com.qingfeng.music.server.security;

import com.qingfeng.music.common.exception.DomainException;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Operator-pinned identity aliases. Both login entry points keep using the original database keys. */
@Component
@Profile({"mysql", "test"})
public final class LogtoSubjectBridge {
    private static final String PREFIX = "qingfeng.auth.logto.subject-bridge.";
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern CREATOR = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private record Alias(String oldHash, String creator) {}
    record Keys(String identity, String phone, String owner) {}
    record Migration(String oldHash,String creator) {}

    boolean compatibleWithRouting(String cloud,String local) {
        return sourceIssuer==null || (sourceIssuer.equals(cloud) && targetIssuer.equals(local));
    }

    Migration migration(String cloud,String local,String localHash) {
        if(sourceIssuer==null || !sourceIssuer.equals(cloud) || !targetIssuer.equals(local))return null;
        Alias alias=aliases.get(localHash);
        return alias==null?null:new Migration(alias.oldHash(),alias.creator());
    }


    private final String sourceIssuer;
    private final String targetIssuer;
    private final Map<String, Alias> aliases;

    public LogtoSubjectBridge(Environment environment) throws IOException {
        if (!environment.getProperty(PREFIX + "enabled", Boolean.class, false)) {
            sourceIssuer = null;
            targetIssuer = null;
            aliases = Map.of();
            return;
        }
        sourceIssuer = issuer(environment.getRequiredProperty(PREFIX + "source-issuer"));
        targetIssuer = issuer(environment.getRequiredProperty(PREFIX + "target-issuer"));
        if (sourceIssuer.equals(targetIssuer)) throw new IllegalStateException("Logto bridge issuers must be distinct");
        String active = environment.getProperty("qingfeng.auth.logto.issuer");
        if (active != null && !explicitlyTrusts(active)) throw new IllegalStateException("Unrecognized active Logto issuer");
        Path file = Path.of(environment.getRequiredProperty(PREFIX + "mapping-file"));
        if (!file.isAbsolute() || !Files.isRegularFile(file)) throw new IllegalStateException("Missing Logto bridge mapping file");
        byte[] contents = Files.readAllBytes(file);
        String expectedDigest = environment.getRequiredProperty(PREFIX + "mapping-sha256");
        try {
            if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contents)).equals(expectedDigest))
                throw new IllegalStateException("Logto bridge mapping checksum mismatch");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        var rows = new HashMap<String, Alias>();
        var oldHashes = new HashSet<String>();
        try (var reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(contents), StandardCharsets.UTF_8))) {
            if (!"new_subject_hash,old_subject_hash,creator_id".equals(reader.readLine()))
                throw new IllegalStateException("Invalid Logto bridge mapping header");
            String line;
            int number = 1;
            while ((line = reader.readLine()) != null) {
                number++;
                String[] fields = line.split(",", -1);
                if (fields.length != 3 || !HASH.matcher(fields[0]).matches() || !HASH.matcher(fields[1]).matches()
                    || !CREATOR.matcher(fields[2]).matches() || !oldHashes.add(fields[1])
                    || rows.putIfAbsent(fields[0], new Alias(fields[1], fields[2])) != null)
                    throw new IllegalStateException("Invalid or duplicate Logto bridge mapping at line " + number);
            }
        }
        if (!java.util.Collections.disjoint(rows.keySet(), oldHashes))
            throw new IllegalStateException("Overlapping Logto bridge subject keys");
        aliases = Map.copyOf(rows);
    }

    private static String issuer(String value) {
        URI uri = URI.create(value);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
            || uri.getPort() != -1 || !"/oidc".equals(uri.getRawPath()) || uri.getRawQuery() != null
            || uri.getRawFragment() != null) throw new IllegalStateException("Invalid trusted Logto bridge issuer");
        return value;
    }

    public boolean explicitlyTrusts(String issuer) {
        return sourceIssuer != null && (sourceIssuer.equals(issuer) || targetIssuer.equals(issuer));
    }

    Keys resolve(JdbcTemplate db, String issuer, String hash, String expectedCreator, boolean binding) {
        if (targetIssuer == null || sourceIssuer.equals(issuer)) return new Keys(hash, hash, null);
        Alias alias = targetIssuer.equals(issuer) ? aliases.get(hash) : null;
        if (alias == null) throw new DomainException("LOGTO_MIGRATION_UNMAPPED", "当前账号尚未完成登录迁移");
        if (binding && !alias.creator.equals(expectedCreator)) throw conflict();
        // Lock participating creators in a stable order before inspecting either identity namespace.
        var locked = db.query("SELECT id FROM creator WHERE id IN (?,?) ORDER BY id FOR UPDATE",
            (rs, n) -> rs.getString(1), expectedCreator, alias.creator);
        if (!locked.contains(alias.creator)) throw conflict();
        var identity = db.query("SELECT subject_hash,creator_id FROM creator_oidc_identity WHERE subject_hash IN (?,?) ORDER BY subject_hash FOR UPDATE",
            (rs, n) -> checkedHash(rs.getString(1), rs.getString(2), alias), alias.oldHash, hash);
        var phone = db.query("SELECT subject_hash,creator_id FROM creator_phone_binding WHERE subject_hash IN (?,?) ORDER BY subject_hash FOR UPDATE",
            (rs, n) -> checkedHash(rs.getString(1), rs.getString(2), alias), alias.oldHash, hash);
        if (!identity.contains(alias.oldHash) && !phone.contains(alias.oldHash)) throw conflict();
        return new Keys(identity.isEmpty() ? alias.oldHash : identity.get(0),
            phone.isEmpty() ? alias.oldHash : phone.get(0), alias.creator);
    }

    private static String checkedHash(String hash, String owner, Alias alias) {
        if (!alias.creator.equals(owner)) throw conflict();
        return hash;
    }

    private static DomainException conflict() {
        return new DomainException("LOGTO_ACCOUNT_CONFLICT", "登录身份与原账号记录不一致");
    }
}
