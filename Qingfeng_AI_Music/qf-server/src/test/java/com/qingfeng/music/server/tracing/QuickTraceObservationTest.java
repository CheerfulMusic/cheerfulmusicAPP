package com.qingfeng.music.server.tracing;
import com.qingfeng.music.creation.QuickCreationRepository;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class QuickTraceObservationTest {
    private QuickCreationRepository.Entry task(String user) {
        return new QuickCreationRepository.Entry("task",user,"work",1,"key","zh-CN","QUEUED","lyric","music",null,null,null,null,Instant.now());
    }
    @Test void exactLinkIsRegisteredBeforeTaskStartsAndLinkedToRequest() throws Exception {
        var store = new TraceStore(true, 20); String token=store.grantUser("user"); long generation=store.authorize("user",token);
        var obs=new QuickTraceObservation(store); TraceContext.CURRENT.set(new TraceContext("user","parent",generation));
        obs.register(task("user")); TraceContext.CURRENT.remove();
        try(var scope=obs.begin(task("user"))) { assertNotNull(TraceContext.CURRENT.get()); }
        assertEquals(1,store.snapshot().size()); assertEquals("parent",store.snapshot().get(0).parentTraceId());
        assertNull(TraceContext.CURRENT.get());
    }
    @Test void withdrawalStopsInFlightAndWrongOwnerNeverLinks() throws Exception {
        var store=new TraceStore(true,20); String token=store.grantUser("user"); long generation=store.authorize("user",token);
        var obs=new QuickTraceObservation(store); TraceContext.CURRENT.set(new TraceContext("user","parent",generation));
        obs.register(task("user")); TraceContext.CURRENT.remove();
        try(var denied=obs.begin(task("other"))) { assertNull(TraceContext.CURRENT.get()); }
        var inFlight=obs.begin(task("user")); store.deleteUser("user"); inFlight.close();
        assertTrue(store.snapshot().isEmpty());
        try(var after=obs.begin(task("user"))) { assertNull(TraceContext.CURRENT.get()); }
    }
}
