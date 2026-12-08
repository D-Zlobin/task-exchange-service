package com.secreate.backend.security.api;

import com.secreate.backend.security.AuthService;
import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.SecurityProperties;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

/**
 * Вход, выход и текущий пользователь внутренних ролей (Auth OpenAPI).
 * Cookie SECREATE_SESSION: HttpOnly, SameSite=Strict, Path=/; при входе
 * выпускается новый токен, предъявленная сессия отзывается (смена id сессии).
 */
@RestController
public class AuthController {

    private final AuthService authService;
    private final SecurityProperties properties;

    public AuthController(AuthService authService, SecurityProperties properties) {
        this.authService = authService;
        this.properties = properties;
    }

    @PostMapping("/api/auth/login")
    public ResponseEntity<UserInfo> login(
            @Valid @RequestBody LoginRequest request,
            @CookieValue(name = "${secreate.security.cookie-name:SECREATE_SESSION}", required = false)
            String presentedToken,
            HttpServletResponse response) {
        AuthService.CreatedSession session =
                authService.login(request.login(), request.password(), presentedToken);
        response.addHeader(HttpHeaders.SET_COOKIE, sessionCookie(session.token(), properties.sessionTtl()).toString());
        return ResponseEntity.ok(session.userInfo());
    }

    @PostMapping("/api/auth/logout")
    public ResponseEntity<Void> logout(
            @AuthenticationPrincipal AuthenticatedUser principal,
            HttpServletResponse response) {
        authService.logout(principal);
        response.addHeader(HttpHeaders.SET_COOKIE, sessionCookie("", Duration.ZERO).toString());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/me")
    public UserInfo me(@AuthenticationPrincipal AuthenticatedUser principal) {
        return new UserInfo(principal.login(), principal.displayName(), principal.role());
    }

    private ResponseCookie sessionCookie(String token, Duration maxAge) {
        return ResponseCookie.from(properties.cookieName(), token)
                .httpOnly(true)
                .sameSite("Strict")
                .path("/")
                .secure(properties.cookieSecure())
                .maxAge(maxAge)
                .build();
    }
}
