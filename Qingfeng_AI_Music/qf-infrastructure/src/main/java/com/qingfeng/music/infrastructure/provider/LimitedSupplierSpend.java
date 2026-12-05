package com.qingfeng.music.infrastructure.provider;

import com.qingfeng.music.common.exception.DomainException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import tools.jackson.databind.ObjectMapper;

/** A process-wide wire gate shared by sync calls and all worker pools. Each process debits the same writer. */
public final class LimitedSupplierSpend {
    public static final String LIMIT = "SUPPLIER_DAILY_SPEND_LIMIT";
    public static final String UNAVAILABLE = "SUPPLIER_SPEND_UNAVAILABLE";
    public static final String CLOSED = "SUPPLIER_ROUTE_PAUSED";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicReference<IntConsumer> CURRENT = new AtomicReference<>();

    private LimitedSupplierSpend() {}

    public static AutoCloseable install(IntConsumer reserveCents) {
        if (!CURRENT.compareAndSet(null, reserveCents)) throw new IllegalStateException("Duplicate limited spend gate");
        return () -> CURRENT.compareAndSet(reserveCents, null);
    }

    private static IntConsumer active() {
        var gate = CURRENT.get();
        if (gate == null && Boolean.parseBoolean(System.getenv("QF_SINGER_LIMITED")))
            throw new DomainException(CLOSED, "供应商额度服务尚未就绪。");
        return gate;
    }

    private static void reserve(IntConsumer gate, int cents) {
        try { gate.accept(cents); }
        catch (DomainException paused) { throw paused; }
        catch (RuntimeException unavailable) {
            throw new DomainException(UNAVAILABLE, "暂时无法核准供应商额度。");
        }
    }

    public static boolean enabled() { return active() != null; }

    public static void unlisted() {
        if (active() != null) throw new DomainException(CLOSED, "限量开放期间此模型操作已暂停。");
    }

    static void music(String model, String serialized) {
        var gate = active();
        if (gate == null) return;
        var request = JSON.readTree(serialized);
        if (!"V6".equals(model) || !"ai-music-api/generate".equals(request.path("model").asText())
                || !model.equals(request.path("input").path("model").asText()))
            throw new DomainException(CLOSED, "限量开放期间只受理 V6 整首歌曲。");
        reserve(gate, 6);
    }

    // The Responses API otherwise inherits the project tier, which can have different rates.
    static String wireText(URI endpoint, String serialized) {
        if (active() == null || !URI.create("https://api.openai.com/v1/responses").equals(endpoint)) return serialized;
        var request = JSON.readTree(serialized);
        if (!(request instanceof tools.jackson.databind.node.ObjectNode object)
                || (request.has("service_tier") && !"default".equals(request.path("service_tier").asText())))
            throw new DomainException(CLOSED, "限量写词使用标准服务档位。");
        object.put("service_tier","default");
        return JSON.writeValueAsString(object);
    }

    static void text(URI endpoint, String serialized) {
        var gate = active();
        if (gate == null) return;
        if (!URI.create("https://api.openai.com/v1/responses").equals(endpoint)
                || serialized.getBytes(StandardCharsets.UTF_8).length > 65536)
            throw new DomainException(CLOSED, "本次模型请求超出限量开放范围。");
        var request = JSON.readTree(serialized);
        long output = request.path("max_output_tokens").asLong(-1);
        var input = request.path("input");
        if (!input.isArray() || input.size() != 1 || !input.get(0).path("content").isString()
                || !"gpt-6.1-sol".equals(request.path("model").asText()) || output < 1 || output > 8000
                || request.has("tools") || !"default".equals(request.path("service_tier").asText())
                || request.has("previous_response_id"))
            throw new DomainException(CLOSED, "本次模型或上下文超出限量开放范围。");
        // 64 KiB of serialized text, room for envelope tokens, and <=8K output, at public standard-tier prices.
        reserve(gate, 30);
    }
}
