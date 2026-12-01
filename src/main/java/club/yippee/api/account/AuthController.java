package club.yippee.api.account;

import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import club.yippee.api.common.ApiException;
import club.yippee.api.common.AppProperties;
import club.yippee.api.common.Digests;
import club.yippee.api.common.Fields;
import club.yippee.api.common.RateLimiter;

/**
 * The public sign-in endpoints. Each one counts the caller's address before reading the body,
 * then the email once the body is known to be valid.
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    static final Map<String, Object> DONE = Map.of("message", "처리되었습니다.");
    private static final Pattern SIX_DIGITS = Pattern.compile("[0-9]{6}");
    private static ApiException alreadyRegistered() {
        return new ApiException(409, "ALREADY_EXISTS", "이미 가입한 이메일입니다.");
    }

    private final AccountService accounts;
    private final VerificationService verification;
    private final PasswordPolicy policy;
    private final RateLimiter limiter;
    private final JsonMapper json;
    private final AppProperties.Auth auth;

    private final SocialGateway social;

    AuthController(AccountService accounts, VerificationService verification, PasswordPolicy policy,
                   RateLimiter limiter, JsonMapper json, AppProperties properties, SocialGateway social) {
        this.social = social;
        this.accounts = accounts;
        this.verification = verification;
        this.policy = policy;
        this.limiter = limiter;
        this.json = json;
        this.auth = properties.auth();
        this.requiredAgreements = properties.requiredAgreements();
    }

    private final java.util.List<String> requiredAgreements;

    @PostMapping("/identifiers/check")
    Map<String, Object> check(@RequestBody(required = false) Object body, HttpServletRequest request) {
        limiter.address(request, "identifier-check");
        Fields fields = Fields.lenient(body);
        String email = fields.email("identifier");
        fields.check();
        limiter.identity("identifier-check", email);
        return Map.of("registered", accounts.registered(email), "identifier_type", "email");
    }

    @PostMapping("/verification/send")
    Map<String, Object> send(@RequestBody(required = false) Object body, HttpServletRequest request) {
        limiter.address(request, "verification-send");
        Fields fields = Fields.lenient(body);
        String email = fields.email("identifier");
        if (!"signup".equals(fields.raw("purpose"))) {
            fields.reject("purpose");
        }
        fields.check();
        limiter.identity("verification-send", email);
        if (accounts.registered(email)) {
            throw alreadyRegistered();
        }
        // Counted and committed before the mail is tried: a failing mail server cannot be used to skip the wait.
        limiter.consume("send:cooldown", email, 1, auth.sendCooldownSeconds());
        EmailVerification challenge = verification.send(email);
        return Map.of("verification_id", challenge.id, "expires_in_seconds", auth.codeTtlSeconds());
    }

    @PostMapping("/verification/confirm")
    Map<String, Object> confirm(@RequestBody(required = false) Object body, HttpServletRequest request) {
        limiter.address(request, "verification-confirm");
        Fields fields = Fields.lenient(body);
        String id = fields.text("verification_id", 80, false);
        String code = fields.string("code");
        if (code != null && !SIX_DIGITS.matcher(code).matches()) {
            fields.reject("code");
        }
        fields.check();
        VerificationService.Outcome outcome = verification.confirm(id, code);
        if (outcome.error() != null) {
            throw outcome.error();
        }
        return Map.of("verification_token", outcome.proofToken(), "verified", true);
    }

    @PostMapping("/signup")
    ResponseEntity<Map<String, Object>> signup(@RequestBody(required = false) Object body, HttpServletRequest request) {
        limiter.address(request, "signup");
        Fields fields = Fields.strict(body, "identifier", "verification_token", "password", "agreements");
        String email = fields.email("identifier");
        String proof = fields.string("verification_token");
        String password = fields.string("password");
        String agreements = null;
        if (fields.raw("agreements") instanceof Map<?, ?> consent) {
            agreements = json.writeValueAsString(consent);
            // Each consent the service requires (REQUIRED_AGREEMENTS) must be given as true.
            for (String required : requiredAgreements) {
                if (!Boolean.TRUE.equals(consent.get(required))) {
                    fields.reject("agreements");
                }
            }
        }
        if (agreements == null || agreements.length() > 4000) {
            fields.reject("agreements");
        }
        fields.check();
        String problem = policy.problem(password, email);
        if (problem != null) {
            throw ApiException.reason("password", problem);
        }
        limiter.identity("signup", email);
        try {
            return ResponseEntity.status(201).body(accounts.signup(email, proof, password, agreements));
        } catch (DataIntegrityViolationException sameEmailJustCreated) {
            // Two signups for one email at once: the unique index let one through.
            throw alreadyRegistered();
        }
    }

    @PostMapping("/login")
    Map<String, Object> login(@RequestBody(required = false) Object body, HttpServletRequest request) {
        limiter.address(request, "login");
        Fields fields = Fields.strict(body, "email", "password");
        String email = fields.email("email");
        String password = fields.string("password");
        fields.check();
        limiter.identityFrom(request, "login", email);
        return accounts.login(email, password);
    }

    /**
     * Sign-in through Kakao, Naver or Google. The frontend sends the user to the provider, gets an
     * authorization code back, and hands it here together with the redirect address it used.
     * 201 with is_new_user true when the account was just made, 200 otherwise.
     */
    @PostMapping("/social/{provider}")
    ResponseEntity<Map<String, Object>> social(@PathVariable String provider, @RequestBody(required = false) Object body,
                                               HttpServletRequest request) {
        if (!social.offers(provider)) {
            throw ApiException.notFound();
        }
        // Each call makes us ask the provider with our own key.
        limiter.address(request, "social");
        Fields fields = Fields.strict(body, "authorization_code", "redirect_uri", "state", "agreements", "signup_token");
        // A ticket stands in for the provider's code: whoever holds it was already named by the provider.
        boolean ticketed = fields.has("signup_token");
        String ticket = ticketed ? fields.text("signup_token", 100, false) : null;
        if (ticketed && (fields.has("authorization_code") || fields.has("redirect_uri") || fields.has("state"))) {
            fields.reject("signup_token");
        }
        String code = ticketed ? null : fields.text("authorization_code", 2000, false);
        // Kakao and Google exchange a code only with the redirect address it was issued for; Naver wants its state.
        boolean naver = "naver".equals(provider);
        String redirect = ticketed || naver && !fields.has("redirect_uri") ? null : fields.text("redirect_uri", 500, false);
        String state = !ticketed && (naver || fields.has("state")) ? fields.text("state", 500, false) : null;
        // Consent counts only on the first visit, when the account is made. Not given in full, it is
        // as if left out: someone who already has an account is not turned away for it.
        String agreements = requiredAgreements.isEmpty() ? "{}" : null;
        if (fields.has("agreements")) {
            if (fields.raw("agreements") instanceof Map<?, ?> consent && json.writeValueAsString(consent).length() <= 4000) {
                boolean full = requiredAgreements.stream().allMatch(required -> Boolean.TRUE.equals(consent.get(required)));
                agreements = full ? json.writeValueAsString(consent) : null;
            } else {
                fields.reject("agreements");
            }
        }
        fields.check();
        SocialGateway.Identity who;
        if (ticketed) {
            Ticket held = tickets.remove(provider + ":" + ticket);
            if (held == null || held.until().isBefore(Instant.now())) {
                throw ApiException.field("signup_token");
            }
            who = held.who();
        } else {
            who = social.identify(provider, code, redirect, state);
        }
        Map<String, Object> result;
        try {
            try {
                result = accounts.socialLogin(provider, who, agreements);
            } catch (DataIntegrityViolationException | org.springframework.dao.ConcurrencyFailureException sameFirstVisitTwice) {
                // Two first visits at once: the unique index (or the database, ending a deadlock) let one
                // through, and this one now finds it.
                result = accounts.socialLogin(provider, who, agreements);
            }
        } catch (ApiException refused) {
            if (!"AGREEMENTS_REQUIRED".equals(refused.code)) {
                throw refused;
            }
            // The provider's code is spent. The ticket lets the visitor agree and finish without going back there.
            Instant now = Instant.now();
            tickets.values().removeIf(old -> old.until().isBefore(now));
            if (tickets.size() >= TICKET_LIMIT) {
                throw refused;
            }
            String fresh = Digests.randomToken();
            tickets.put(provider + ":" + fresh, new Ticket(who, now.plus(TICKET_LIFE)));
            throw new ApiException(409, refused.code, refused.getMessage(), Map.of("signup_token", java.util.List.of(fresh)));
        }
        return ResponseEntity.status(Boolean.TRUE.equals(result.get("is_new_user")) ? 201 : 200).body(result);
    }

    // shortcut: held in this server's memory, so a restart or a second server loses them and the visitor
    // starts the provider sign-in over; move them to a table when the service runs on two servers.
    private record Ticket(SocialGateway.Identity who, Instant until) {
    }

    private static final java.time.Duration TICKET_LIFE = java.time.Duration.ofMinutes(10);
    private static final int TICKET_LIMIT = 10_000;
    private final Map<String, Ticket> tickets = new java.util.concurrent.ConcurrentHashMap<>();

    @PostMapping("/token/refresh")
    Map<String, Object> refresh(@RequestBody(required = false) Object body) {
        // No per-address cap here: every signed-in client calls this every few minutes, and many
        // clients share one address (a carrier, a daycare's Wi-Fi). Without a valid 256-bit token
        // the call does nothing but one indexed lookup.
        Fields fields = Fields.strict(body, "refresh_token");
        String token = fields.string("refresh_token");
        fields.check();
        return accounts.refresh(token);
    }

    @PostMapping("/logout")
    Map<String, Object> logout(@RequestBody(required = false) Object body) {
        Fields fields = Fields.strict(body == null ? Map.of() : body, "refresh_token");
        // The token is optional: left out or null, the call succeeds and ends nothing.
        String token = fields.has("refresh_token") && !fields.isNull("refresh_token")
                ? fields.string("refresh_token") : null;
        fields.check();
        accounts.logout(token);
        return DONE;
    }

    @PostMapping("/password/reset-request")
    Map<String, Object> resetRequest(@RequestBody(required = false) Object body, HttpServletRequest request) {
        limiter.address(request, "password-reset-request");
        Fields fields = Fields.strict(body, "email");
        String email = fields.email("email");
        fields.check();
        limiter.identity("password-reset-request", email);
        accounts.requestPasswordReset(email);
        return DONE;
    }

    @PostMapping("/password/reset-confirm")
    Map<String, Object> resetConfirm(@RequestBody(required = false) Object body, HttpServletRequest request) {
        limiter.address(request, "password-reset-confirm");
        Fields fields = Fields.strict(body, "reset_token", "new_password");
        String token = fields.string("reset_token");
        String password = fields.string("new_password");
        fields.check();
        accounts.confirmPasswordReset(token, password);
        return DONE;
    }
}
