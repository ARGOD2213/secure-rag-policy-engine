package io.github.argod2213.policyrag.security;

import io.github.argod2213.policyrag.config.AppProperties;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Issues short-lived access tokens and longer-lived, single-use refresh tokens.
 *
 * <p>Both are HS256 JWTs from the same issuer. A {@code token_use} claim tells them apart: the
 * resource server only accepts {@code access}, and the refresh endpoint only accepts
 * {@code refresh}. Refresh tokens carry no roles; roles are reloaded from the user store on every
 * refresh, so a role change takes effect within one access-token lifetime.
 */
@Service
public class TokenService {

    static final String TOKEN_USE_CLAIM = "token_use";
    static final String ACCESS = "access";
    static final String REFRESH = "refresh";

    private final JwtEncoder encoder;
    private final JwtDecoder refreshDecoder;
    private final UserDetailsService users;
    private final RefreshTokenStore store;
    private final AppProperties.Security config;
    private final Clock clock;

    public TokenService(JwtEncoder encoder, SecretKey jwtSigningKey, UserDetailsService users,
                        RefreshTokenStore store, AppProperties properties) {
        this.encoder = encoder;
        this.users = users;
        this.store = store;
        this.config = properties.security();
        this.refreshDecoder = SecurityConfig.decoder(jwtSigningKey, config.issuer(), REFRESH);
        this.clock = Clock.systemUTC();
    }

    /**
     * Exchanges a refresh token for a new access + refresh token pair (rotation). Each refresh token
     * works once: replaying it is rejected, which limits the damage of a stolen refresh token. Roles
     * and the user's existence are re-checked against the user store.
     */
    public TokenResponse refresh(String refreshToken) {
        // 1. Signature, expiry, issuer and token_use=refresh are checked by the decoder.
        Jwt jwt = decodeRefresh(refreshToken);
        // 2. Single use: mark the token id as consumed atomically. A replay (or a second concurrent
        //    call with the same token) gets false here and is rejected.
        boolean firstUse = store.consume(jwt.getId(), jwt.getExpiresAt());
        if (!firstUse) {
            throw new BadCredentialsException("Refresh token was already used or revoked");
        }
        // 3. Reload the user: a deleted or disabled user, or a role change, takes effect now.
        UserDetails user;
        try {
            user = users.loadUserByUsername(jwt.getSubject());
        } catch (UsernameNotFoundException e) {
            throw new BadCredentialsException("User no longer exists");
        }
        if (!user.isEnabled() || !user.isAccountNonLocked()) {
            throw new BadCredentialsException("User is disabled");
        }
        return issue(user);
    }

    /** Revokes a refresh token (logout). Already-issued access tokens stay valid until they expire. */
    public void revoke(String refreshToken) {
        Jwt jwt = decodeRefresh(refreshToken);
        // Marking it consumed is the same as revoking it. Calling this twice is harmless (idempotent).
        store.consume(jwt.getId(), jwt.getExpiresAt());
    }

    private Jwt decodeRefresh(String token) {
        try {
            return refreshDecoder.decode(token);
        } catch (JwtException e) {
            throw new BadCredentialsException("Invalid refresh token", e);
        }
    }

    /** Issues a new access token (with roles) and a new refresh token (without roles) for the user. */
    public TokenResponse issue(UserDetails user) {
        Instant now = clock.instant();
        List<String> roles = roleNames(user);
        JwtClaimsSet accessClaims = accessTokenClaims(user, roles, now);
        JwtClaimsSet refreshClaims = refreshTokenClaims(user, now);
        return new TokenResponse(encode(accessClaims), "Bearer", config.tokenTtl().toSeconds(),
                encode(refreshClaims), config.refreshTokenTtl().toSeconds(), roles);
    }

    /** "ROLE_HR" -> "HR", sorted, so the token carries plain role names. */
    private static List<String> roleNames(UserDetails user) {
        List<String> roles = new ArrayList<>();
        for (GrantedAuthority authority : user.getAuthorities()) {
            String name = authority.getAuthority();
            if (name.startsWith("ROLE_")) {
                name = name.substring("ROLE_".length());
            }
            roles.add(name);
        }
        Collections.sort(roles);
        return roles;
    }

    private JwtClaimsSet accessTokenClaims(UserDetails user, List<String> roles, Instant now) {
        return JwtClaimsSet.builder()
                .issuer(config.issuer())
                .subject(user.getUsername())
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiresAt(now.plus(config.tokenTtl()))
                .claim(TOKEN_USE_CLAIM, ACCESS)
                .claim(SecurityConfig.ROLES_CLAIM, roles)
                .build();
    }

    /** No roles on purpose: they are reloaded from the user store on every refresh. */
    private JwtClaimsSet refreshTokenClaims(UserDetails user, Instant now) {
        return JwtClaimsSet.builder()
                .issuer(config.issuer())
                .subject(user.getUsername())
                .id(UUID.randomUUID().toString())   // the jti that RefreshTokenStore remembers
                .issuedAt(now)
                .expiresAt(now.plus(config.refreshTokenTtl()))
                .claim(TOKEN_USE_CLAIM, REFRESH)
                .build();
    }

    private String encode(JwtClaimsSet claims) {
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    public record TokenResponse(String accessToken, String tokenType, long expiresIn,
                                String refreshToken, long refreshExpiresIn, List<String> roles) {
    }
}
