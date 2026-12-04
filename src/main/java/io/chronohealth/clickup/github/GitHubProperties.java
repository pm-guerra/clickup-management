package io.chronohealth.clickup.github;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * GitHub pull request comments that mention the bot (all repositories of the organization's webhook).
 *
 * @param webhookSecret secret of the organization webhook, checked against {@code X-Hub-Signature-256}; mentions
 *                      aren't picked up while it's empty
 * @param botLogin      the bot's GitHub login: comments mentioning {@code @<login>} wake the agent, its own comments
 *                      never do
 */
@ConfigurationProperties("app.github")
public record GitHubProperties(
        String webhookSecret,
        String botLogin
) {

    public boolean enabled() {
        return isSet(webhookSecret) && isSet(botLogin);
    }

    @Override
    public String toString() {
        return "GitHubProperties[webhookSecret=" + (isSet(webhookSecret) ? "***" : "") + ", botLogin=" + botLogin
                + "]";
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
