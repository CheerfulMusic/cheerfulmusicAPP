package com.qingfeng.music.server.operations;

import com.qingfeng.music.operations.EditorialCatalog;
import com.qingfeng.music.server.artist.ArtistProfileService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VocalCatalogTest {
    @Test void exposesAllFourIndependentRecordingsForManagementWithWorkingMediaPaths() {
        var artists = mock(ArtistProfileService.class);
        when(artists.discover(false, false, "", "", 0))
                .thenReturn(new ArtistProfileService.DiscoverPage(List.of(), false, List.of()));
        var catalog = new OperationsCatalog(artists, Optional.empty());
        var rows = catalog.search("", "discover.vocal");
        assertEquals(List.of("忽然下起雨", "流浪诗人", "明天再说", "走了那么远"), rows.stream().map(EditorialCatalog.Track::title).toList());
        for (var row : rows) {
            assertTrue(row.ref().id().startsWith("vocal-"));
            assertEquals(row, catalog.find(row.ref()).orElseThrow());
            assertTrue(catalog.sampleAudioPath(row.ref().id()).isPresent());
            assertTrue(catalog.sampleCoverPath(row.ref().id()).isPresent());
            assertEquals("/api/admin/catalog/samples/"+row.ref().id()+"/cover", OperationsCatalog.forAdmin(row).cover());
            assertTrue(row.audio().contains(row.ref().id()));
        }
    }
}
