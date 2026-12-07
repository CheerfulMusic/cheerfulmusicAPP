package com.qingfeng.music.server.operations;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChannelMonitoringControllerTest {
    @TempDir Path temp;
    private final OpsStaff staff = mock(OpsStaff.class);
    private final TestingAuthenticationToken auth = new TestingAuthenticationToken("operator", "ignored");

    private void allow() {
        when(staff.require(auth)).thenReturn(new OpsStaff.Profile(
                "operator", "Operator", false, false, false, false, true, true,
                false, false, false, false, false, false));
    }

    @Test void staffWithoutManagementPermissionCannotRead() {
        when(staff.require(auth)).thenReturn(new OpsStaff.Profile("editor", "Editor", true, true, true, true));
        var controller = new ChannelMonitoringController(staff, new ObjectMapper(), "");
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> controller.view(auth)).getStatusCode().value());
    }

    @Test void onlyProjectionIsReturnedAndCachingIsDisabled() throws Exception {
        allow();
        var path = temp.resolve("snapshot.json");
        Files.writeString(path, """
                {"version":1,"metrics":[{"channel":"kie-b","metric":"credit_balance","unit":"credits",
                "source":"vendor","maxAgeSeconds":1800,"value":12,"observedAt":"2026-12-05T00:00:00Z",
                "onlineState":"enabled","onlineCheckedAt":"2026-12-05T00:00:00Z",
                "binding":"not-for-clients","collectionFailed":true}]}
                """);
        var mapper = new ObjectMapper();
        var result = new ChannelMonitoringController(staff, mapper, path.toString()).view(auth);
        assertEquals("no-store", result.getHeaders().getCacheControl());
        assertEquals("available", result.getBody().status());
        assertEquals(12.0, result.getBody().metrics().get(0).value());
        assertTrue(result.getBody().metrics().get(0).collectionFailed());
        assertFalse(mapper.writeValueAsString(result.getBody()).contains("not-for-clients"));
    }

    @Test void malformedSnapshotFailsWithoutReturningItsContents() throws Exception {
        allow();
        var path = temp.resolve("snapshot.json");
        Files.writeString(path, "invalid snapshot");
        var result = new ChannelMonitoringController(staff, new ObjectMapper(), path.toString()).view(auth);
        assertEquals("unavailable", result.getBody().status());
        assertTrue(result.getBody().metrics().isEmpty());
    }

    @Test void disabledChannelDoesNotExposeOldMetrics() throws Exception {
        allow();
        var path = temp.resolve("snapshot.json");
        Files.writeString(path, """
                {"version":1,"metrics":[{"channel":"redis","metric":"service_health","unit":"status",
                "source":"prometheus","maxAgeSeconds":1800,"value":1,"observedAt":"2026-12-04T14:51:52Z",
                "onlineState":"disabled","onlineCheckedAt":"2026-12-04T14:51:52Z","collectionFailed":true}]}
                """);
        var row = new ChannelMonitoringController(staff, new ObjectMapper(), path.toString())
                .view(auth).getBody().metrics().get(0);
        assertEquals("disabled", row.onlineState());
        assertNull(row.value());
        assertFalse(row.collectionFailed());
    }
}
