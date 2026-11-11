package com.studyroom.auth;

import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Login. Registration follows in Phase 1, Step 7. */
@RestController
@RequestMapping("/api/v1/auth")
class AuthController {

    private final AuthService authService;

    AuthController(AuthService authService) {
        this.authService = authService;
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
}
