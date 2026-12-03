package com.qingfeng.music.server.operations;

import com.qingfeng.music.cover.application.CoverFileStore;
import com.qingfeng.music.infrastructure.persistence.operations.JdbcEditorialRepository;
import com.qingfeng.music.operations.EditorialService;
import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.payment.PaymentOperationsView;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.server.web.MediaCdnSigner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
class OperationsConfiguration {
    @Bean OperationsSessionPolicy operationsSessionPolicy(Environment env) {
        return new OperationsSessionPolicy(Clock.systemUTC(),
                Duration.ofHours(env.getProperty("qingfeng.operations.session.idle-hours", Long.class, 8L)),
                Duration.ofHours(env.getProperty("qingfeng.operations.session.maximum-hours", Long.class, 24L)));
    }

    @Bean @Order(0)
    SecurityFilterChain operationsSecurity(HttpSecurity http, ObjectProvider<ClientRegistrationRepository> registrations,
                                           ObjectProvider<LocalOperationsLogin> localLogins,
                                           ObjectProvider<StaffPasswords> staffPasswords,
                                           OperationsSessionPolicy sessions)
            throws Exception {
        var passwords = staffPasswords.getIfAvailable();
        var local = passwords == null ? localLogins.getIfAvailable() : null;
        http.securityMatcher("/api/admin/**")
                .addFilterAfter(sessions.filter(), AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(HttpMethod.GET, OperationsLoginEntry.PATH, "/api/admin/auth/start/operations",
                            "/api/admin/auth/callback/operations").permitAll();
                    if (passwords != null) auth.requestMatchers(StaffPasswords.PATH).permitAll();
                    if (local != null) auth.requestMatchers(LocalOperationsLogin.PATH).permitAll();
                    auth.anyRequest().authenticated();
                })
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, error) -> response.setStatus(401)))
                .requestCache(AbstractHttpConfigurer::disable)
                .logout(logout -> logout.logoutUrl("/api/admin/auth/logout")
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler()));
        var clients = registrations.getIfAvailable();
        if (clients != null && clients.findByRegistrationId("operations") != null) {
            http.oauth2Login(login -> login
                    .clientRegistrationRepository(id -> "operations".equals(id) ? clients.findByRegistrationId(id) : null)
                    .authorizationEndpoint(endpoint -> endpoint.baseUri("/api/admin/auth/start"))
                    .redirectionEndpoint(endpoint -> endpoint.baseUri("/api/admin/auth/callback/*"))
                    .successHandler(sessions.loginSuccess())
                    .failureHandler((request, response, error) -> response.sendRedirect("/?signIn=failed")));
        }
        if (passwords != null) {
            http.addFilterBefore(passwords.guard(), UsernamePasswordAuthenticationFilter.class)
                    .authenticationProvider(passwords.provider())
                    .formLogin(form -> form.loginPage(StaffPasswords.PATH)
                            .loginProcessingUrl(StaffPasswords.PATH)
                            .successHandler(sessions.loginSuccess())
                            .failureUrl(StaffPasswords.PATH + "?error=true"));
        }
        if (local != null) {
            http.addFilterBefore(local.guard(), UsernamePasswordAuthenticationFilter.class)
                    .authenticationProvider(local.provider())
                    .formLogin(form -> form.loginPage(LocalOperationsLogin.PATH)
                            .loginProcessingUrl(LocalOperationsLogin.PATH)
                            .successHandler(sessions.loginSuccess())
                            .failureUrl(LocalOperationsLogin.PATH + "?error=true"));
        }
        return http.build();
    }

    @Bean PaymentOperationsView paymentOperationsView(JdbcTemplate jdbc) { return new PaymentOperationsView(jdbc); }


    @Bean
    @ConditionalOnProperty(name = "qingfeng.operations.employee-login.enabled", havingValue = "true")
    StaffPasswords staffPasswords(JdbcTemplate jdbc) { return new StaffPasswords(jdbc); }

    @Bean OpsRbac opsRbac(JdbcTemplate jdbc, TransactionTemplate transactions, tools.jackson.databind.ObjectMapper json,
                         Environment env, ObjectProvider<StaffPasswords> passwords) {
        return new OpsRbac(jdbc, transactions, json, env.getProperty("qingfeng.operations.rbac.bootstrap-staff-id", "").strip(),
                passwords.getIfAvailable());
    }
    @Bean OpsStaff opsStaff(JdbcTemplate jdbc, OpsRbac rbac, ObjectProvider<StaffPasswords> passwords) {
        return new OpsStaff(jdbc, rbac, passwords.getIfAvailable());
    }
    @Bean OperationsCatalog operationsCatalog(ArtistProfileService artists, Optional<EditorialUploads> uploads) {
        return new OperationsCatalog(artists, uploads);
    }
    @Bean
    @ConditionalOnProperty(name = "qingfeng.operations.uploads.enabled", havingValue = "true")
    EditorialUploads editorialUploads(JdbcTemplate jdbc, MediaFileStore files, CoverFileStore covers, MediaCdnSigner cdn, Environment env) {
        return new EditorialUploads(jdbc, files, covers, cdn,
                Path.of(env.getProperty("qingfeng.media.staging-directory", "./data/staging")),
                env.getProperty("qingfeng.video.ffmpeg", "ffmpeg"));
    }

    @Bean EditorialService editorialService(JdbcTemplate jdbc, TransactionTemplate transactions, OperationsCatalog catalog) {
        return new EditorialService(new JdbcEditorialRepository(jdbc, transactions), catalog, Clock.systemUTC());
    }
}
