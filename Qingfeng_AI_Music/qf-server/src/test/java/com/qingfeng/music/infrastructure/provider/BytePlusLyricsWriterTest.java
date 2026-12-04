package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.concurrent.AgentRequestScope;
import com.qingfeng.music.common.concurrent.LyricsRequestBudget;
import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.lyrics.application.LyricsWriter;
import com.qingfeng.music.work.api.WorkApi;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BytePlusLyricsWriterTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final WorkApi.Work WORK = new WorkApi.Work("byteplus-offline", "妈妈", "生日",
        "妈妈把剥好的橘子放在门口的小碗", "想让她少操心", "温暖民谣", "门口的小碗", 0, Instant.now(), Instant.now());
    private static final String LYRICS = "[Verse 1]\n门口的小碗还在\n[Chorus]\n妈，也留一瓣给自己";
    private static final String REFINED = "[Verse 1]\n门口的小碗装着晚霞\n[Chorus]\n妈，也留一瓣给自己";

    private static Map<String, Object> song() {
        return new LinkedHashMap<>(Map.of("title", "门口的小碗", "lyrics", LYRICS, "plan", plan()));
    }
    private static Map<String, Object> plan() {
        return new LinkedHashMap<>(Map.of("requirements", "真实家人故事", "suggestedArrangement", "Acoustic guitar",
            "negativeTags", "no heavy drums", "summaryZh", "温暖民谣", "summaryEn", "Warm folk", "vocalGender", "MALE"));
    }
    private static String completed(Object content) {
        return JSON.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", "stop", "message",
            Map.of("role", "assistant", "content", content instanceof String ? content : JSON.writeValueAsString(content)))),
            "usage", Map.of("total_tokens", 11)));
    }
    private static Reply ok(Object content) { return new Reply(200, completed(content)); }
    private static LyricsWriter.Draft revise(BytePlusLyricsWriter writer) {
        return writer.write(WORK, "zh-CN", "保留指定原句", "[Verse]\n请保留这行原文");
    }

    @Test void officialChatContractPreservesRevisionMaterialAndUsesOnlyDeclaredParameters() throws Exception {
        try (var fixture = new Fixture(ok(song()))) {
            String previous = "[Verse 2]\n门口的小碗还在\nTake your time, my child";
            var draft = fixture.writer(" custom-model ").write(WORK, "mixed", "保留第二段原文", previous,
                new LyricsWriter.Direction("轻快民谣", "no sad lyrics", "FEMALE"));
            var sent = fixture.requests.get(0);
            var body = sent.body();
            assertEquals("POST", sent.method());
            assertEquals("/api/v3/chat/completions", sent.path());
            assertEquals("Bearer offline-key", sent.authorization());
            assertEquals("custom-model", body.path("model").asText());
            assertEquals("disabled", body.path("thinking").path("type").asText());
            assertEquals(8000, body.path("max_tokens").asInt());
            assertFalse(body.path("stream").asBoolean(true));
            for (String forbidden : List.of("temperature", "top_p", "reasoning_effort", "reasoning", "store", "max_output_tokens", "input", "response_format"))
                assertFalse(body.has(forbidden), forbidden);
            assertEquals("system", body.path("messages").path(0).path("role").asText());
            assertTrue(body.path("messages").path(0).path("content").asText().contains("中英混合"));
            assertTrue(body.path("messages").path(0).path("content").asText().contains("明确保留的原句优先遵守"));
            var material = material(body);
            assertEquals(WORK.story(), material.path("story").asText());
            assertEquals(WORK.recipient(), material.path("recipient").asText());
            assertEquals(WORK.occasion(), material.path("occasion").asText());
            assertEquals(WORK.message(), material.path("message").asText());
            assertEquals(WORK.style(), material.path("style").asText());
            assertEquals(WORK.title(), material.path("preferredTitle").asText());
            assertEquals(previous, material.path("previousLyrics").asText());
            assertEquals("保留第二段原文", material.path("revisionInstructions").asText());
            assertEquals("轻快民谣", material.path("musicDirection").asText());
            assertEquals("no sad lyrics", material.path("musicExclusions").asText());
            assertEquals("FEMALE", material.path("vocalGender").asText());
            assertEquals("mixed", material.path("lyricsLanguage").asText());
            var schema = schemaInPrompt(body);
            assertFalse(schema.path("additionalProperties").asBoolean(true));
            assertEquals(3, schema.path("required").size());
            assertEquals(6, schema.path("properties").path("plan").path("required").size());
            assertEquals(LYRICS, draft.lyrics());
            assertEquals("Acoustic guitar", draft.plan().suggestedArrangement());
            assertEquals("FEMALE", draft.plan().vocalGender());
            assertEquals("BYTEPLUS", draft.source());
            assertEquals(1, fixture.requests.size(), "Targeted revision must not enter full-song refinement");
        }
    }

    @Test void fullSongIsRefinedWithUnabridgedFactsAndKeepsItsMetadataAndSource() throws Exception {
        String story = "五年级开始看比赛，现在二十五岁。昨天总决赛结束了，遗憾，但我还想继续看。".repeat(20);
        var work = new WorkApi.Work("narrative", "自己", "比赛之后", story, "不编造比赛结果", "抒情摇滚", "", 0, Instant.now(), Instant.now());
        String structure = new com.qingfeng.music.lyrics.application.LyricsStructure("ABCD", false).instruction();
        try (var fixture = new Fixture(ok(song()), ok(Map.of("lyrics", REFINED)))) {
            var draft = fixture.writer("").write(work, "en", structure, "");
            assertEquals(REFINED, draft.lyrics());
            assertEquals("门口的小碗", draft.title());
            assertEquals("Acoustic guitar", draft.plan().suggestedArrangement());
            assertEquals("BYTEPLUS", draft.source());
            assertEquals(2, fixture.requests.size());
            var generation = fixture.requests.get(0).body();
            var review = fixture.requests.get(1).body();
            assertEquals(BytePlusLyricsWriter.DEFAULT_MODEL, generation.path("model").asText());
            assertEquals("seed-2-0-pro-260328", BytePlusLyricsWriter.DEFAULT_MODEL);
            assertEquals(story, material(generation).path("story").asText());
            assertEquals(structure, material(generation).path("revisionInstructions").asText());
            assertTrue(review.path("messages").path(0).path("content").asText().contains("深度二次创作"));
            assertTrue(review.path("messages").path(0).path("content").asText().contains("英语"));
            assertEquals(story, material(review).path("originalMaterial").path("story").asText());
            assertEquals(structure, material(review).path("originalMaterial").path("revisionInstructions").asText());
            assertEquals(LYRICS, material(review).path("candidate").path("lyrics").asText());
            assertFalse(review.has("response_format"), "The shared refinement returns lyric text");
            assertEquals("disabled", review.path("thinking").path("type").asText());
        }
    }

    @Test void missingMalformedOrOversizedMetadataCannotSilentlyBecomeDefaultValues() throws Exception {
        var missing = song(); missing.remove("plan");
        assertGenerationFailure(completed(missing), "LYRICS_RESPONSE_INVALID");
        for (Object invalid : List.of("not an object", List.of(), 42)) {
            var result = song(); result.put("plan", invalid);
            assertGenerationFailure(completed(result), "LYRICS_RESPONSE_INVALID");
        }
        for (String field : plan().keySet()) {
            for (Object invalid : new Object[] {null, 42}) {
                var badPlan = plan(); badPlan.put(field, invalid);
                var result = song(); result.put("plan", badPlan);
                assertGenerationFailure(completed(result), "LYRICS_RESPONSE_INVALID");
            }
            var badPlan = plan(); badPlan.remove(field);
            var result = song(); result.put("plan", badPlan);
            assertGenerationFailure(completed(result), "LYRICS_RESPONSE_INVALID");
        }
        for (var bound : Map.of("requirements", 600, "suggestedArrangement", 240, "negativeTags", 250,
                "summaryZh", 200, "summaryEn", 300, "vocalGender", 6).entrySet()) {
            var badPlan = plan(); badPlan.put(bound.getKey(), "x".repeat(bound.getValue() + 1));
            var result = song(); result.put("plan", badPlan);
            assertGenerationFailure(completed(result), "LYRICS_RESPONSE_INVALID");
        }
        var voice = plan(); voice.put("vocalGender", "OTHER");
        var result = song(); result.put("plan", voice);
        assertGenerationFailure(completed(result), "LYRICS_RESPONSE_INVALID");
        var extra = song(); extra.put("analysis", "private reasoning");
        assertGenerationFailure(completed(extra), "LYRICS_RESPONSE_INVALID");
        var extraPlan = plan(); extraPlan.put("unrequested", "new field");
        var extraResult = song(); extraResult.put("plan", extraPlan);
        assertGenerationFailure(completed(extraResult), "LYRICS_RESPONSE_INVALID");
    }

    static Stream<Arguments> invalidResponses() {
        var message = Map.of("role", "assistant", "content", JSON.writeValueAsString(song()));
        return Stream.of(
            Arguments.of("length", message, "LYRICS_RESPONSE_TRUNCATED"),
            Arguments.of("content_filter", message, "LYRICS_CONTENT_REJECTED"),
            Arguments.of("tool_calls", message, "LYRICS_RESPONSE_INVALID"),
            Arguments.of("", message, "LYRICS_RESPONSE_INVALID"),
            Arguments.of("stop", Map.of("role", "assistant", "reasoning_content", JSON.writeValueAsString(song())), "LYRICS_RESPONSE_INVALID"),
            Arguments.of("stop", Map.of("role", "assistant", "content", " ", "reasoning_content", JSON.writeValueAsString(song())), "LYRICS_RESPONSE_INVALID"),
            Arguments.of("stop", Map.of("role", "tool", "content", JSON.writeValueAsString(song())), "LYRICS_RESPONSE_INVALID"),
            Arguments.of("stop", Map.of("role", "assistant", "content", List.of(Map.of("type", "text", "text", "not chat content"))), "LYRICS_RESPONSE_INVALID"),
            Arguments.of("stop", Map.of("role", "assistant", "content", "", "refusal", "private-provider-detail"), "LYRICS_CONTENT_REJECTED"));
    }
    @ParameterizedTest @MethodSource("invalidResponses")
    void onlyCompletedAssistantTextCanBecomeLyrics(String finish, Object message, String expected) throws Exception {
        String body = JSON.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", finish, "message", message))));
        assertGenerationFailure(body, expected);
    }

    @Test void reasoningIsIgnoredWhenCompletedAssistantContentIsPresent() throws Exception {
        var message = Map.of("role", "assistant", "content", JSON.writeValueAsString(song()), "reasoning_content", "private reasoning");
        String body = JSON.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", "stop", "message", message))));
        try (var fixture = new Fixture(new Reply(200, body))) { assertEquals(LYRICS, revise(fixture.writer("")).lyrics()); }
        assertGenerationFailure("{\"choices\":[]}", "LYRICS_RESPONSE_INVALID");
        assertGenerationFailure(JSON.writeValueAsString(Map.of("error", Map.of("message", "private-provider-detail"),
            "choices", List.of(Map.of("finish_reason", "stop", "message", message)))), "LYRICS_RESPONSE_INVALID");
    }

    @Test void malformedOrAmbiguousSongJsonIsRejectedWithoutAnotherRequest() throws Exception {
        for (String text : List.of("not-json", "[]", "{} {}", "{\"title\":\"a\",\"title\":\"b\",\"lyrics\":\"x\"}"))
            assertGenerationFailure(completed(text), "LYRICS_RESPONSE_FORMAT");
        assertGenerationFailure("not-json", "LYRICS_RESPONSE_FORMAT");
        assertGenerationFailure(completed(song()) + " {}", "LYRICS_RESPONSE_FORMAT");
        for (Object lyrics : List.of(" ", "字".repeat(5001), 42)) {
            var result = song(); result.put("lyrics", lyrics);
            assertGenerationFailure(completed(result), "LYRICS_RESPONSE_INVALID");
        }
        for (String field : List.of("title", "lyrics")) {
            var result = song(); result.remove(field);
            assertGenerationFailure(completed(result), "LYRICS_RESPONSE_INVALID");
            for (Object invalid : new Object[] {null, 42, "x".repeat(field.equals("title") ? 81 : 5001)}) {
                var malformed = song(); malformed.put(field, invalid);
                assertGenerationFailure(completed(malformed), "LYRICS_RESPONSE_INVALID");
            }
        }
    }

    @ParameterizedTest @ValueSource(ints = {302, 400, 401, 403, 404, 408, 429, 500, 503, 504})
    void rejectedGenerationNeverChangesProtocolOrModelAndDoesNotLeakProviderDetails(int status) throws Exception {
        try (var fixture = new Fixture(new Reply(status, "private-provider-detail offline-key"))) {
            var failure = assertThrows(DomainException.class, () -> revise(fixture.writer("")));
            String expected = switch (status) {
                case 401, 403, 404, 429 -> "LYRICS_PROVIDER_REJECTED";
                case 408, 504 -> "LYRICS_PROVIDER_TIMEOUT";
                case 500, 503 -> "LYRICS_PROVIDER_NETWORK_ERROR";
                default -> "LYRICS_PROVIDER_UNAVAILABLE";
            };
            safeFailure(failure, expected);
            assertEquals(1, fixture.requests.size());
        }
    }

    @Test void failedOrInvalidRefinementNeverReturnsTheUnreviewedDraft() throws Exception {
        for (String text : List.of(" ", "字".repeat(5001), "{}", "```lyrics\n未结束的文本", "{\"lyrics\":\"正文\"} {\"lyrics\":\"续文\"}"))
            assertReviewFailure(ok(text), "LYRICS_QUALITY_UNVERIFIED");
        for (int status : List.of(401, 429, 500, 503))
            assertReviewFailure(new Reply(status, "private-provider-detail offline-key"), "LYRICS_QUALITY_UNVERIFIED");
        for (int status : List.of(408, 504))
            assertReviewFailure(new Reply(status, "private-provider-detail"), "LYRICS_PROVIDER_TIMEOUT");
        assertReviewFailure(new Reply(200, "not-json"), "LYRICS_QUALITY_UNVERIFIED");
    }

    @Test void sectionRepairUsesOriginalContextAndExactPositionsInOneBoundedRequest() throws Exception {
        var repair = repair();
        try (var fixture = new Fixture(ok(Map.of("2", "Missing first chorus", "5", "Missing last chorus")))) {
            assertEquals(Map.of(2, "Missing first chorus", 5, "Missing last chorus"), fixture.writer("").repairSections(repair));
            var body = fixture.requests.get(0).body();
            assertFalse(body.has("response_format"));
            var schema = schemaInPrompt(body);
            assertFalse(schema.path("additionalProperties").asBoolean(true));
            assertEquals(2, schema.path("required").size());
            assertTrue(schema.path("properties").has("2"));
            assertTrue(schema.path("properties").has("5"));
            assertEquals(4000, body.path("max_tokens").asInt());
            assertEquals("disabled", body.path("thinking").path("type").asText());
            assertEquals(JSON.valueToTree(repair.missing()), material(body).path("missingSections"));
            assertEquals(repair.draft().lyrics(), material(body).path("lyrics").asText());
            assertEquals(repair.previousLyrics(), material(body).path("previousLyrics").asText());
            assertEquals(1, fixture.requests.size());
        }
        for (Map<String, Object> response : List.of(Map.<String, Object>of("2", "one"), Map.<String, Object>of("2", "one", "6", "wrong position"),
                Map.<String, Object>of("2", 42, "5", "two"), Map.<String, Object>of("2", "x".repeat(5001), "5", "two"))) {
            try (var fixture = new Fixture(ok(response))) {
                assertEquals("LYRICS_STRUCTURE_MISMATCH", assertThrows(DomainException.class, () -> fixture.writer("").repairSections(repair)).code());
            }
        }
    }

    @Test void generationRefinementAndRepairEachReserveQuotaAndReportActualUsage() throws Exception {
        try (var fixture = new Fixture(ok(song()), ok(REFINED), ok(Map.of("2", "one", "5", "two")))) {
            var estimates = new ArrayList<Long>(); var reported = new ArrayList<Long>();
            try (var ignored = AiModelUsage.open((provider, endpoint, estimate) -> {
                assertEquals(fixture.endpoint(), endpoint);
                estimates.add(estimate);
                return reported::add;
            })) {
                fixture.writer("").write(WORK, "zh-CN");
                fixture.writer("").repairSections(repair());
            }
            assertEquals(3, estimates.size());
            assertTrue(estimates.get(0) > 8000); assertTrue(estimates.get(1) > 8000); assertTrue(estimates.get(2) > 4000);
            assertEquals(List.of(11L, 11L, 11L), reported);
            assertEquals(3, fixture.requests.size());
        }
    }

    @Test void sectionRepairRespectsItsPhaseWindowAndTheCallersShorterBudget() throws Exception {
        var client = mock(HttpClient.class);
        var completed = response(completed(Map.of("2", "one", "5", "two")));
        var requests = new ArrayList<HttpRequest>();
        when(client.<String>send(any(), any())).thenAnswer(call -> { requests.add(call.getArgument(0)); return completed; });
        var writer = new BytePlusLyricsWriter("offline-key", "", BytePlusLyricsWriter.CHAT_ENDPOINT, client);
        writer.repairSections(repair());
        try (var ignored = LyricsRequestBudget.enter(Duration.ofSeconds(10))) { writer.repairSections(repair()); }
        assertTrue(requests.get(0).timeout().orElseThrow().compareTo(Duration.ofSeconds(25)) <= 0);
        assertTrue(requests.get(1).timeout().orElseThrow().compareTo(Duration.ofSeconds(10)) <= 0);
    }

    @ParameterizedTest @ValueSource(ints = {401, 408, 429, 500, 504})
    void failedSectionRepairKeepsTheSharedErrorContract(int status) throws Exception {
        try (var fixture = new Fixture(new Reply(status, "private-provider-detail offline-key"))) {
            var failure = assertThrows(DomainException.class, () -> fixture.writer("").repairSections(repair()));
            safeFailure(failure, status == 408 || status == 504 ? "LYRICS_PROVIDER_TIMEOUT"
                : status >= 500 ? "LYRICS_PROVIDER_NETWORK_ERROR" : "LYRICS_STRUCTURE_MISMATCH");
            assertEquals(1, fixture.requests.size());
        }
    }

    @Test void exhaustedQuotaPreventsDispatchAndCannotReturnAnUnreviewedDraft() throws Exception {
        for (int allowed : List.of(0, 1)) {
            try (var fixture = new Fixture(ok(song()), ok(REFINED))) {
                var reservations = new AtomicInteger();
                try (var ignored = AiModelUsage.open((provider, endpoint, estimate) -> {
                    if (reservations.getAndIncrement() >= allowed) throw new DomainException("MODEL_BUDGET_EXHAUSTED", "budget exhausted");
                    return value -> {};
                })) {
                    assertEquals(allowed == 0 ? "MODEL_BUDGET_EXHAUSTED" : "LYRICS_QUALITY_UNVERIFIED",
                        assertThrows(DomainException.class, () -> fixture.writer("").write(WORK, "zh-CN")).code());
                }
                assertEquals(allowed, fixture.requests.size());
            }
        }
    }

    @Test void durableJournalCanReplayAllPhasesWithoutNetworkOrDuplicateQuotaReservation() {
        var client = mock(HttpClient.class);
        var phases = List.of(completed(song()), completed(REFINED), completed(Map.of("2", "one", "5", "two")));
        var calls = new AtomicInteger();
        var journal = new LyricsWireJournal() {
            public LongConsumer reserve(String provider, URI endpoint, long estimate) { throw new AssertionError("Replay must not reserve again"); }
            public Reply exchange(URI endpoint, String request, Transmission network) {
                assertEquals(BytePlusLyricsWriter.CHAT_ENDPOINT, endpoint);
                assertEquals("disabled", JSON.readTree(request).path("thinking").path("type").asText());
                return new Reply(200, phases.get(calls.getAndIncrement()), "already-committed", null);
            }
        };
        var writer = new BytePlusLyricsWriter("offline-key", "", BytePlusLyricsWriter.CHAT_ENDPOINT, client);
        try (var ignored = AiModelUsage.open(journal)) {
            assertEquals(REFINED, writer.write(WORK, "zh-CN").lyrics());
            assertEquals(Map.of(2, "one", 5, "two"), writer.repairSections(repair()));
        }
        assertEquals(3, calls.get());
        verifyNoInteractions(client);
    }

    @Test void generationAndRefinementShareTheCallersRemainingDeadline() throws Exception {
        var client = mock(HttpClient.class); var sent = new ArrayList<HttpRequest>();
        when(client.<String>send(any(), any())).thenAnswer(call -> {
            sent.add(call.getArgument(0));
            return response(sent.size() == 1 ? completed(song()) : completed(REFINED));
        });
        var writer = new BytePlusLyricsWriter("offline-key", "", BytePlusLyricsWriter.CHAT_ENDPOINT, client);
        try (var ignored = LyricsRequestBudget.enter(Duration.ofSeconds(40))) { writer.write(WORK, "zh-CN"); }
        assertEquals(2, sent.size());
        assertTrue(sent.get(0).timeout().orElseThrow().compareTo(Duration.ofSeconds(40)) <= 0);
        assertTrue(sent.get(1).timeout().orElseThrow().compareTo(sent.get(0).timeout().orElseThrow()) < 0);
        assertEquals(BytePlusLyricsWriter.CHAT_ENDPOINT, sent.get(0).uri());
    }

    @Test void cancellationAfterGenerationCannotStartRefinementOrDeliverTheFirstDraft() throws Exception {
        var client = mock(HttpClient.class);
        try (var scope = new AgentRequestScope(Duration.ofSeconds(5), 65536).enter()) {
            when(client.<String>send(any(), any())).thenAnswer(call -> { scope.cancel(); return response(completed(song())); });
            var writer = new BytePlusLyricsWriter("offline-key", "", BytePlusLyricsWriter.CHAT_ENDPOINT, client);
            assertEquals("LYRICS_QUALITY_UNVERIFIED", assertThrows(DomainException.class, () -> writer.write(WORK, "zh-CN")).code());
            verify(client, times(1)).send(any(), any());
        }
    }

    @Test void networkTimeoutAndInterruptionRetainSafeDistinctErrorsInBothPhases() throws Exception {
        for (boolean editorial : List.of(false, true)) {
            for (Exception problem : List.of(new HttpTimeoutException("private transport detail"), new IOException("private network detail"), new InterruptedException("private interrupt"))) {
                var client = mock(HttpClient.class);
                var initial = response(completed(song()));
                if (editorial) when(client.<String>send(any(), any())).thenReturn(initial).thenThrow(problem);
                else when(client.<String>send(any(), any())).thenThrow(problem);
                var writer = new BytePlusLyricsWriter("offline-key", "", BytePlusLyricsWriter.CHAT_ENDPOINT, client);
                try {
                    var error = assertThrows(DomainException.class, () -> writer.write(WORK, "zh-CN"));
                    safeFailure(error, problem instanceof HttpTimeoutException ? "LYRICS_PROVIDER_TIMEOUT"
                        : problem instanceof InterruptedException ? "LYRICS_REQUEST_INTERRUPTED" : "LYRICS_PROVIDER_NETWORK_ERROR");
                    assertEquals(problem instanceof InterruptedException, Thread.currentThread().isInterrupted());
                    verify(client, times(editorial ? 2 : 1)).send(any(), any());
                } finally { Thread.interrupted(); }
            }
        }
    }

    @Test void onlyAPreBodyConnectionFailureMayRetryTheSameProviderOnce() throws Exception {
        var client = mock(HttpClient.class);
        var initial = response(completed(song()));
        var editorial = response(completed(REFINED));
        when(client.<String>send(any(), any())).thenThrow(new ConnectException()).thenReturn(initial, editorial);
        var writer = new BytePlusLyricsWriter("offline-key", "", BytePlusLyricsWriter.CHAT_ENDPOINT, client);
        assertEquals(REFINED, writer.write(WORK, "zh-CN").lyrics());
        verify(client, times(3)).send(any(), any());
        reset(client);
        doAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
                public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) { subscription.cancel(); }
                public void onNext(java.nio.ByteBuffer value) {}
                public void onError(Throwable failure) {}
                public void onComplete() {}
            });
            throw new ConnectException("private connection detail");
        }).when(client).send(any(), any());
        safeFailure(assertThrows(DomainException.class, () -> writer.write(WORK, "zh-CN")), "LYRICS_PROVIDER_NETWORK_ERROR");
        verify(client, times(1)).send(any(), any());
    }

    @Test void absentKeysNeverDispatchAndProxyConfigurationDoesNotAcceptCredentialsOrExtraUrlParts() {
        var client = mock(HttpClient.class);
        for (String key : new String[] {null, " "}) {
            var writer = new BytePlusLyricsWriter(key, null, BytePlusLyricsWriter.CHAT_ENDPOINT, client);
            assertFalse(writer.isConfigured());
            assertEquals("BYTEPLUS", writer.source());
            assertEquals("LYRICS_PROVIDER_UNAVAILABLE", assertThrows(DomainException.class, () -> writer.write(WORK, "en")).code());
            assertEquals("LYRICS_PROVIDER_UNAVAILABLE", assertThrows(DomainException.class, () -> writer.repairSections(repair())).code());
        }
        verifyNoInteractions(client);
        assertTrue(new BytePlusLyricsWriter("offline-key", "", "http://127.0.0.1:3128").isConfigured());
        for (String proxy : List.of("https://127.0.0.1:3128", "http://name:secret@127.0.0.1:3128", "http://127.0.0.1:3128/path", "http://127.0.0.1:3128?secret=value")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> new BytePlusLyricsWriter("offline-key", "", proxy));
            assertFalse(failure.getMessage().contains("secret"));
        }
    }

    private static LyricsWriter.SectionRepair repair() {
        return new LyricsWriter.SectionRepair(WORK, "en", "Keep the story", "previous text",
            new LyricsWriter.Draft("Original title", "[Verse]\nKeep these lyrics", null, "BYTEPLUS"), Map.of(2, "Chorus", 5, "Chorus"));
    }
    private static JsonNode material(JsonNode body) { return JSON.readTree(body.path("messages").path(1).path("content").asText()); }
    private static JsonNode schemaInPrompt(JsonNode body) {
        String system = body.path("messages").path(0).path("content").asText();
        String marker = "\nJSON Schema:\n";
        int offset = system.lastIndexOf(marker);
        assertTrue(offset > 0, "The output contract must be in the prompt instead of relying on response_format");
        return JSON.readTree(system.substring(offset + marker.length()));
    }
    private static void safeFailure(DomainException failure, String expected) {
        assertEquals(expected, failure.code());
        assertFalse(failure.getMessage().contains("private"));
        assertFalse(failure.getMessage().contains("offline-key"));
    }
    private static void assertGenerationFailure(String body, String code) throws Exception {
        try (var fixture = new Fixture(new Reply(200, body))) {
            safeFailure(assertThrows(DomainException.class, () -> revise(fixture.writer(""))), code);
            assertEquals(1, fixture.requests.size());
        }
    }
    private static void assertReviewFailure(Reply reply, String code) throws Exception {
        try (var fixture = new Fixture(ok(song()), reply)) {
            safeFailure(assertThrows(DomainException.class, () -> fixture.writer("").write(WORK, "zh-CN")), code);
            assertEquals(2, fixture.requests.size());
        }
    }
    @SuppressWarnings("unchecked") private static HttpResponse<String> response(String body) {
        var response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(body);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        return response;
    }
    private record Reply(int status, String body) {}
    private record Sent(JsonNode body, String authorization, String path, String method) {}
    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final List<Sent> requests = new CopyOnWriteArrayList<>();
        Fixture(Reply... replies) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v3/chat/completions", exchange -> {
                int index = requests.size();
                requests.add(new Sent(JSON.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)),
                    exchange.getRequestHeaders().getFirst("Authorization"), exchange.getRequestURI().getPath(), exchange.getRequestMethod()));
                var reply = index < replies.length ? replies[index] : new Reply(500, "unexpected extra request");
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
                exchange.close();
            });
            server.start();
        }
        URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v3/chat/completions"); }
        BytePlusLyricsWriter writer(String model) { return new BytePlusLyricsWriter(" offline-key ", model, endpoint(), HttpClient.newHttpClient()); }
        public void close() { server.stop(0); }
    }
}
