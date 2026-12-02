package aurora.supply_wok.gateway;

import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import javax.crypto.SecretKey;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
class GatewayResilienceAndCorrelationTest {

    private static final String TEST_SECRET = "local-dev-secret-key-change-me-12345678901234567890";
    private static final String CORRELATION_HEADER = "X-Correlation-Id";

    private static HttpServer mockOperationsServer;
    private static HttpServer mockPurchasingServer;
    private static int mockOperationsPort;
    private static int mockPurchasingPort;
    private static int unreachableInventoryPort;

    private static final AtomicReference<String> capturedUpstreamCorrelationId = new AtomicReference<>();
    private static final AtomicInteger operationsCallCount = new AtomicInteger(0);
    private static final AtomicInteger purchasingCallCount = new AtomicInteger(0);

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @BeforeAll
    static void startMockServers() throws IOException {
        mockOperationsServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockOperationsPort = mockOperationsServer.getAddress().getPort();
        mockOperationsServer.createContext("/api/v1/tables", exchange -> {
            operationsCallCount.incrementAndGet();
            capturedUpstreamCorrelationId.set(exchange.getRequestHeaders().getFirst(CORRELATION_HEADER));
            byte[] response = "[{\"id\":1,\"number\":5,\"status\":\"FREE\"}]".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response);
            }
        });
        mockOperationsServer.start();

        mockPurchasingServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockPurchasingPort = mockPurchasingServer.getAddress().getPort();
        mockPurchasingServer.createContext("/api/v1/suppliers", exchange -> {
            purchasingCallCount.incrementAndGet();
            byte[] response = "{\"error\":\"upstream overloaded\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(503, response.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response);
            }
        });
        mockPurchasingServer.start();

        try (ServerSocket socket = new ServerSocket(0)) {
            unreachableInventoryPort = socket.getLocalPort();
        }
    }

    @AfterAll
    static void stopMockServers() {
        if (mockOperationsServer != null) {
            mockOperationsServer.stop(0);
        }
        if (mockPurchasingServer != null) {
            mockPurchasingServer.stop(0);
        }
    }

    @BeforeEach
    void resetState() {
        capturedUpstreamCorrelationId.set(null);
        operationsCallCount.set(0);
        purchasingCallCount.set(0);
        circuitBreakerRegistry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("OPERATIONS_SERVICE_URL", () -> "http://127.0.0.1:" + mockOperationsPort);
        registry.add("PURCHASING_SERVICE_URL", () -> "http://127.0.0.1:" + mockPurchasingPort);
        registry.add("INVENTORY_SERVICE_URL", () -> "http://127.0.0.1:" + unreachableInventoryPort);
    }

    private String validJwt() {
        SecretKey key = Keys.hmacShaKeyFor(TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject("gateway-test@supplywok.com")
                .issuedAt(new Date(now))
                .expiration(new Date(now + 60_000))
                .signWith(key)
                .compact();
    }

    @Test
    void shouldGenerateAndPropagateCorrelationIdToUpstreamAndResponse() {
        String token = validJwt();

        var result = webTestClient.get()
                .uri("/api/v1/tables")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists(CORRELATION_HEADER)
                .expectBody(String.class)
                .returnResult();

        String responseCorrelationId = result.getResponseHeaders().getFirst(CORRELATION_HEADER);
        assertThat(responseCorrelationId).isNotBlank();
        assertThatNoException().isThrownBy(() -> UUID.fromString(responseCorrelationId));
        assertThat(operationsCallCount.get()).isEqualTo(1);
        assertThat(capturedUpstreamCorrelationId.get()).isEqualTo(responseCorrelationId);
    }

    @Test
    void shouldGenerateDistinctCorrelationIdsPerRequest() {
        String token = validJwt();

        String firstId = webTestClient.get()
                .uri("/api/v1/tables")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseHeaders()
                .getFirst(CORRELATION_HEADER);

        String secondId = webTestClient.get()
                .uri("/api/v1/tables")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseHeaders()
                .getFirst(CORRELATION_HEADER);

        assertThat(firstId).isNotBlank();
        assertThat(secondId).isNotBlank();
        assertThat(firstId).isNotEqualTo(secondId);
    }

    @Test
    void shouldIncludeCorrelationIdOnUnauthorizedResponse() {
        String correlationId = webTestClient.get()
                .uri("/api/v1/tables")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().exists(CORRELATION_HEADER)
                .returnResult(String.class)
                .getResponseHeaders()
                .getFirst(CORRELATION_HEADER);

        assertThat(correlationId).isNotBlank();
        assertThatNoException().isThrownBy(() -> UUID.fromString(correlationId));
        assertThat(operationsCallCount.get()).isZero();
    }

    @Test
    void shouldReturn503ServiceUnavailableWithCorrelationIdWhenUpstreamIsUnreachable() {
        String token = validJwt();

        var result = webTestClient.get()
                .uri("/api/v1/supplies")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().exists(CORRELATION_HEADER)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.code").isEqualTo("DEPENDENCY_UNAVAILABLE")
                .jsonPath("$.correlationId").isNotEmpty()
                .returnResult();

        String headerCorrelationId = result.getResponseHeaders().getFirst(CORRELATION_HEADER);
        String body = new String(result.getResponseBody(), StandardCharsets.UTF_8);
        assertThat(headerCorrelationId).isNotBlank();
        assertThatNoException().isThrownBy(() -> UUID.fromString(headerCorrelationId));
        assertThat(body).contains(headerCorrelationId);
    }

    @Test
    void shouldOpenCircuitBreakerAfterMinimumCallsAndKeepOtherRoutesHealthy() {
        String token = validJwt();
        CircuitBreaker inventoryCb = circuitBreakerRegistry.circuitBreaker("inventory");
        CircuitBreaker operationsCb = circuitBreakerRegistry.circuitBreaker("operations");

        assertThat(inventoryCb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);

        for (int i = 0; i < 5; i++) {
            webTestClient.get()
                    .uri("/api/v1/supplies")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .exchange()
                    .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                    .expectBody()
                    .jsonPath("$.code").isEqualTo("DEPENDENCY_UNAVAILABLE");
        }

        assertThat(inventoryCb.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        // Subsequent call must short-circuit via open circuit breaker and still return 503 with correlationId
        webTestClient.get()
                .uri("/api/v1/supplies")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().exists(CORRELATION_HEADER)
                .expectBody()
                .jsonPath("$.code").isEqualTo("DEPENDENCY_UNAVAILABLE")
                .jsonPath("$.correlationId").isNotEmpty();

        // Isolated upstream (operations) remains CLOSED and responds 200 OK
        assertThat(operationsCb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        webTestClient.get()
                .uri("/api/v1/tables")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists(CORRELATION_HEADER);
    }

    @Test
    void shouldTriggerFallbackOnUpstream503AndShortCircuitWithoutCallingUpstreamWhenOpen() {
        String token = validJwt();
        CircuitBreaker purchasingCb = circuitBreakerRegistry.circuitBreaker("purchasing");

        for (int i = 0; i < 5; i++) {
            webTestClient.get()
                    .uri("/api/v1/suppliers")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .exchange()
                    .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                    .expectHeader().exists(CORRELATION_HEADER)
                    .expectBody()
                    .jsonPath("$.code").isEqualTo("DEPENDENCY_UNAVAILABLE");
        }

        assertThat(purchasingCallCount.get()).isEqualTo(5);
        assertThat(purchasingCb.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        // Once OPEN, the 6th request must fail fast via fallback without hitting the upstream
        webTestClient.get()
                .uri("/api/v1/suppliers")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().exists(CORRELATION_HEADER)
                .expectBody()
                .jsonPath("$.code").isEqualTo("DEPENDENCY_UNAVAILABLE")
                .jsonPath("$.correlationId").isNotEmpty();

        assertThat(purchasingCallCount.get()).isEqualTo(5);
    }
}
