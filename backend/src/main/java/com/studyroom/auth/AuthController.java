package com.studyroom.auth;

import com.studyroom.user.UserAccount;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Login and student registration, the API's two public operations. */
@RestController
@RequestMapping("/api/v1/auth")
class AuthController {

    private final AuthService authService;
    private final RegistrationService registrationService;

    AuthController(AuthService authService, RegistrationService registrationService) {
        this.authService = authService;
        this.registrationService = registrationService;
    }

    /**
     * Exchanges an email and password for an access token.
     *
     * <p>The response is marked {@code Cache-Control: no-store} and {@code Pragma: no-cache}, as
     * RFC 6749 requires for responses that carry tokens. No cache or proxy may keep a copy.
     */
    @PostMapping("/login")
    @SecurityRequirements // public: the login needs no token
    ResponseEntity<AccessTokenResponse> login(@Valid @RequestBody LoginRequest request) {
        AccessTokenResponse body = AccessTokenResponse.of(authService.login(request.email(), request.password()));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(body);
    }

    /**
     * Creates a student account and answers 201 Created with it, without any credential.
     *
     * <ul>
     *   <li>It doesn't log the user in: the client calls {@code /login} next with the same email
     *       and password.</li>
     *   <li>An email that's already registered, in any capitalization, gets 409
     *       {@code DUPLICATE_EMAIL}.</li>
     *   <li>There's no {@code Location} header, because no URL addresses an account by id yet.
     *       After login, the account is at {@code GET /api/v1/users/me}.</li>
     * </ul>
     */
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @SecurityRequirements // public: registering needs no token
    RegistrationResponse register(@Valid @RequestBody RegistrationRequest request) {
        UserAccount account = registrationService.register(request.email(), request.password(), request.fullName());
        return RegistrationResponse.of(account);
    }
}
