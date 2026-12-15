package io.github.argod2213.policyrag.security;

import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.access.Audience;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Resolves the caller's identity and visible audiences from the authenticated JWT. */
@Component
public class CurrentUser {

    private final AccessPolicy accessPolicy;

    public CurrentUser(AccessPolicy accessPolicy) {
        this.accessPolicy = accessPolicy;
    }

    public Set<Audience> visibleAudiences(Authentication authentication) {
        // Roles come only from the verified JWT (never from the request body), so a caller cannot widen them.
        List<String> roles = new ArrayList<>();
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            roles.add(authority.getAuthority());
        }
        return accessPolicy.visibleAudiences(roles);
    }
}
