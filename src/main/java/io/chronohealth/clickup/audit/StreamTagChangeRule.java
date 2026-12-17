package io.chronohealth.clickup.audit;

import io.chronohealth.clickup.audit.TaskKinds.Classification;
import io.chronohealth.clickup.client.dto.Tag;
import io.chronohealth.clickup.client.dto.Task;
import io.chronohealth.clickup.webhook.ClickUpEvent;
import io.chronohealth.clickup.webhook.ClickUpWebhookPayload.HistoryItem;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Who may add or remove the stream tags (backend / web / mobile), including when creating a task: see
 * {@link Permissions#canChangeStreamTags}.
 * <p>
 * A creation carries no tag changes, so its stream tags are read from the task as it is now: the ones an enforced
 * person set are already gone (see {@link EnforcementGuard}), so only those still there are reported.
 */
@Component
public class StreamTagChangeRule implements AuditEventRule {

    static final String ADDED = "tag";
    static final String REMOVED = "tag_removed";
    static final String CREATION = "task_creation";

    private final People people;
    private final TaskKinds kinds;
    private final Permissions permissions;
    private final AuditProperties.Toggle config;

    public StreamTagChangeRule(People people, TaskKinds kinds, Permissions permissions, AuditProperties properties) {
        this.people = people;
        this.kinds = kinds;
        this.permissions = permissions;
        this.config = properties.rules().streamTagChange();
    }

    @Override
    public String id() {
        return "stream-tag-change";
    }

    @Override
    public boolean enabled() {
        return config.enabled();
    }

    @Override
    public List<String> eventTypes() {
        return List.of("taskTagUpdated", "taskCreated");
    }

    @Override
    public List<String> check(ClickUpEvent event, AuditContext context) {
        List<String> findings = new ArrayList<>();
        for (HistoryItem item : event.historyItems()) {
            if (CREATION.equals(item.field())) {
                findings.addAll(checkCreation(event, item, context));
                continue;
            }
            boolean added = ADDED.equals(item.field());
            if (!added && !REMOVED.equals(item.field())) {
                continue;
            }
            Long userId = item.user() == null ? null : item.user().id();
            // The changed tags are in "after"; for removals fall back to "before" if ClickUp sent them there.
            List<String> tags = changedStreamTags(item);
            if (tags.isEmpty() || permissions.canChangeStreamTags(userId, () -> kind(event, context))) {
                continue;
            }
            String whoMayTag = permissions.whoMayTag(kind(event, context));
            for (String tag : tags) {
                findings.add(people.describe(userId) + (added ? " added" : " removed") + " the '" + tag
                        + "' tag. " + whoMayTag
                        + (people.isEnforced(userId) ? " Undone automatically." : ""));
            }
        }
        return findings;
    }

    private List<String> checkCreation(ClickUpEvent event, HistoryItem item, AuditContext context) {
        Long userId = item.user() == null ? null : item.user().id();
        if (permissions.canChangeStreamTags(userId, () -> kind(event, context))) {
            return List.of();
        }
        Task task = context.task(event.taskId());
        if (task == null || task.tags() == null) {
            return List.of();
        }
        return task.tags().stream()
                .map(Tag::name)
                .filter(kinds::isStreamTag)
                .map(t -> people.describe(userId) + " created it with the '" + t.trim().toLowerCase(java.util.Locale.ROOT)
                        + "' tag. " + permissions.whoMayTag(kinds.classify(task, context)))
                .toList();
    }

    private Classification kind(ClickUpEvent event, AuditContext context) {
        return kinds.classify(context.task(event.taskId()), context);
    }

    /**
     * Stream tags added or removed by this history item. The changed tags are in "after"; for removals fall back to
     * "before" if ClickUp sent them there.
     */
    List<String> changedStreamTags(HistoryItem item) {
        List<String> tags = streamTags(item.after());
        if (REMOVED.equals(item.field()) && tags.isEmpty()) {
            tags = streamTags(item.before());
        }
        return tags;
    }

    private List<String> streamTags(JsonNode node) {
        List<String> tags = new ArrayList<>();
        if (node == null || node.isNull() || node.isMissingNode()) {
            return tags;
        }
        Iterable<JsonNode> values = node.isArray() ? node : List.of(node);
        for (JsonNode tag : values) {
            String name = tag.isString() ? tag.asString() : tag.path("name").asString(null);
            if (kinds.isStreamTag(name)) {
                tags.add(name.trim().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return tags;
    }
}
