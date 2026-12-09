package com.secreate.backend.regression.unit.security;

import com.secreate.backend.security.ServiceTokenAuthFilter;
import com.secreate.backend.security.UnauthenticatedCallbackRecorder;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Модульные проверки сервисной аутентификации технического callback (WP-06-01,
 * docs/spec/02-domain-rules.md §"Ошибки входящих сообщений", П09): неверный или
 * отсутствующий токен не даёт доступ и фиксируется в реестре входящих ошибок
 * ровно один раз; внутренняя сессия записью UNAUTHENTICATED не становится;
 * сбой реестра не отменяет отказ цепочки авторизации.
 */
class ServiceTokenAuthFilterUnitTest {

    private static final String EXPECTED_TOKEN = "secreate-local-service-token";
    private static final String RESULTS_PATH = "/api/integration/results";

    private final AtomicInteger unauthenticatedCallbacks = new AtomicInteger();
    private final UnauthenticatedCallbackRecorder recorder = unauthenticatedCallbacks::incrementAndGet;
    private final ServiceTokenAuthFilter filter = new ServiceTokenAuthFilter(
            EXPECTED_TOKEN, recorderProvider(recorder));

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("S06-WP06-01-19: валидный токен даёт внешний сервисный principal без записи в реестр")
    void validTokenAuthenticatesExternalServiceWithoutRecording() throws Exception {
        MockHttpServletRequest request = post(RESULTS_PATH);
        request.addHeader("X-Service-Token", EXPECTED_TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        var authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication).isInstanceOf(UsernamePasswordAuthenticationToken.class);
        assertThat(authentication.getName()).isEqualTo("external-service");
        assertThat(authentication.getAuthorities())
                .extracting("authority").containsExactly("ROLE_EXTERNAL_SERVICE");
        assertThat(unauthenticatedCallbacks).hasValue(0);
        verify(chain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("S06-WP06-01-20: отсутствующий или неверный токен анонима фиксируется и доступ не даётся")
    void missingOrWrongAnonymousTokenIsRecordedOnceAndNotAuthenticated() throws Exception {
        for (String provided : new String[]{null, "wrong-token", "", EXPECTED_TOKEN.toUpperCase()}) {
            unauthenticatedCallbacks.set(0);
            SecurityContextHolder.clearContext();
            SecurityContextHolder.getContext().setAuthentication(anonymous());

            MockHttpServletRequest request = post(RESULTS_PATH);
            if (provided != null) {
                request.addHeader("X-Service-Token", provided);
            }
            MockHttpServletResponse response = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);

            filter.doFilter(request, response, chain);

            assertThat(unauthenticatedCallbacks).as("токен %s", provided).hasValue(1);
            assertThat(SecurityContextHolder.getContext().getAuthentication())
                    .as("токен %s", provided)
                    .isInstanceOf(AnonymousAuthenticationToken.class);
            verify(chain).doFilter(request, response);
        }
    }

    @Test
    @DisplayName("S06-WP06-01-21: неверный токен при внутренней сессии записью в реестр не становится")
    void wrongTokenWithInternalSessionIsNotRecorded() throws Exception {
        UsernamePasswordAuthenticationToken internal = new UsernamePasswordAuthenticationToken(
                "operator-a", null, List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")));
        SecurityContextHolder.getContext().setAuthentication(internal);

        MockHttpServletRequest request = post(RESULTS_PATH);
        request.addHeader("X-Service-Token", "wrong-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(unauthenticatedCallbacks).hasValue(0);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(internal);
        verify(chain).doFilter(request, response);
    }

    @Test
    @DisplayName("S06-WP06-01-22: сбой записи реестра не прерывает цепочку и не отменяет отказ")
    void recorderFailureDoesNotBreakFilterChain() throws Exception {
        UnauthenticatedCallbackRecorder failing = () -> {
            throw new RuntimeException("реестр входящих ошибок недоступен");
        };
        ServiceTokenAuthFilter failingFilter = new ServiceTokenAuthFilter(
                EXPECTED_TOKEN, recorderProvider(failing));

        MockHttpServletRequest request = post(RESULTS_PATH);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        failingFilter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("S06-WP06-01-23: фильтр затрагивает только POST /api/integration/results")
    void filterAppliesOnlyToResultsCallbackPath() throws Exception {
        MockHttpServletRequest getRequest = new MockHttpServletRequest("GET", RESULTS_PATH);
        MockHttpServletRequest otherPath = post("/api/tasks");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(getRequest, response, chain);
        filter.doFilter(otherPath, response, chain);

        assertThat(unauthenticatedCallbacks).hasValue(0);
        verify(chain).doFilter(getRequest, response);
        verify(chain).doFilter(otherPath, response);
    }

    @Test
    @DisplayName("S06-WP06-01-24: валидный токен принимается только побайтово точно, без регистронормализации")
    void tokenComparisonIsByteExact() throws Exception {
        MockHttpServletRequest wrongCase = post(RESULTS_PATH);
        wrongCase.addHeader("X-Service-Token", "Secreate-Local-Service-Token");
        MockHttpServletRequest withWhitespace = post(RESULTS_PATH);
        withWhitespace.addHeader("X-Service-Token", " " + EXPECTED_TOKEN);

        filter.doFilter(wrongCase, new MockHttpServletResponse(), mock(FilterChain.class));
        filter.doFilter(withWhitespace, new MockHttpServletResponse(), mock(FilterChain.class));

        assertThat(unauthenticatedCallbacks).hasValue(2);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private MockHttpServletRequest post(String path) {
        return new MockHttpServletRequest("POST", path);
    }

    private AnonymousAuthenticationToken anonymous() {
        return new AnonymousAuthenticationToken("key", "anonymous",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<UnauthenticatedCallbackRecorder> recorderProvider(
            UnauthenticatedCallbackRecorder recorder) {
        ObjectProvider<UnauthenticatedCallbackRecorder> provider = mock(ObjectProvider.class);
        doAnswer(invocation -> {
            invocation.<java.util.function.Consumer<UnauthenticatedCallbackRecorder>>getArgument(0)
                    .accept(recorder);
            return null;
        }).when(provider).ifAvailable(any());
        return provider;
    }
}
