package com.qingfeng.music.server.observability;

import io.opentelemetry.api.baggage.Baggage;
import jakarta.servlet.http.*;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.*;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.*;
import org.springframework.web.servlet.config.annotation.*;

/** Selected MVC and mapper boundaries; no reflective profiling of every business method. */
public final class DiagnosticStages implements WebMvcConfigurer {
    private static final String SCOPE=DiagnosticStages.class.getName();
    @Override public void addInterceptors(InterceptorRegistry registry){registry.addInterceptor(new AsyncHandlerInterceptor(){
        @Override public boolean preHandle(HttpServletRequest req,HttpServletResponse res,Object handler){
            if(DiagnosticScope.subject()!=null && handler instanceof HandlerMethod method)
                req.setAttribute(SCOPE,DiagnosticScope.stage(method.getBeanType().getSimpleName()+"."+method.getMethod().getName()));
            return true;
        }
        private void close(HttpServletRequest req){Object value=req.getAttribute(SCOPE);req.removeAttribute(SCOPE);if(value instanceof DiagnosticScope scope)scope.close();}
        @Override public void afterCompletion(HttpServletRequest req,HttpServletResponse res,Object handler,Exception e){if((e!=null||res.getStatus()>=500)&&req.getAttribute(SCOPE) instanceof DiagnosticScope scope)scope.failed();close(req);}
        @Override public void afterConcurrentHandlingStarted(HttpServletRequest req,HttpServletResponse res,Object handler){close(req);}
    });}
    @Intercepts({@Signature(type=Executor.class,method="update",args={MappedStatement.class,Object.class}),
        @Signature(type=Executor.class,method="query",args={MappedStatement.class,Object.class,RowBounds.class,ResultHandler.class})})
    public static final class SqlIdentifier implements Interceptor {
        @Override public Object intercept(Invocation invocation)throws Throwable{
            if(DiagnosticScope.subject()==null)return invocation.proceed();
            String id=((MappedStatement)invocation.getArgs()[0]).getId();
            try(var baggage=Baggage.current().toBuilder().put("qf.sql.id",id).build().makeCurrent();var stage=DiagnosticScope.stage(id)){
                io.opentelemetry.api.trace.Span.current().setAttribute("qf.sql.id",id);
                try{return invocation.proceed();}catch(Throwable failure){stage.failed();throw failure;}
            }
        }
    }
}
