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
 * A task's list is read from ClickUp once and remembered (tasks rarely move lists), so the many events that concern
 * no rule don't each cost a call. Tags change more often: a task read for them is reused for a short while, and
 * forgotten as soon as its tags change.
 */
@Component
public class ListScope {

    static final String TAG_EVENT = "taskTagUpdated";

    private static final int MAX_REMEMBERED = 5_000;
    private static final Duration TAGS_FRESH_FOR = Duration.ofSeconds(30);

    private final ClickUpClientFactory clientFactory;
    private final List<String> listIds;
    private final ExcludedTags excludedTags;
    private final Clock clock;
    private final Map<String, String> listOfTask = remembered();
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
        if (TAG_EVENT.equals(event.type())) {
            recentTasks.remove(event.taskId());
        }
        ClickUpClient client = clientFactory.forWorkspace(event.workspaceId());
        if (!listIds.isEmpty()) {
            String listId = listOfTask.get(event.taskId());
            if (listId == null) {
                Task task = task(client, event.taskId());
                listId = task.list() == null ? "" : task.list().id();
                listOfTask.put(event.taskId(), listId);
            }
            if (!listIds.contains(listId)) {
                return false;
            }
        }
        return excludedTags.isEmpty() || !excludedTags.excludes(task(client, event.taskId()), id -> task(client, id));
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
