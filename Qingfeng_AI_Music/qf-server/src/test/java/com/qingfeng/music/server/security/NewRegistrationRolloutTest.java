package com.qingfeng.music.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NewRegistrationRolloutTest {
    private static final String KEY = NewRegistrationRollout.KEY;
    private static final String REVISION = "a".repeat(32);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final NewRegistrationRollout rollout = new NewRegistrationRollout(redis);

    NewRegistrationRolloutTest() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test void expandsTheSameIdentityCohortsOnBothNodesImmediately() {
        var peer = new NewRegistrationRollout(redis);
        for (int percent : new int[]{0, 5, 25, 50, 100}) {
            when(values.get(KEY)).thenReturn(policy("open", percent, ""));
            for (int bucket = 0; bucket < 100; bucket++) {
                String hash = hash(bucket);
                assertEquals(bucket < percent, rollout.allows(hash));
                assertEquals(bucket < percent, peer.allows(hash));
            }
        }
        when(values.get(KEY)).thenReturn(policy("open", 16, ""));
        assertTrue(rollout.allows("f".repeat(64)));
        when(values.get(KEY)).thenReturn(policy("open", 15, ""));
        assertFalse(rollout.allows("f".repeat(64)));
    }

    @Test void onlyExplicitAllowlistCanEnterAtZeroAndPauseOverridesIt() {
        when(values.get(KEY)).thenReturn(policy("open", 0, hash(23)));
        assertTrue(rollout.allows(hash(23)));
        assertTrue(rollout.allowsGoogle(hash(23)));
        assertFalse(rollout.allows(hash(24)));
        assertFalse(rollout.allowsGoogle(hash(24)));
        when(values.get(KEY)).thenReturn(policy("paused", 100, hash(23)));
        assertFalse(rollout.allows(hash(23)));
        assertFalse(rollout.allowsGoogle(hash(23)));
        assertFalse(rollout.allows(hash(24)));
    }

    @Test void legacyGoogleAdmissionDoesNotUseTheEmailPercentage() {
        when(values.get(KEY)).thenReturn(policy("open", 100, ""));
        assertTrue(rollout.allows(hash(23)));
        assertFalse(rollout.allowsGoogle(hash(23)));
        when(values.get(KEY)).thenReturn(policy("open", 100, hash(24)));
        assertFalse(rollout.allowsGoogle(hash(23)));
        assertTrue(rollout.allowsGoogle(hash(24)));
    }

    @Test void googleAndEmailPercentagesExpandIndependentlyOnBothNodes() {
        var peer = new NewRegistrationRollout(redis);
        when(values.get(KEY)).thenReturn("v2|open|100|" + REVISION + "||0");
        assertTrue(rollout.allows(hash(75)));
        assertFalse(peer.allowsGoogle(hash(75)));
        when(values.get(KEY)).thenReturn("v2|open|5|" + REVISION + "||100");
        assertFalse(rollout.allows(hash(75)));
        assertTrue(peer.allowsGoogle(hash(75)));
        when(values.get(KEY)).thenReturn("v2|open|100|" + REVISION + "||101");
        assertFalse(rollout.allows(hash(75)));
        assertFalse(peer.allowsGoogle(hash(75)));
    }

    @Test void existingGoogleLinksUseOnlyTheValidatedEmergencyPause() {
        when(values.get(KEY)).thenReturn(policy("open", 0, ""));
        assertTrue(rollout.googleLinksOpen());
        when(values.get(KEY)).thenReturn("v2|open|0|" + REVISION + "||0");
        assertTrue(rollout.googleLinksOpen());
        assertFalse(rollout.allowsGoogle(hash(75)));
        when(values.get(KEY)).thenReturn("v2|paused|100|" + REVISION + "||100");
        assertFalse(rollout.googleLinksOpen());
        when(values.get(KEY)).thenReturn("v2|open|100|" + REVISION + "||101");
        assertFalse(rollout.googleLinksOpen());
    }

    @Test void missingMalformedAndUnavailablePreferencesFailClosed() {
        for (String invalid : new String[]{null, "", policy("open", 101, ""), policy("open", -1, ""),
            "v1|open|100|missing-revision|", policy("open", 100, "not-a-hash"),
            policy("open", 100, hash(1) + "," + hash(1)), policy("open", 100, "a".repeat(17000))}) {
            when(values.get(KEY)).thenReturn(invalid);
            assertFalse(rollout.allows(hash(1)));
            assertFalse(rollout.allowsGoogle(hash(1)));
            assertFalse(rollout.googleLinksOpen());
        }
        when(values.get(KEY)).thenThrow(new QueryTimeoutException("timed out"));
        assertFalse(rollout.allows(hash(1)));
        assertFalse(rollout.allowsGoogle(hash(1)));
        assertFalse(rollout.googleLinksOpen());
        clearInvocations(values);
        assertFalse(rollout.allows("person@example.com"));
        assertFalse(rollout.allowsGoogle("person@example.com"));
        verifyNoInteractions(values);
    }

    private static String policy(String state, int percent, String hashes) {
        return "v1|" + state + "|" + percent + "|" + REVISION + "|" + hashes;
    }

    private static String hash(int cohort) {
        return "%016x".formatted(cohort) + "0".repeat(48);
    }
}
