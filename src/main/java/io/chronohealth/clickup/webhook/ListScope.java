package io.chronohealth.clickup.webhook;

import io.chronohealth.clickup.audit.AuditProperties;
import io.chronohealth.clickup.client.ClickUpClient;
import io.chronohealth.clickup.client.ClickUpClientFactory;
import io.chronohealth.clickup.client.dto.Task;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * What the app manages: tasks on {@code app.audit.list-ids} (the Product list), except those {@link ExcludedTags}
 * leaves out (tagged tech, or inside such a task). Events for other tasks reach no rule or workflow. No lists means the
 * whole Workspace.
 * <p>
 * A task read from ClickUp (for its list and tags) is reused for a short while, so a burst of events on it costs one
 * call; it's never remembered for long, since a task can move to another list or get its tags changed at any time.
 * It's forgotten at once when its tags change or it moves.
 */
@Component
public class ListScope {

    static final String TAG_EVENT = "taskTagUpdated";
    static final String MOVED_EVENT = "taskMoved";

    private static final int MAX_REMEMBERED = 5_000;
    private static final Duration TAGS_FRESH_FOR = Duration.ofSeconds(30);

    private final ClickUpClientFactory clientFactory;
    private final List<String> listIds;
    private final ExcludedTags excludedTags;
    private final Clock clock;
    private final Map<String, Read> recentTasks = remembered();

    public ListScope(ClickUpClientFactory clientFactory, AuditProperties properties, ExcludedTags excludedTags,
                     Clock clock) {
        this.clientFactory = clientFactory;
        this.listIds = properties.listIdsOrEmpty();
        this.excludedTags = excludedTags;
        this.clock = clock;
    }

    public boolean isRestricted() {
        return !listIds.isEmpty() || !excludedTags.isEmpty();
    }

    public boolean covers(ClickUpEvent event) {
        if (!isRestricted() || event.taskId() == null) {
            return true;
        }
        if (TAG_EVENT.equals(event.type()) || MOVED_EVENT.equals(event.type())) {
            recentTasks.remove(event.taskId());
        }
        ClickUpClient client = clientFactory.forWorkspace(event.workspaceId());
        Task task = task(client, event.taskId());
        if (!listIds.isEmpty() && (task.list() == null || !listIds.contains(task.list().id()))) {
            return false;
        }
        return excludedTags.isEmpty() || !excludedTags.excludes(task, id -> task(client, id));
    }

    private Task task(ClickUpClient client, String taskId) {
        Instant now = clock.instant();
        Read read = recentTasks.get(taskId);
        if (read == null || read.at().plus(TAGS_FRESH_FOR).isBefore(now)) {
            read = new Read(client.getTask(taskId), now);
            recentTasks.put(taskId, read);
        }
        return read.task();
    }

    private static <V> Map<String, V> remembered() {
        return Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > MAX_REMEMBERED;
            }
        });
    }

    private record Read(Task task, Instant at) {
    }
}
