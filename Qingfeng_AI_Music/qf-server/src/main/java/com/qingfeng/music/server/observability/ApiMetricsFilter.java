package com.qingfeng.music.server.observability;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.Attributes;

/** Unsampled, anonymous API metrics, including security rejection and asynchronous completion. */
@Order(Ordered.HIGHEST_PRECEDENCE+10)
public final class ApiMetricsFilter extends OncePerRequestFilter {
    private static final java.util.Set<String> METHODS=java.util.Set.of("GET","HEAD","POST","PUT","PATCH","DELETE","OPTIONS","TRACE","CONNECT");
    private final io.opentelemetry.api.metrics.LongCounter starts=GlobalOpenTelemetry.getMeter("qingfeng.api").counterBuilder("qingfeng.api.started").build();
    private final io.opentelemetry.api.metrics.LongCounter completions=GlobalOpenTelemetry.getMeter("qingfeng.api").counterBuilder("qingfeng.api.completed").build();
    private final io.opentelemetry.api.metrics.DoubleHistogram durations=GlobalOpenTelemetry.getMeter("qingfeng.api").histogramBuilder("qingfeng.api.duration").setUnit("s").build();
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws ServletException,IOException{
        if(!request.getRequestURI().startsWith("/api/")||request.getRequestURI().startsWith("/api/app/analytics/trace")){chain.doFilter(request,response);return;}
        starts.add(1);long started=System.nanoTime();var done=new AtomicBoolean();
        java.util.function.IntConsumer record=status->{
            if(!done.compareAndSet(false,true))return;
            Object pattern=request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            String route=pattern==null?"unmatched":pattern.toString();if(route.length()>200)route="unmatched";
            var attrs=Attributes.builder().put("route",route).put("status",Integer.toString(status)).put("method",METHODS.contains(request.getMethod())?request.getMethod():"OTHER").build();
            completions.add(1,attrs);durations.record((System.nanoTime()-started)/1e9,attrs);
        };
        try{chain.doFilter(request,response);}
        catch(IOException|ServletException|RuntimeException e){record.accept(500);throw e;}
        finally{
            if(request.isAsyncStarted()&&!done.get())try{request.getAsyncContext().addListener(new AsyncListener(){
                public void onComplete(AsyncEvent e){record.accept(response.getStatus());}
                public void onTimeout(AsyncEvent e){record.accept(504);}
                public void onError(AsyncEvent e){record.accept(500);}
                public void onStartAsync(AsyncEvent e){e.getAsyncContext().addListener(this);}
            });}catch(IllegalStateException completed){record.accept(response.getStatus());}
            else record.accept(response.getStatus());
        }
    }
}
