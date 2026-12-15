package io.github.argod2213.policyrag.security;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** BCrypt hash of a random value, used only to equalize timing for unknown users. */
    private static final String DUMMY_HASH = "{bcrypt}$2a$10$7EqJtq98hPqEX7fNZaFWoOhi5BWX4Z3Khc6Ro6Ymp4fWQ3pIqfZkO";

    private final UserDetailsService users;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokenService;
    private final LoginThrottle loginThrottle;

    public AuthController(UserDetailsService users, PasswordEncoder passwordEncoder, TokenService tokenService,
                          LoginThrottle loginThrottle) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokenService = tokenService;
        this.loginThrottle = loginThrottle;
    }

    /** Exchanges username + password for an access token and a refresh token. */
    @PostMapping("/token")
    public TokenService.TokenResponse token(@Valid @RequestBody LoginRequest request) {
        String username = request.username();
        // Brute-force protection: a username with too many recent failures gets 429 before any check.
        loginThrottle.checkNotLocked(username);

        UserDetails user;
        try {
            user = users.loadUserByUsername(username);
        } catch (UsernameNotFoundException e) {
            // Spend the same hashing time as a real check so response timing does not reveal
            // which usernames exist. The failure is counted too, for the same reason.
            passwordEncoder.matches(request.password(), DUMMY_HASH);
            loginThrottle.recordFailure(username);
            throw invalidCredentials();
        }
        if (!passwordEncoder.matches(request.password(), user.getPassword())) {
            loginThrottle.recordFailure(username);
            throw invalidCredentials();
        }
        loginThrottle.recordSuccess(username);
        return tokenService.issue(user);
    }

    /** Rotates a refresh token: returns a new token pair and invalidates the one presented. */
    @PostMapping("/refresh")
    public TokenService.TokenResponse refresh(@Valid @RequestBody RefreshRequest request) {
        try {
            return tokenService.refresh(request.refreshToken());
        } catch (AuthenticationException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, e.getMessage());
        }
    }

    /** Revokes a refresh token. Idempotent: logging out twice is not an error. */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody RefreshRequest request) {
        try {
            tokenService.revoke(request.refreshToken());
        } catch (AuthenticationException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, e.getMessage());
        }
    }

    private static ResponseStatusException invalidCredentials() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid username or password");
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank String refreshToken) {
    }
}
