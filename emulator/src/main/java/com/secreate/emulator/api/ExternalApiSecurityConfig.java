package com.secreate.emulator.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Серверная защита внешнего контура /external-api/**. Цепочка распространяется
 * только на этот контур и не блокирует управляющий API консоли, actuator и
 * статическую консоль (их защищает отдельная конфигурация). Сессии не
 * используются: аутентификация — только заголовком X-Service-Token.
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ExternalApiSecurityConfig {

    @Bean
    @Order(0)
    SecurityFilterChain externalApiSecurityFilterChain(HttpSecurity http,
                                                       ServiceTokenAuthFilter serviceTokenAuthFilter,
                                                       ServiceTokenEntryPoint entryPoint) throws Exception {
        http
                .securityMatcher("/external-api/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().authenticated())
                .addFilterBefore(serviceTokenAuthFilter, UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(handling -> handling.authenticationEntryPoint(entryPoint));
        return http.build();
    }

    @Bean
    ServiceTokenEntryPoint serviceTokenEntryPoint(ObjectMapper objectMapper) {
        return new ServiceTokenEntryPoint(objectMapper);
    }

    @Bean
    ServiceTokenAuthFilter serviceTokenAuthFilter(
            @Value("${EMULATOR_SERVICE_TOKEN:secreate-local-service-token}") String serviceToken,
            ServiceTokenEntryPoint entryPoint) {
        return new ServiceTokenAuthFilter(serviceToken, entryPoint);
    }

    @Bean
    FilterRegistrationBean<ServiceTokenAuthFilter> serviceTokenAuthFilterRegistration(
            ServiceTokenAuthFilter filter) {
        FilterRegistrationBean<ServiceTokenAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
