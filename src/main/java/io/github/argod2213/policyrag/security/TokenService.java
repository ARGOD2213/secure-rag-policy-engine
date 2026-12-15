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
        Jwt jwt = decodeRefresh(refreshToken);
        if (!store.consume(jwt.getId(), jwt.getExpiresAt())) {
            throw new BadCredentialsException("Refresh token was already used or revoked");
        }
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
        store.consume(jwt.getId(), jwt.getExpiresAt());
    }

    private Jwt decodeRefresh(String token) {
        try {
            return refreshDecoder.decode(token);
        } catch (JwtException e) {
            throw new BadCredentialsException("Invalid refresh token", e);
        }
    }

    public TokenResponse issue(UserDetails user) {
        Instant now = clock.instant();
        List<String> roles = user.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .map(a -> a.startsWith("ROLE_") ? a.substring(5) : a)
                .sorted()
                .toList();
        JwtClaimsSet access = JwtClaimsSet.builder()
                .issuer(config.issuer())
                .subject(user.getUsername())
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiresAt(now.plus(config.tokenTtl()))
                .claim(TOKEN_USE_CLAIM, ACCESS)
                .claim(SecurityConfig.ROLES_CLAIM, roles)
                .build();
        JwtClaimsSet refresh = JwtClaimsSet.builder()
                .issuer(config.issuer())
                .subject(user.getUsername())
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiresAt(now.plus(config.refreshTokenTtl()))
                .claim(TOKEN_USE_CLAIM, REFRESH)
                .build();
        return new TokenResponse(encode(access), "Bearer", config.tokenTtl().toSeconds(),
                encode(refresh), config.refreshTokenTtl().toSeconds(), roles);
    }

    private String encode(JwtClaimsSet claims) {
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    public record TokenResponse(String accessToken, String tokenType, long expiresIn,
                                String refreshToken, long refreshExpiresIn, List<String> roles) {
    }
}
