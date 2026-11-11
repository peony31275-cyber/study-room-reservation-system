package com.studyroom.user;

import com.studyroom.security.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Endpoints about the authenticated user's own account. */
@RestController
@RequestMapping("/api/v1/users")
class UserController {

    private final UserService users;

    UserController(UserService users) {
        this.users = users;
    }

    /**
     * The caller's own account, read from the database. The token supplies only the account id;
     * every other field is current, even if it changed after login.
     */
    @GetMapping("/me")
    UserResponse me(CurrentUser currentUser) {
        return UserResponse.of(users.getAccount(currentUser.id()));
    }
}
