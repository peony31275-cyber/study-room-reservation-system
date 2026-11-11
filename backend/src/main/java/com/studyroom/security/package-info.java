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
 * <p>Status: implemented in Phase 1, Step 6.
 */
package com.studyroom.security;
