package club.yippee.api.order;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import club.yippee.api.common.AppProperties;

/**
 * PortOne, REST API V2. This is the only class that knows its addresses, headers and status words.
 * The secrets and the request headers are never logged.
 *
 * Unlike Toss, PortOne takes the money in the buyer's browser, which also chooses the amount, the
 * currency and the channel. So nothing here "confirms": the payment is read with our own secret,
 * and it counts as done only if it was paid in won on a live channel. The amount is compared by
 * the caller.
 */
@Component
@ConditionalOnProperty(name = "app.payment-provider", havingValue = "portone")
public class PortOneGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(PortOneGateway.class);
    // Answers to a refund that say "not now": the card company did not answer, or our key is wrong.
    private static final Set<String> NOT_FINAL = Set.of("PG_PROVIDER", "UNAUTHORIZED", "FORBIDDEN");
    /** How far a webhook's own time may be from ours, either way (the Standard Webhooks rule). */
    private static final long WEBHOOK_TOLERANCE_SECONDS = 300;

    private final String baseUrl;
    private final String authorization;
    private final byte[] webhookKey;
    private final boolean testChannelAllowed;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final JsonMapper json = JsonMapper.builder().build();

    @Autowired
    public PortOneGateway(AppProperties properties) {
        // The webhook's lookup and the buyer's confirm both wait on this.
        this(properties.portoneBaseUrl(), properties.portoneApiSecret(), properties.portoneWebhookSecret(),
                properties.portoneAllowTestChannel(), Duration.ofSeconds(10));
    }

    public PortOneGateway(String baseUrl, String apiSecret, String webhookSecret, boolean testChannelAllowed,
                          Duration timeout) {
        this.baseUrl = baseUrl;
        this.authorization = apiSecret == null || apiSecret.isEmpty() ? null : "PortOne " + apiSecret;
        this.webhookKey = key(webhookSecret);
        this.testChannelAllowed = testChannelAllowed;
        this.timeout = timeout;
    }

    // "whsec_" followed by the key in base64. Null: no usable secret.
    private static byte[] key(String webhookSecret) {
        if (webhookSecret == null || webhookSecret.isEmpty()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(webhookSecret.startsWith("whsec_") ? webhookSecret.substring(6) : webhookSecret);
        } catch (IllegalArgumentException notBase64) {
            return null;
        }
    }

    /**
     * Both secrets are needed. Without the webhook secret a payment made in the window by a buyer
     * who then closed the page would never reach us, so no paid order is started at all.
     */
    @Override
    public boolean ready() {
        return authorization != null && webhookKey != null;
    }

    @Override
    public boolean paidInBrowser() {
        return true;
    }

    @Override
    public String name() {
        return "portone";
    }

    /** The money is already taken or not; this reads which. The browser's key is not used. */
    @Override
    public Payment confirm(String paymentKey, String orderId, long amount) {
        return lookup(orderId);
    }

    @Override
    public Payment lookup(String orderId) {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + "/payments/" + encoded(orderId))).timeout(timeout).GET(), false);
    }

    @Override
    public Payment cancel(String paymentKey, String reason) {
        // No amount: the whole payment. Asking twice returns the money once; the second is refused.
        String body = json.writeValueAsString(Map.of("reason", reason));
        return send(HttpRequest.newBuilder(URI.create(baseUrl + "/payments/" + encoded(paymentKey) + "/cancel"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)), true);
    }

    private static String encoded(String id) {
        return URLEncoder.encode(id, StandardCharsets.UTF_8);
    }

    private Payment send(HttpRequest.Builder request, boolean cancelling) {
        if (authorization == null) {
            log.error("portone_api_secret_missing");
            return Payment.of(State.UNKNOWN, "NOT_CONFIGURED");
        }
        try {
            HttpResponse<String> response = http.send(request.header("Authorization", authorization).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Map<?, ?> body = json.readValue(response.body(), Map.class);
            int status = response.statusCode();
            if (status == 200) {
                return cancelling ? Payment.of(State.CANCELED, "CANCELLED") : payment(body);
            }
            String type = String.valueOf(body.get("type"));
            log.warn("portone_error status={} type={}", status, type);
            // "No such payment" is the one answer that settles a lookup: nobody paid for this order.
            // A refund is refused by anything that is not an outage or a key problem.
            boolean undecided = status >= 500 || status == 401 || status == 403 || status == 429 || NOT_FINAL.contains(type);
            boolean refused = cancelling ? !undecided : "PAYMENT_NOT_FOUND".equals(type);
            return Payment.of(refused ? State.FAILED : State.UNKNOWN, type);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Payment.of(State.UNKNOWN, "INTERRUPTED");
        } catch (IOException | RuntimeException noUsableAnswer) {
            // Timeout, refused connection, or a body that is not the JSON we expect.
            log.warn("portone_no_answer {}", noUsableAnswer.getClass().getName());
            return Payment.of(State.UNKNOWN, "NO_ANSWER");
        }
    }

    private Payment payment(Map<?, ?> body) {
        String status = String.valueOf(body.get("status"));
        String id = body.get("id") instanceof String text ? text : null;
        long total = body.get("amount") instanceof Map<?, ?> amount && amount.get("total") instanceof Number number
                ? number.longValue() : -1;
        State state = switch (status) {
            case "PAID" -> State.DONE;
            case "CANCELLED" -> State.CANCELED;
            case "PARTIAL_CANCELLED" -> State.REVIEW;
            case "FAILED" -> State.FAILED;
            // READY (the window is open), PAY_PENDING, VIRTUAL_ACCOUNT_ISSUED, or a word added later.
            default -> State.PENDING;
        };
        String code = status;
        if (state == State.DONE) {
            String channel = body.get("channel") instanceof Map<?, ?> map ? String.valueOf(map.get("type")) : "";
            if (!"KRW".equals(body.get("currency"))) {
                // The amount is compared as won. The same number in another currency is another sum.
                state = State.REVIEW;
                code = "CURRENCY";
            } else if (!"LIVE".equals(channel) && !(testChannelAllowed && "TEST".equals(channel))) {
                // A test channel says PAID though no money moved, and the browser chooses the channel.
                state = State.REVIEW;
                code = "TEST_CHANNEL";
            }
        }
        String receipt = body.get("receiptUrl") instanceof String url ? url : null;
        return new Payment(state, total, id, receipt, code);
    }

    /**
     * Standard Webhooks: the signature is HMAC-SHA256 over "id.timestamp.body" with our webhook
     * secret, sent as "v1,<base64>" (several, space separated, while a secret is being changed).
     */
    @Override
    public boolean genuine(String body, String id, String timestamp, String signatures) {
        if (webhookKey == null || body == null || id == null || timestamp == null || signatures == null) {
            return false;
        }
        long sent;
        try {
            sent = Long.parseLong(timestamp);
        } catch (NumberFormatException notSeconds) {
            return false;
        }
        if (Math.abs(Instant.now().getEpochSecond() - sent) > WEBHOOK_TOLERANCE_SECONDS) {
            return false;
        }
        byte[] expected;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookKey, "HmacSHA256"));
            expected = mac.doFinal((id + "." + timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unusableKey) {
            return false;
        }
        boolean matched = false;
        for (String one : signatures.split(" ")) {
            if (!one.startsWith("v1,")) {
                continue;
            }
            try {
                // Compared in constant time, and every entry is looked at.
                matched |= MessageDigest.isEqual(expected, Base64.getDecoder().decode(one.substring(3)));
            } catch (IllegalArgumentException notBase64) {
                // Not a signature.
            }
        }
        return matched;
    }
}
