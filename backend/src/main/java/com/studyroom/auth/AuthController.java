package com.studyroom.auth;

import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE;

import com.studyroom.common.web.ProblemSchema;
import com.studyroom.user.UserAccount;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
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
@Tag(name = "Authentication", description = "Registration and login: the two operations that need no token")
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
    @Operation(summary = "Log in", description = """
            Exchanges an email and password for an access token. Send it as `Authorization: Bearer <token>` \
            on every other request (in Swagger UI: "Authorize"). An unknown email, a wrong password and a \
            disabled account all get the same 401.""")
    @ApiResponse(responseCode = "200", description = "The access token and its lifetime", useReturnTypeSchema = true,
            headers = {
                    @Header(name = HttpHeaders.CACHE_CONTROL, description = "no-store: no cache may keep the token",
                            schema = @Schema(type = "string", example = "no-store")),
                    @Header(name = HttpHeaders.PRAGMA, description = "no-cache, for HTTP/1.0 caches",
                            schema = @Schema(type = "string", example = "no-cache"))})
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED, with fieldErrors, for a missing or overlong email "
            + "or password; MALFORMED_REQUEST for a body that isn't valid JSON, has a value of the wrong type or an unknown field",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "401", description = "INVALID_CREDENTIALS: no enabled account has this email and password",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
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
    @Operation(summary = "Register a student account", description = """
            Creates an enabled `STUDENT` account and answers with it, without a token: log in next with the \
            same email and password. The role can't be chosen.""")
    @ApiResponse(responseCode = "201", description = "The new account", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED, with fieldErrors, for a field that breaks a rule "
            + "(a `role` or `enabled` included); MALFORMED_REQUEST for a body that isn't valid JSON, has a value of the "
            + "wrong type or an unknown field",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "DUPLICATE_EMAIL: an account with this email exists, in any capitalization",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @SecurityRequirements // public: registering needs no token
    RegistrationResponse register(@Valid @RequestBody RegistrationRequest request) {
        UserAccount account = registrationService.register(request.email(), request.password(), request.fullName());
        return RegistrationResponse.of(account);
    }
}
