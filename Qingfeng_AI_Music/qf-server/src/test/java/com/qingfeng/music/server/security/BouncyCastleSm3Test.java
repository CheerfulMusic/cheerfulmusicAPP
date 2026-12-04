package com.qingfeng.music.server.security;

import com.aliyuncs.auth.signers.HmacSM3Signer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.bouncycastle.crypto.digests.SM3Digest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the only Bouncy Castle entry points reachable from this application: the
 * Aliyun SDK's SM3 digest and HMAC-SM3 signer. The dependency is transitive
 * (aliyun-java-sdk-core), so a version override must keep these working.
 */
class BouncyCastleSm3Test {

    @Test
    void sm3DigestMatchesPublishedVector() {
        var digest = new SM3Digest();
        var input = "abc".getBytes(StandardCharsets.US_ASCII);
        digest.update(input, 0, input.length);
        var output = new byte[digest.getDigestSize()];
        digest.doFinal(output, 0);
        assertEquals(
            "66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0",
            HexFormat.of().formatHex(output));
    }

    @Test
    void aliyunHmacSm3SignerProducesStableHexSignature() {
        var signer = new HmacSM3Signer();
        var signature = signer.signString("POST&%2F&AccessKeyId%3Dtest", "secret");
        assertNotNull(signature);
        assertEquals(64, signature.length());
        assertTrue(signature.matches("[0-9a-f]{64}"));
        assertEquals(signature, signer.signString("POST&%2F&AccessKeyId%3Dtest", "secret"));
    }
}
