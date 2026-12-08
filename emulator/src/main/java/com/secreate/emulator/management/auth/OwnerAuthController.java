package com.secreate.emulator.management.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Вход, выход и текущий владелец независимой консоли эмулятора.
 * Сессия — серверная, cookie EMULATOR_OWNER_SESSION, контекст хранится
 * стандартным механизмом Spring Security в сессии.
 */
@RestController
@RequestMapping("/management/api")
public class OwnerAuthController {

    private static final String OWNER_ROLE = "ROLE_OWNER";

    private final OwnerAuthenticationService authenticationService;
    private final SecurityContextRepository securityContextRepository;
    private final SessionAuthenticationStrategy sessionAuthenticationStrategy;

    public OwnerAuthController(OwnerAuthenticationService authenticationService,
                               SecurityContextRepository securityContextRepository,
                               SessionAuthenticationStrategy sessionAuthenticationStrategy) {
        this.authenticationService = authenticationService;
        this.securityContextRepository = securityContextRepository;
        this.sessionAuthenticationStrategy = sessionAuthenticationStrategy;
    }

    @PostMapping("/auth/login")
    public OwnerView login(@Valid @RequestBody OwnerLoginRequest request,
                           HttpServletRequest httpRequest,
                           HttpServletResponse httpResponse) {
        OwnerAccount account = authenticationService.authenticate(request.login(), request.password());
        Authentication authentication = UsernamePasswordAuthenticationToken.authenticated(
                account.login(), null, List.of(new SimpleGrantedAuthority(OWNER_ROLE)));
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        // Защита от session fixation: смена id сессии до сохранения контекста в новой сессии.
        sessionAuthenticationStrategy.onAuthentication(authentication, httpRequest, httpResponse);
        securityContextRepository.saveContext(context, httpRequest, httpResponse);
        return new OwnerView(account.login());
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        SecurityContextHolder.clearContext();
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        expireSessionCookie(response);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public OwnerView me(Authentication authentication) {
        return new OwnerView(authentication.getName());
    }

    static void expireSessionCookie(HttpServletResponse response) {
        response.addHeader("Set-Cookie",
                "EMULATOR_OWNER_SESSION=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict");
    }
}
