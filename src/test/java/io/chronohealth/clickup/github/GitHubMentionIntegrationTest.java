package io.chronohealth.clickup.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import io.chronohealth.clickup.client.ClickUpClient;
import io.chronohealth.clickup.client.ClickUpClientFactory;
import io.chronohealth.clickup.mention.MentionForwarder;
import io.chronohealth.clickup.webhook.WebhookSignatureVerifier;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@ActiveProfiles("test")
class GitHubMentionIntegrationTest {

    private static final String SECRET = "gh-secret";
    private static final String REPO = "Chrono-Health/octo-web";
    private static final List<String> agentBodies = new CopyOnWriteArrayList<>();
    private static final HttpServer agent = startAgent();

    @Autowired
    private GitHubWebhookController controller;
    @Autowired
    private MentionForwarder forwarder;
    @Autowired
    private WebhookSignatureVerifier signatures;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private JsonMapper jsonMapper;
    @MockitoBean
    private ClickUpClientFactory clickUp;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.github.webhook-secret", () -> SECRET);
        registry.add("app.mentions.forward.url", () -> "http://localhost:" + agent.getAddress().getPort() + "/fire");
        registry.add("app.mentions.forward.token", () -> "routine-token");
    }

    @AfterAll
    static void stopAgent() {
        agent.stop(0);
    }

    @BeforeEach
    void setUp() {
        jdbc.sql("delete from octo_mention").update();
        agentBodies.clear();
        when(clickUp.forWorkspace(anyString())).thenReturn(mock(ClickUpClient.class));
    }

    @Test
    void aPullRequestCommentMentioningTheBotWakesTheAgentWithTheLinks() {
        String body = """
                {"action":"created","issue":{"number":42,"pull_request":{"url":"x"}},
                 "comment":{"id":987,"body":"@octo-health-bot please rename this","user":{"id":7,"login":"zé"},
                            "created_at":"2026-12-04T10:00:00Z"},
                 "repository":{"full_name":"%s"}}""".formatted(REPO);

        assertThat(deliver("issue_comment", body).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(deliver("issue_comment", body).getStatusCode()).isEqualTo(HttpStatus.OK); // redelivery: no-op

        assertThat(forwarder.forwardPending()).isEqualTo(1);
        assertThat(agentBodies).hasSize(1);
        JsonNode sent = jsonMapper.readTree(jsonMapper.readTree(agentBodies.getFirst()).path("text").asString());
        assertThat(sent.path("source").asString()).isEqualTo("gh_pr_comment");
        assertThat(sent.path("repo").asString()).isEqualTo(REPO);
        assertThat(sent.path("pull_request").asInt()).isEqualTo(42);
        assertThat(sent.path("pull_request_url").asString()).isEqualTo("https://github.com/" + REPO + "/pull/42");
        assertThat(sent.path("url").asString())
                .isEqualTo("https://github.com/" + REPO + "/pull/42#issuecomment-987");
        assertThat(sent.path("author").path("id").asLong()).isEqualTo(7L);
        assertThat(sent.has("text")).isFalse();
        assertThat(forwarder.forwardPending()).isZero();
    }

    @Test
    void aLineCommentAndAReviewAreRecorded() {
        deliver("pull_request_review_comment", """
                {"action":"created","pull_request":{"number":5},"repository":{"full_name":"%s"},
                 "comment":{"id":11,"body":"Why? @Octo-Health-Bot","user":{"id":7,"login":"ze"}}}""".formatted(REPO));
        deliver("pull_request_review", """
                {"action":"submitted","pull_request":{"number":5},"repository":{"full_name":"%s"},
                 "review":{"id":12,"body":"@octo-health-bot fix the tests","user":{"id":7,"login":"ze"},
                           "submitted_at":"2026-12-04T10:00:00Z"}}""".formatted(REPO));

        assertThat(sources()).containsExactlyInAnyOrder("gh_line_comment", "gh_review");
    }

    @Test
    void otherCommentsAreIgnored() {
        // No mention; an e-mail-like text; the bot's own comment; an issue, not a pull request; an edit.
        deliver("issue_comment", prComment("created", "looks good", "ze", true));
        deliver("issue_comment", prComment("created", "ping me@octo-health-bot.io", "ze", true));
        deliver("issue_comment", prComment("created", "@octo-health-bot done", "octo-health-bot", true));
        deliver("issue_comment", prComment("created", "@octo-health-bot look", "ze", false));
        deliver("issue_comment", prComment("edited", "@octo-health-bot look", "ze", true));
        deliver("issue_comment", "{\"zen\":\"ping\"}");

        assertThat(sources()).isEmpty();
    }

    @Test
    void anUnsignedDeliveryIsRejected() {
        byte[] body = prComment("created", "@octo-health-bot look", "ze", true).getBytes(StandardCharsets.UTF_8);

        assertThat(controller.receive(body, "sha256=" + "0".repeat(64), "issue_comment", "d").getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controller.receive(body, null, "issue_comment", "d").getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(sources()).isEmpty();
    }

    private org.springframework.http.ResponseEntity<Void> deliver(String event, String body) {
        byte[] raw = body.getBytes(StandardCharsets.UTF_8);
        return controller.receive(raw, "sha256=" + signatures.sign(raw, SECRET), event, "delivery");
    }

    private static String prComment(String action, String text, String login, boolean onPullRequest) {
        return """
                {"action":"%s","issue":{"number":1%s},"repository":{"full_name":"%s"},
                 "comment":{"id":%d,"body":"%s","user":{"id":9,"login":"%s"}}}"""
                .formatted(action, onPullRequest ? ",\"pull_request\":{}" : "", REPO,
                        Math.abs((text + login + action).hashCode()), text, login);
    }

    private List<String> sources() {
        return jdbc.sql("select source from octo_mention").query(String.class).list();
    }

    private static HttpServer startAgent() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/fire", exchange -> {
                agentBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
