/**
 * Spring Security configuration: stateless authentication with HS256 JWT access tokens, validated by
 * Spring Security's OAuth2 resource server, and role-based access rules for {@code STUDENT} and
 * {@code ADMIN}.
 *
 * <ul>
 *   <li>{@link com.studyroom.security.SecurityConfig}: the filter chain and authorization rules</li>
 *   <li>{@link com.studyroom.security.JwtConfig} and {@link com.studyroom.security.JwtProperties}:
 *       signing, verification and the validated configuration</li>
 *   <li>{@link com.studyroom.security.TokenService}: issues access tokens</li>
 *   <li>{@link com.studyroom.security.CurrentUser}: the authenticated user, as a controller
 *       parameter</li>
 * </ul>
 *
 * <p>The token proves who the caller is. What the caller may do follows the database: every
 * request with a valid token reads the account's current role and enabled flag, so disabling an
 * account or changing its role applies to the very next request.
 *
 * <p>Status: implemented in Phase 1, Step 6; authorization from the database added in Step 6.1.
 */
package com.studyroom.security;
