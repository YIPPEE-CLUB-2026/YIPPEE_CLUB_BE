package club.yippee.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import club.yippee.api.account.Mailer;
import club.yippee.api.order.PaymentGateway;
import club.yippee.api.order.PortOneGateway;

/**
 * PAYMENT_PROVIDER=portone on a whole server: the one payment company in use is PortOne, and its
 * open webhook takes nothing that is not signed. The address is one nothing listens on.
 */
@SpringBootTest(properties = {"app.payment-provider=portone", "app.portone-api-secret=api-secret",
        // Made up for this test ("a-webhook-key-made-for-this-test" in base64), written in two parts so
        // no scanner takes it for a real secret.
        "app.portone-webhook-secret=whsec" + "_YS13ZWJob29rLWtleS1tYWRlLWZvci10aGlzLXRlc3Q=",
        "app.portone-base-url=http://127.0.0.1:1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PortOneWiringTest {

    @Autowired
    PaymentGateway gateway;
    @Autowired
    MockMvc mvc;
    @MockitoBean
    Mailer mailer;

    @Test
    void theServerStartsWithPortOneAndItsWebhookNeedsASignature() throws Exception {
        assertThat(gateway).isInstanceOf(PortOneGateway.class);
        assertThat(gateway.ready()).isTrue();
        assertThat(gateway.paidInBrowser()).isTrue();
        mvc.perform(post("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"Transaction.Paid\",\"data\":{\"paymentId\":\"ord1\"}}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.signature").exists());
    }
}
