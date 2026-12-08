package com.secreate.emulator.management.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * Серверная защита управляющего API консоли владельца.
 *
 * Цепочка распространяется только на /management/api/**, поэтому внешний
 * приём (/external-api/**), actuator и статическая консоль этими правилами
 * не блокируются: внешний контур защищает отдельная сервисная аутентификация
 * (X-Service-Token), а консоль раздаётся без сессии. CSRF осознанно отключён:
 * консоль одноисточниковая, cookie сессии HttpOnly + SameSite=Strict.
 */
@Configuration
public class OwnerSecurityConfig {

    @Bean
    @Order(1)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityFilterChain managementApiSecurityFilterChain(
            HttpSecurity http,
            ManagementAuthenticationEntryPoint entryPoint,
            ManagementAccessDeniedHandler accessDeniedHandler,
            SecurityContextRepository securityContextRepository) throws Exception {
        http
                .securityMatcher("/management/api/**")
                .securityContext(context -> context.securityContextRepository(securityContextRepository))
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/management/api/auth/login", "/management/api/auth/logout")
                        .permitAll()
                        .anyRequest().hasRole("OWNER"))
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)
                        .sessionFixation(fixation -> fixation.changeSessionId()))
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .logout(logout -> logout.disable());
        return http.build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    SecurityContextRepository ownerSecurityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    SessionAuthenticationStrategy ownerSessionAuthenticationStrategy() {
        return new ChangeSessionIdAuthenticationStrategy();
    }
}
