package com.studyroom.user;

import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE;

import com.studyroom.common.web.ProblemSchema;
import com.studyroom.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Endpoints about the authenticated user's own account. */
@RestController
@RequestMapping("/api/v1/users")
@Tag(name = "Account", description = "The signed-in user's own account")
class UserController {

    private final UserService users;

    UserController(UserService users) {
        this.users = users;
    }

    /**
     * The caller's own account, read from the database. The token supplies only the account id;
     * every other field is current, even if it changed after login.
     *
     * <p>The caller comes from the access token ({@link CurrentUser}), never from the request, so
     * the operation has no parameters.
     */
    @Operation(summary = "Get your own account", description = """
            The account of the access token, read from the database on every call: a role changed since \
            login shows here at once.""")
    @ApiResponse(responseCode = "200", description = "Your account", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "401", description = "No access token, or an invalid one, or its account is disabled or deleted",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping("/me")
    UserResponse me(CurrentUser currentUser) {
        return UserResponse.of(users.getAccount(currentUser.id()));
    }
}
