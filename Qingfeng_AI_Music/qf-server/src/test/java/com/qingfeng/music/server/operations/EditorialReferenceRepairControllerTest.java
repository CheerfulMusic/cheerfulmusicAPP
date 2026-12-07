package com.qingfeng.music.server.operations;

import com.qingfeng.music.operations.EditorialService;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EditorialReferenceRepairControllerTest {
    @Test void repairingPublishedReferencesRequiresBothEditAndPublishPermissions() {
        var staff = mock(OpsStaff.class);
        var editorial = mock(EditorialService.class);
        var auth = mock(Authentication.class);
        var controller = new OperationsController(staff, editorial, null, null, Optional.empty(), null, Optional.empty(), null);
        var request = new OperationsController.RepairReference(7, 1, UUID.randomUUID(), "song-id", 3, 4);
        for (boolean[] roles : new boolean[][]{{false, false}, {true, false}, {false, true}}) {
            when(staff.require(auth)).thenReturn(new OpsStaff.Profile("employee", "Staff", roles[0], roles[1], false, false));
            assertEquals(403, assertThrows(ResponseStatusException.class,
                    () -> controller.repairReference(auth, "discover.featured", request)).getStatusCode().value());
        }
        verifyNoInteractions(editorial);
        when(staff.require(auth)).thenReturn(new OpsStaff.Profile("employee", "Staff", true, true, false, false));
        controller.repairReference(auth, "discover.featured", request);
        verify(editorial).repairReference("discover.featured", 7, 1, request.requestId(), "employee", "song-id", 3, 4);
    }
}
