package com.secreate.backend.security;

import com.secreate.backend.security.api.JsonAccessDeniedHandler;
import com.secreate.backend.security.api.JsonAuthenticationEntryPoint;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

import static org.springframework.http.HttpMethod.DELETE;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.PATCH;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpMethod.PUT;
import static org.springframework.security.web.util.matcher.AntPathRequestMatcher.antMatcher;

/**
 * Централизованная серверная матрица доступа основного API по x-allowed-roles
 * контракта docs/contracts/main-api.openapi.yaml. Правила объявлены для всех
 * путей и методов контракта, включая ещё не реализованные endpoint: пока у них
 * нет контроллеров, авторизованные роли получают 404, неавторизованные — 401,
 * запрещённые роли — 403. Анонимные защищённые запросы отклоняются с 401.
 *
 * CSRF отключён осознанно: API сессионно-JSON, cookie SECREATE_SESSION имеет
 * SameSite=Strict, поэтому кросс-сайт запросы приходят без сессии и получают
 * 401; классических форм и изменяющих GET-ссылок в API нет (обоснование —
 * в профильных тестах пакета WP-02-01).
 *
 * /management/api/ — консоль владельца эмулятора: внутренняя сессия
 * SECREATE_SESSION не даёт на неё прав (denyAll).
 *
 * POST /api/integration/results — технический callback внешнего сервиса:
 * доступ по сервисному токену X-Service-Token (ServiceTokenAuthFilter, роль
 * EXTERNAL_SERVICE), браузерная сессия на этот путь прав не даёт.
 *
 * Завершающее правило матрицы: любой POST/PUT/PATCH/DELETE вне явно
 * перечисленных разрешённых endpoint отклоняется (denyAll) для всех ролей
 * независимо от наличия контроллера, поэтому руководитель остаётся read-only
 * даже при появлении новых изменяющих endpoint.
 */
@Configuration
@EnableWebSecurity
@EnableScheduling
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SessionAuthFilter sessionAuthFilter,
            ServiceTokenAuthFilter serviceTokenAuthFilter,
            JsonAuthenticationEntryPoint authenticationEntryPoint,
            JsonAccessDeniedHandler accessDeniedHandler) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> cors.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(sessionAuthFilter, AuthorizationFilter.class)
                .addFilterAfter(serviceTokenAuthFilter, SessionAuthFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(antMatcher(GET, "/actuator/health"),
                                antMatcher(GET, "/actuator/health/**")).permitAll()
                        .requestMatchers(antMatcher(POST, "/api/auth/login")).permitAll()
                        .requestMatchers(antMatcher("/management/api/**")).denyAll()
                        .requestMatchers(antMatcher(POST, "/api/auth/logout"))
                                .hasAnyRole("INITIATOR", "OPERATOR", "MANAGER")
                        .requestMatchers(antMatcher(GET, "/api/me"))
                                .hasAnyRole("INITIATOR", "OPERATOR", "MANAGER")
                        .requestMatchers(antMatcher(GET, "/api/tasks"),
                                antMatcher(GET, "/api/tasks/*"),
                                antMatcher(GET, "/api/tasks/*/history"))
                                .hasAnyRole("INITIATOR", "MANAGER")
                        .requestMatchers(antMatcher(POST, "/api/tasks")).hasRole("INITIATOR")
                        .requestMatchers(antMatcher(GET, "/api/reports/**"))
                                .hasAnyRole("INITIATOR", "OPERATOR", "MANAGER")
                        .requestMatchers(antMatcher(GET, "/api/dashboard")).hasRole("MANAGER")
                        .requestMatchers(antMatcher(GET, "/api/operator/tasks"),
                                antMatcher(GET, "/api/operator/tasks/*"),
                                antMatcher(GET, "/api/operator/tasks/*/operations"),
                                antMatcher(GET, "/api/operator/tasks/*/results"))
                                .hasRole("OPERATOR")
                        .requestMatchers(antMatcher(POST, "/api/operator/tasks/*/retry"),
                                antMatcher(POST, "/api/operator/tasks/*/manual-close"),
                                antMatcher(POST, "/api/operator/reconciliation/run"))
                                .hasRole("OPERATOR")
                        .requestMatchers(antMatcher(GET, "/api/operator/reconciliation/runs"))
                                .hasAnyRole("OPERATOR", "MANAGER")
                        .requestMatchers(antMatcher(GET, "/api/operator/inbound-errors"),
                                antMatcher(GET, "/api/operator/inbound-errors/*"))
                                .hasAnyRole("OPERATOR", "MANAGER")
                        .requestMatchers(antMatcher(POST, "/api/operator/inbound-errors/*/reprocess"),
                                antMatcher(POST, "/api/operator/inbound-errors/*/resolve"))
                                .hasRole("OPERATOR")
                        .requestMatchers(antMatcher(GET, "/api/external-service/**"))
                                .hasAnyRole("OPERATOR", "MANAGER")
                        .requestMatchers(antMatcher(POST, "/api/integration/results"))
                                .hasRole("EXTERNAL_SERVICE")
                        // Матрица запрещённых действий: любой изменяющий метод вне
                        // явно разрешённых выше endpoint (login/logout, создание
                        // INITIATOR, операторские действия, технический callback)
                        // отклоняется для всех ролей, даже если позже появится
                        // новый контроллер. Для руководителя это гарантирует
                        // read-only: единственный разрешённый POST — logout.
                        // Анонимный запрос получает 401, аутентифицированный — 403.
                        .requestMatchers(antMatcher(POST, "/**"),
                                antMatcher(PUT, "/**"),
                                antMatcher(PATCH, "/**"),
                                antMatcher(DELETE, "/**"))
                                .denyAll()
                        .anyRequest().authenticated())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
        return http.build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * Фильтр применяется только внутри цепочки Spring Security; автоматическая
     * регистрация в контейнере сервлета отключена, чтобы сессия не разрешалась
     * дважды за один запрос.
     */
    @Bean
    FilterRegistrationBean<SessionAuthFilter> sessionAuthFilterRegistration(SessionAuthFilter filter) {
        FilterRegistrationBean<SessionAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * Сервисная аутентификация callback живёт только в цепочке Spring Security;
     * регистрация в контейнере отключена, чтобы фильтр не выполнялся повторно
     * вне цепочки (защищённый путь — POST /api/integration/results).
     */
    @Bean
    FilterRegistrationBean<ServiceTokenAuthFilter> serviceTokenAuthFilterRegistration(
            ServiceTokenAuthFilter filter) {
        FilterRegistrationBean<ServiceTokenAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
