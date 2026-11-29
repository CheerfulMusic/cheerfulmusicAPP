package com.qingfeng.music.server.observability;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.boot.web.servlet.FilterRegistrationBean;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="qingfeng.observability.enabled",havingValue="true")
@Profile({"mysql","test","observability-isolation"})
public class ObservabilityConfiguration {
    @Bean @org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
    DiagnosticAuthorizations diagnosticAuthorizations(JdbcTemplate jdbc,PlatformTransactionManager manager,org.springframework.core.env.Environment env)throws java.sql.SQLException{
        if(!"2.23.0".equals(System.getProperty("qingfeng.otel.extension")))throw new IllegalStateException("Approved diagnostic agent extension is required");
        if(env.acceptsProfiles(org.springframework.core.env.Profiles.of("observability-isolation"))){
            if(!env.getRequiredProperty("spring.datasource.url").contains("/qf_observability_isolation?"))throw new IllegalStateException("Isolation schema guard failed");
            if(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='diagnostic_authorization'",Integer.class)==0){
                try(var connection=jdbc.getDataSource().getConnection()){org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,new org.springframework.core.io.ClassPathResource("db/observability/V1__diagnostic_control_metadata.sql"));}
            }
            if(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='diagnostic_task_context' AND column_name='attempts'",Integer.class)==0)jdbc.execute("ALTER TABLE diagnostic_task_context ADD attempts INTEGER NOT NULL DEFAULT 0");
            if(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='diagnostic_authorization' AND index_name='uq_diagnostic_token_hash'",Integer.class)==0)jdbc.execute("ALTER TABLE diagnostic_authorization ADD UNIQUE INDEX uq_diagnostic_token_hash(token_hash)");
        }
        jdbc.queryForList("SELECT subject_id FROM diagnostic_authorization WHERE 1=0");
        jdbc.queryForList("SELECT task_id,attempts FROM diagnostic_task_context WHERE 1=0");
        return new DiagnosticAuthorizations(jdbc,new TransactionTemplate(manager));
    }
    @Bean DiagnosticRequestFilter diagnosticRequestFilter(DiagnosticAuthorizations grants){return new DiagnosticRequestFilter(grants);}
    @Bean FilterRegistrationBean<DiagnosticRequestFilter> diagnosticFilterRegistration(DiagnosticRequestFilter filter){var registration=new FilterRegistrationBean<>(filter);registration.setEnabled(false);return registration;}
    @Bean StandardQuickObservation standardQuickObservation(DiagnosticAuthorizations grants){return new StandardQuickObservation(grants);}
    @Bean DiagnosticStages diagnosticStages(){return new DiagnosticStages();}
    @Bean ApiMetricsFilter apiMetricsFilter(){return new ApiMetricsFilter();}
    @Bean DiagnosticStages.SqlIdentifier diagnosticSqlIdentifier(){return new DiagnosticStages.SqlIdentifier();}
    @Bean ObservationSearch observationSearch(org.springframework.core.env.Environment env){return new ObservationSearch(env.getRequiredProperty("qingfeng.observability.search.endpoint"),env.getProperty("qingfeng.observability.search.username",""),env.getProperty("qingfeng.observability.search.password",""),env.acceptsProfiles(org.springframework.core.env.Profiles.of("observability-isolation")),env.getRequiredProperty("qingfeng.observability.service"),env.getRequiredProperty("qingfeng.observability.environment"));}
    @Bean ObservationBackend observationBackend(DiagnosticAuthorizations grants,ObservationSearch search){return new ObservationBackend(grants,search);}
    @Bean ObservationMetrics observationMetrics(org.springframework.core.env.Environment env){return new ObservationMetrics(
        env.getRequiredProperty("qingfeng.observability.metrics.endpoint"),env.getProperty("qingfeng.observability.metrics.username",""),env.getProperty("qingfeng.observability.metrics.password",""),
        env.getRequiredProperty("qingfeng.observability.service"),env.getRequiredProperty("qingfeng.observability.environment"),env.acceptsProfiles(org.springframework.core.env.Profiles.of("observability-isolation")));}
    @Bean DiagnosticRetention diagnosticRetention(DiagnosticAuthorizations grants,ObservationSearch search){return new DiagnosticRetention(grants,search);}
}
