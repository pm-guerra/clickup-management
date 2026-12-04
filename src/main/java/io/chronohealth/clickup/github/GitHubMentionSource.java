package io.chronohealth.clickup.github;

import java.util.Arrays;
import java.util.Optional;

/**
 * Where on a pull request the bot was mentioned; {@link #id} is the mention's {@code source}.
 */
public enum GitHubMentionSource {

    /** In the pull request's conversation. */
    PR_COMMENT("gh_pr_comment", "#issuecomment-"),
    /** On a line of the diff. */
    LINE_COMMENT("gh_line_comment", "#discussion_r"),
    /** In the text of a submitted review. */
    REVIEW("gh_review", "#pullrequestreview-");

    private final String id;
    private final String anchor;

    GitHubMentionSource(String id, String anchor) {
        this.id = id;
        this.anchor = anchor;
    }

    public static Optional<GitHubMentionSource> of(String id) {
        return Arrays.stream(values()).filter(s -> s.id.equals(id)).findFirst();
    }

    public static String pullRequestUrl(String repo, int prNumber) {
        return "https://github.com/" + repo + "/pull/" + prNumber;
    }

    public String id() {
        return id;
    }

    public String url(String repo, int prNumber, String itemId) {
        return pullRequestUrl(repo, prNumber) + anchor + itemId;
    }
}
