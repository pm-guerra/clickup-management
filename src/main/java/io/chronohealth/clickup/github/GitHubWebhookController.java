package io.chronohealth.clickup.github;

import io.chronohealth.clickup.webhook.WebhookSignatureVerifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Receives the GitHub organization webhook (issue comments, pull request reviews and review comments). Mentions of
 * the bot are recorded here and sent to the agent by the once-a-minute run, like ClickUp mentions.
 */
@RestController
public class GitHubWebhookController {

    public static final String PATH = "/github/webhook";

    private static final Logger log = LoggerFactory.getLogger(GitHubWebhookController.class);
    private static final String SIGNATURE_PREFIX = "sha256=";

    private final GitHubProperties properties;
    private final GitHubMentionRecorder recorder;
    private final WebhookSignatureVerifier signatures;
    private final JsonMapper jsonMapper;

    public GitHubWebhookController(GitHubProperties properties, GitHubMentionRecorder recorder,
                                   WebhookSignatureVerifier signatures, JsonMapper jsonMapper) {
        this.properties = properties;
        this.recorder = recorder;
        this.signatures = signatures;
        this.jsonMapper = jsonMapper;
    }

    /**
     * Takes the body as raw bytes: the signature is computed over the exact bytes GitHub sent.
     */
    @PostMapping(PATH)
    public ResponseEntity<Void> receive(@RequestBody byte[] rawBody,
                                        @RequestHeader(name = "X-Hub-Signature-256", required = false) String signature,
                                        @RequestHeader(name = "X-GitHub-Event", required = false) String event,
                                        @RequestHeader(name = "X-GitHub-Delivery", required = false) String delivery) {
        if (!properties.enabled()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        if (!isSigned(rawBody, signature)) {
            log.warn("GitHub delivery {} rejected: bad signature", delivery);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        JsonNode payload;
        try {
            payload = jsonMapper.readTree(rawBody);
        } catch (JacksonException _) {
            return ResponseEntity.badRequest().build();
        }
        recorder.record(event, payload);
        return ResponseEntity.ok().build();
    }

    private boolean isSigned(byte[] rawBody, String signature) {
        if (signature == null || !signature.startsWith(SIGNATURE_PREFIX)) {
            return false;
        }
        byte[] expected = signatures.sign(rawBody, properties.webhookSecret()).getBytes(StandardCharsets.US_ASCII);
        byte[] provided = signature.substring(SIGNATURE_PREFIX.length()).trim().toLowerCase()
                .getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, provided);
    }
}
