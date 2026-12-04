package io.chronohealth.clickup.webhook;

import io.chronohealth.clickup.client.dto.Tag;
import io.chronohealth.clickup.client.dto.Task;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Tasks the app leaves alone: those carrying one of {@code app.scope.excluded-tags} (e.g. tech), and everything
 * inside them. No rule, undo, workflow, audit or reconcile touches them; mentions of the bot still work.
 */
@Component
public class ExcludedTags {

    private static final int MAX_DEPTH = 6;

    private final Set<String> tags;

    public ExcludedTags(Properties properties) {
        this.tags = new HashSet<>();
        properties.excludedTagsOrEmpty().forEach(t -> tags.add(normalize(t)));
    }

    public boolean isEmpty() {
        return tags.isEmpty();
    }

    /**
     * @param task    the task, with its tags
     * @param parents reads a task by id, to check the tasks it's inside
     */
    public boolean excludes(Task task, Function<String, Task> parents) {
        if (tags.isEmpty()) {
            return false;
        }
        Task current = task;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (tagged(current)) {
                return true;
            }
            current = current.parent() == null ? null : parents.apply(current.parent());
        }
        return false;
    }

    private boolean tagged(Task task) {
        List<Tag> taskTags = task.tags() == null ? List.of() : task.tags();
        return taskTags.stream().anyMatch(t -> t != null && t.name() != null && tags.contains(normalize(t.name())));
    }

    private static String normalize(String tag) {
        return tag.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * @param excludedTags tasks with any of these tags, and everything inside them, are out of the app's scope
     */
    @ConfigurationProperties("app.scope")
    public record Properties(List<String> excludedTags) {

        public List<String> excludedTagsOrEmpty() {
            return excludedTags == null ? List.of() : excludedTags;
        }
    }
}
