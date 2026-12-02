package com.watchparty.backend.security;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticatedPrincipal;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.UUID;

/**
 * The caller behind a valid JWT: either a registered user or a guest.
 * Inject it into controllers with {@code @AuthenticationPrincipal UserPrincipal principal}.
 *
 * @param email {@code null} for guests
 */
public record UserPrincipal(UUID id, String displayName, String email, boolean guest)
        implements AuthenticatedPrincipal {

    private static final List<GrantedAuthority> USER_AUTHORITIES = List.of(new SimpleGrantedAuthority("ROLE_USER"));
    private static final List<GrantedAuthority> GUEST_AUTHORITIES = List.of(new SimpleGrantedAuthority("ROLE_GUEST"));

    @Override
    public String getName() {
        return id.toString();
    }

    /** An authenticated Spring Security token for this principal (ROLE_USER or ROLE_GUEST). */
    public UsernamePasswordAuthenticationToken toAuthentication() {
        return UsernamePasswordAuthenticationToken.authenticated(
                this, null, guest ? GUEST_AUTHORITIES : USER_AUTHORITIES);
    }
}
