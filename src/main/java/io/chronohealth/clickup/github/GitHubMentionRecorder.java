package io.chronohealth.clickup.github;

import io.chronohealth.clickup.mention.MentionRepository;
import io.chronohealth.clickup.mention.MentionRepository.NewGitHubMention;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * Records the bot's mentions in GitHub webhook deliveries: new comments in a pull request's conversation, new comments
 * on a line of its diff, and submitted reviews. The bot's own comments and issues (not pull requests) are left out.
 */
@Service
public class GitHubMentionRecorder {

    private static final Logger log = LoggerFactory.getLogger(GitHubMentionRecorder.class);

    private final MentionRepository repository;
    private final GitHubProperties properties;
    private final Clock clock;
    private final Pattern mention;

    public GitHubMentionRecorder(MentionRepository repository, GitHubProperties properties, Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.clock = clock;
        this.mention = Pattern.compile("(?<![\\w/@.-])@" + Pattern.quote(String.valueOf(properties.botLogin()))
                + "(?![\\w-])", Pattern.CASE_INSENSITIVE);
    }

    /**
     * @param event   the {@code X-GitHub-Event} header
     * @param payload the delivery
     * @return true if it held a new mention
     */
    public boolean record(String event, JsonNode payload) {
        Optional<Found> found = find(event == null ? "" : event, payload);
        if (found.isEmpty()) {
            return false;
        }
        Found f = found.get();
        JsonNode author = f.item().path("user");
        if (!mentionsTheBot(f.item().path("body").asString(null))
                || properties.botLogin().equalsIgnoreCase(author.path("login").asString(""))) {
            return false;
        }
        String repo = payload.path("repository").path("full_name").asString(null);
        String itemId = f.item().path("id").asString(null);
        if (repo == null || itemId == null || f.prNumber() <= 0) {
            return false;
        }
        Long authorId = author.path("id").isNumber() ? author.path("id").asLong() : null;
        boolean recorded = repository.recordGitHub(new NewGitHubMention(f.source().id(), itemId, repo, f.prNumber(),
                authorId, when(f.item())));
        if (recorded) {
            log.info("Bot mentioned on GitHub: {} {} on {}#{} (by user {})", f.source().id(), itemId, repo,
                    f.prNumber(), authorId);
        }
        return recorded;
    }

    boolean mentionsTheBot(String text) {
        return text != null && mention.matcher(text).find();
    }

    private static Optional<Found> find(String event, JsonNode payload) {
        String action = payload.path("action").asString("");
        return switch (event) {
            case "issue_comment" -> "created".equals(action) && payload.path("issue").has("pull_request")
                    ? Optional.of(new Found(GitHubMentionSource.PR_COMMENT, payload.path("comment"),
                            payload.path("issue").path("number").asInt(0)))
                    : Optional.empty();
            case "pull_request_review_comment" -> "created".equals(action)
                    ? Optional.of(new Found(GitHubMentionSource.LINE_COMMENT, payload.path("comment"),
                            payload.path("pull_request").path("number").asInt(0)))
                    : Optional.empty();
            case "pull_request_review" -> "submitted".equals(action)
                    ? Optional.of(new Found(GitHubMentionSource.REVIEW, payload.path("review"),
                            payload.path("pull_request").path("number").asInt(0)))
                    : Optional.empty();
            default -> Optional.empty();
        };
    }

    private Instant when(JsonNode item) {
        String at = item.path("created_at").asString(item.path("submitted_at").asString(null));
        try {
            return at == null ? clock.instant() : Instant.parse(at);
        } catch (DateTimeParseException _) {
            return clock.instant();
        }
    }

    private record Found(GitHubMentionSource source, JsonNode item, int prNumber) {
    }
}
