package club.yippee.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import club.yippee.api.order.PaymentGateway.Payment;
import club.yippee.api.order.PaymentGateway.State;
import club.yippee.api.order.PortOneGateway;

/** The one class that talks to PortOne (V2), against a local stand-in server. Nothing leaves this machine. */
class PortOneGatewayTest {

    private static final byte[] KEY = "a-webhook-key-made-for-this-test".getBytes(StandardCharsets.UTF_8);
    private static final String WEBHOOK_SECRET = "whsec_" + Base64.getEncoder().encodeToString(KEY);

    private HttpServer server;
    private PortOneGateway portOne;
    private final List<HttpExchange> seen = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();
    private int status = 200;
    private String answer = "{}";

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            seen.add(exchange);
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        portOne = gateway("api-secret", false);
    }

    private PortOneGateway gateway(String apiSecret, boolean testChannelAllowed) {
        return new PortOneGateway("http://127.0.0.1:" + server.getAddress().getPort(), apiSecret, WEBHOOK_SECRET,
                testChannelAllowed, Duration.ofSeconds(5));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String paid(String channel, String currency, long total) {
        return ("{'status':'PAID','id':'ord1','transactionId':'tx-1','channel':{'type':'%s','pgProvider':'INICIS_V2'},"
                + "'amount':{'total':%d,'paid':%d},'currency':'%s','receiptUrl':'https://receipt.example/1'}")
                .formatted(channel, total, total, currency).replace('\'', '"');
    }

    @Test
    void aPaidPaymentIsReadWithItsAmountAndAskedForWithOurSecret() {
        answer = paid("LIVE", "KRW", 1900);
        Payment payment = portOne.lookup("ord1");
        assertThat(payment.state()).isEqualTo(State.DONE);
        assertThat(payment.totalAmount()).isEqualTo(1900);
        // The payment is named by our own order number from then on, never by what a browser sent.
        assertThat(payment.paymentKey()).isEqualTo("ord1");
        assertThat(payment.receiptUrl()).isEqualTo("https://receipt.example/1");
        assertThat(seen.get(0).getRequestMethod()).isEqualTo("GET");
        assertThat(seen.get(0).getRequestURI().getPath()).isEqualTo("/payments/ord1");
        assertThat(seen.get(0).getRequestHeaders().getFirst("Authorization")).isEqualTo("PortOne api-secret");
        // With PortOne the money is taken in the browser: confirming is reading, and nothing is posted.
        assertThat(portOne.confirm("anything", "ord1", 1900).state()).isEqualTo(State.DONE);
        assertThat(seen.get(1).getRequestMethod()).isEqualTo("GET");
    }

    @Test
    void aPaymentThatMovedNoWonIsNeverDone() {
        // The store's test channel answers PAID though no money moved.
        answer = paid("TEST", "KRW", 1900);
        assertThat(portOne.lookup("ord1").state()).isEqualTo(State.REVIEW);
        assertThat(gateway("api-secret", true).lookup("ord1").state()).isEqualTo(State.DONE);
        // 1900 of another currency is not 1900 won.
        answer = paid("LIVE", "USD", 1900);
        assertThat(portOne.lookup("ord1").state()).isEqualTo(State.REVIEW);
    }

    @Test
    void theOtherStatesAndErrorsAreReadOnTheSafeSide() {
        answer = "{\"status\":\"CANCELLED\",\"id\":\"ord1\",\"amount\":{\"total\":1900},\"currency\":\"KRW\"}";
        assertThat(portOne.lookup("ord1").state()).isEqualTo(State.CANCELED);
        answer = "{\"status\":\"PARTIAL_CANCELLED\",\"id\":\"ord1\"}";
        assertThat(portOne.lookup("ord1").state()).isEqualTo(State.REVIEW);
        answer = "{\"status\":\"FAILED\",\"id\":\"ord1\"}";
        assertThat(portOne.lookup("ord1").state()).isEqualTo(State.FAILED);
        for (String open : List.of("READY", "PAY_PENDING", "VIRTUAL_ACCOUNT_ISSUED", "SOMETHING_NEW")) {
            answer = "{\"status\":\"" + open + "\",\"id\":\"ord1\"}";
            assertThat(portOne.lookup("ord1").state()).isEqualTo(State.PENDING);
        }
        // No such payment: nobody paid for this order.
        status = 404;
        answer = "{\"type\":\"PAYMENT_NOT_FOUND\"}";
        assertThat(portOne.lookup("ord1").state()).isEqualTo(State.FAILED);
        // A wrong key or an outage says nothing about the payment.
        for (int undecided : new int[]{401, 403, 500, 502}) {
            status = undecided;
            answer = "{\"type\":\"UNAUTHORIZED\"}";
            assertThat(portOne.lookup("ord1").state()).isEqualTo(State.UNKNOWN);
        }
        status = 200;
        answer = "not json";
        assertThat(portOne.lookup("ord1").state()).isEqualTo(State.UNKNOWN);
        // Without a secret nothing is asked at all.
        int asked = seen.size();
        PortOneGateway keyless = gateway("", false);
        assertThat(keyless.ready()).isFalse();
        assertThat(keyless.lookup("ord1").state()).isEqualTo(State.UNKNOWN);
        assertThat(seen).hasSize(asked);
        assertThat(portOne.ready()).isTrue();
    }

    @Test
    void aRefundIsAskedForTheWholePaymentByItsNumber() {
        answer = "{\"cancellation\":{\"status\":\"SUCCEEDED\"}}";
        assertThat(portOne.cancel("ord1", "고객 환불 요청").state()).isEqualTo(State.CANCELED);
        assertThat(seen.get(0).getRequestMethod()).isEqualTo("POST");
        assertThat(seen.get(0).getRequestURI().getPath()).isEqualTo("/payments/ord1/cancel");
        assertThat(seen.get(0).getRequestHeaders().getFirst("Authorization")).isEqualTo("PortOne api-secret");
        assertThat(bodies.get(0)).isEqualTo("{\"reason\":\"고객 환불 요청\"}");
        status = 409;
        answer = "{\"type\":\"PAYMENT_ALREADY_CANCELLED\"}";
        assertThat(portOne.cancel("ord1", "again").state()).isEqualTo(State.FAILED);
        // The card company did not answer: not a refusal.
        status = 502;
        answer = "{\"type\":\"PG_PROVIDER\"}";
        assertThat(portOne.cancel("ord1", "again").state()).isEqualTo(State.UNKNOWN);
    }

    private static String sign(String id, String timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
        return "v1," + Base64.getEncoder().encodeToString(
                mac.doFinal((id + "." + timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void onlyAMessageSignedWithOurWebhookSecretAndSentJustNowIsGenuine() throws Exception {
        String body = "{\"type\":\"Transaction.Paid\",\"data\":{\"paymentId\":\"ord1\"}}";
        String now = String.valueOf(Instant.now().getEpochSecond());
        String good = sign("msg_1", now, body);
        assertThat(portOne.genuine(body, "msg_1", now, good)).isTrue();
        // A key being changed over is sent as several signatures; one of them matching is enough.
        assertThat(portOne.genuine(body, "msg_1", now, "v1,AAAA v2,zzzz " + good)).isTrue();

        assertThat(portOne.genuine(body.replace("ord1", "ord2"), "msg_1", now, good)).isFalse();
        assertThat(portOne.genuine(body, "msg_2", now, good)).isFalse();
        assertThat(portOne.genuine(body, "msg_1", now, good.substring(3))).isFalse();
        assertThat(portOne.genuine(body, "msg_1", now, "v1,not base64!")).isFalse();
        assertThat(portOne.genuine(body, null, now, good)).isFalse();
        assertThat(portOne.genuine(body, "msg_1", now, null)).isFalse();
        assertThat(portOne.genuine(body, "msg_1", "yesterday", good)).isFalse();
        // A true message kept and sent again later.
        String old = String.valueOf(Instant.now().getEpochSecond() - 600);
        assertThat(portOne.genuine(body, "msg_1", old, sign("msg_1", old, body))).isFalse();
        // No webhook secret: nothing can be told apart, so payments are not taken at all.
        PortOneGateway secretless = new PortOneGateway("http://127.0.0.1:1", "api-secret", "", false, Duration.ofSeconds(1));
        assertThat(secretless.genuine(body, "msg_1", now, good)).isFalse();
        assertThat(secretless.ready()).isFalse();
    }
}
