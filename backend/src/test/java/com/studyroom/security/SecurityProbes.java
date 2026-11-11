package com.studyroom.security;

import java.util.Map;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only endpoints for security rules that no production endpoint exercises yet: an
 * authenticated endpoint, an admin endpoint, and one calling a {@code @PreAuthorize} service.
 * Register them with {@code @Import(SecurityProbes.class)}.
 *
 * <p>Like every test configuration, this class and its nested classes are left out of component
 * scanning, so only the contexts that import it contain the probes.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import({SecurityProbes.ProbeController.class, SecurityProbes.AdminOnlyService.class})
public class SecurityProbes {

    /** Any authenticated user; answers with the caller's id and role, as {@link CurrentUser} has them. */
    public static final String WHOAMI = "/api/v1/test-probe/whoami";
    /** Under {@code /api/v1/admin/**}, so the URL rules require {@code ADMIN}. Same answer as {@link #WHOAMI}. */
    public static final String ADMIN_PROBE = "/api/v1/admin/test-probe";
    /** Open to any authenticated user by URL; the service's method security requires {@code ADMIN}. */
    public static final String ADMIN_SERVICE = "/api/v1/test-probe/admin-service";

    @RestController
    static class ProbeController {

        private final AdminOnlyService adminOnly;

        ProbeController(AdminOnlyService adminOnly) {
            this.adminOnly = adminOnly;
        }

        @GetMapping(WHOAMI)
        Map<String, Object> whoAmI(CurrentUser user) {
            return Map.of("id", user.id(), "role", user.role().name());
        }

        @GetMapping(ADMIN_PROBE)
        Map<String, Object> adminProbe(CurrentUser user) {
            return Map.of("id", user.id(), "role", user.role().name());
        }

        @GetMapping(ADMIN_SERVICE)
        Map<String, String> adminService() {
            return Map.of("result", adminOnly.run());
        }
    }

    /** Stands in for a future administrative service. */
    @Service
    static class AdminOnlyService {

        @PreAuthorize("hasRole('ADMIN')")
        public String run() {
            return "admin work done";
        }
    }
}
