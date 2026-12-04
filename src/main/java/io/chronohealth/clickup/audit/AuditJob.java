package io.chronohealth.clickup.audit;

import io.chronohealth.clickup.audit.AuditRepository.Violation;
import io.chronohealth.clickup.client.ClickUpApiException;
import io.chronohealth.clickup.client.ClickUpClient;
import io.chronohealth.clickup.client.ClickUpClient.TaskPage;
import io.chronohealth.clickup.client.ClickUpClientFactory;
import io.chronohealth.clickup.client.dto.Task;
import io.chronohealth.clickup.config.ClickUpProperties;
import io.chronohealth.clickup.event.EventRepository;
import io.chronohealth.clickup.event.StoredEvent;
import io.chronohealth.clickup.webhook.ClickUpEvent;
import io.chronohealth.clickup.webhook.ExcludedTags;
import io.chronohealth.clickup.workflow.TaskTypeResolver;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Hourly audit: fetches the tasks updated since the previous run, checks each against every enabled
 * {@link AuditRule}, records findings, and sends a direct message listing the new ones (nothing is sent when there's
 * nothing new). A finding is reported once; it's resolved when a later run sees the task complying.
 * <p>
 * The window only advances after the tasks were checked; a failed run is retried on the next trigger. Sending the
 * message is best-effort: unsent findings stay unnotified and go out with the next run.
 */
@Service
public class AuditJob {

    private static final Logger log = LoggerFactory.getLogger(AuditJob.class);

    private final ClickUpClientFactory clientFactory;
    private final TaskTypeResolver taskTypes;
    private final AuditRepository repository;
    private final AuditNotifier notifier;
    private final List<AuditRule> rules;
    private final List<AuditEventRule> eventRules;
    private final EventRepository events;
    private final JsonMapper jsonMapper;
    private final AuditProperties properties;
    private final ClickUpProperties clickUpProperties;
    private final ExcludedTags excludedTags;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public AuditJob(ClickUpClientFactory clientFactory, TaskTypeResolver taskTypes, AuditRepository repository,
                    AuditNotifier notifier, List<AuditRule> rules, List<AuditEventRule> eventRules,
                    EventRepository events, JsonMapper jsonMapper, AuditProperties properties,
                    ClickUpProperties clickUpProperties, ExcludedTags excludedTags, Clock clock) {
        this.clientFactory = clientFactory;
        this.taskTypes = taskTypes;
        this.repository = repository;
        this.notifier = notifier;
        this.rules = rules;
        this.eventRules = eventRules;
        this.events = events;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
        this.clickUpProperties = clickUpProperties;
        this.excludedTags = excludedTags;
        this.clock = clock;
    }

    public RunResult run() {
        if (!properties.enabled()) {
            return RunResult.notRun();
        }
        if (!running.compareAndSet(false, true)) {
            log.info("Audit skipped: previous run still in progress");
            return RunResult.notRun();
        }
        try {
            return audit();
        } finally {
            running.set(false);
        }
    }

    private RunResult audit() {
        OffsetDateTime runStart = OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime from = repository.lastCheckedUntil()
                .map(last -> last.minus(properties.overlap()))
                .orElse(runStart.minus(properties.initialLookback()));

        String workspaceId = clickUpProperties.workspaceId();
        ClickUpClient client = clientFactory.forWorkspace(workspaceId);
        AuditContext context = new AuditContext(client, workspaceId, taskTypes, properties.apiPacing());
        List<AuditRule> active = rules.stream().filter(AuditRule::enabled).toList();

        Map<String, String> taskNames = new HashMap<>();
        int checked = 0;
        int skippedChecks = 0;
        for (int page = 0; page < properties.maxPages(); page++) {
            TaskPage result = client.getTasksUpdatedSince(workspaceId, from.toInstant(), properties.listIdsOrEmpty(), page);
            result.tasksOrEmpty().forEach(context::remember);
            for (Task task : result.tasksOrEmpty()) {
                if (isExcluded(task, context)) {
                    continue;
                }
                taskNames.put(task.id(), task.name() == null ? task.id() : task.name());
                for (AuditRule rule : active) {
                    try {
                        repository.reconcile(rule.id(), task.id(), rule.check(task, context));
                    } catch (ClickUpApiException e) {
                        // E.g. a related task was deleted or isn't visible: skip this check, keep the run going.
                        skippedChecks++;
                        log.warn("Audit rule {} skipped task {}: {}", rule.id(), task.id(), e.getMessage());
                    }
                }
                checked++;
            }
            if (result.isLastPage()) {
                break;
            }
        }
        repository.saveLastCheckedUntil(runStart);
        int wrongChanges = checkChanges(context, runStart, taskNames);

        List<Violation> fresh = repository.findOpenUnnotified();
        if (!fresh.isEmpty()) {
            try {
                notifier.send(client, workspaceId, fresh, taskNames);
                repository.markNotified(fresh.stream().map(Violation::id).toList());
                repository.closeReportedEventFindings();
            } catch (RuntimeException e) {
                log.warn("Audit report not sent ({}); will retry with the next run", e.getClass().getSimpleName());
            }
        }
        log.info("Audit: {} task(s) checked since {} ({} check(s) skipped), {} wrong change(s), {} new issue(s), "
                + "{} open in total", checked, from, skippedChecks, wrongChanges, fresh.size(), repository.findOpen().size());
        return new RunResult(false, checked, fresh.size());
    }

    /**
     * Runs the event rules on the changes received since the previous run. The very first run only sets the starting
     * point: changes are checked from then on, not retroactively.
     */
    private int checkChanges(AuditContext context, OffsetDateTime runStart, Map<String, String> taskNames) {
        List<AuditEventRule> active = eventRules.stream().filter(AuditEventRule::enabled).toList();
        Optional<OffsetDateTime> since = repository.eventsCheckedUntil();
        if (since.isEmpty() || active.isEmpty()) {
            repository.saveEventsCheckedUntil(runStart);
            return 0;
        }
        List<String> types = active.stream().flatMap(r -> r.eventTypes().stream()).distinct().toList();
        int found = 0;
        // ClickUp sends some changes twice (e.g. a priority change as taskPriorityUpdated and taskUpdated).
        Set<String> reported = new HashSet<>();
        for (StoredEvent stored : events.findReceivedBetween(types, since.get(), runStart)) {
            ClickUpEvent event = jsonMapper.readValue(stored.payload(), ClickUpEvent.class);
            if (!onManagedList(event, context)) {
                continue;
            }
            for (AuditEventRule rule : active) {
                if (!rule.eventTypes().contains(event.type())) {
                    continue;
                }
                try {
                    List<String> findings = rule.check(event, context);
                    for (int i = 0; i < findings.size(); i++) {
                        if (!reported.add(rule.id() + "|" + event.taskId() + "|" + findings.get(i))) {
                            continue;
                        }
                        repository.recordEventFinding(rule.id(), stored.id(), i, event.taskId(), findings.get(i));
                        found++;
                    }
                    if (!findings.isEmpty()) {
                        Task task = context.task(event.taskId());
                        taskNames.putIfAbsent(task.id(), task.name() == null ? task.id() : task.name());
                    }
                } catch (ClickUpApiException e) {
                    // E.g. the task was deleted since: nothing to check.
                    log.warn("Audit rule {} skipped event {} (task {}): {}", rule.id(), stored.id(), event.taskId(),
                            e.getMessage());
                }
            }
        }
        repository.saveEventsCheckedUntil(runStart);
        return found;
    }

    /**
     * Events are stored for the whole Workspace (mentions work anywhere), but only changes on the managed lists are
     * policed, and never on tasks tagged out of scope (tech). The task's current list and tags count.
     */
    private boolean onManagedList(ClickUpEvent event, AuditContext context) {
        List<String> listIds = properties.listIdsOrEmpty();
        if ((listIds.isEmpty() && excludedTags.isEmpty()) || event.taskId() == null) {
            return true;
        }
        try {
            Task task = context.task(event.taskId());
            return (listIds.isEmpty() || task.list() != null && listIds.contains(task.list().id()))
                    && !isExcluded(task, context);
        } catch (ClickUpApiException e) {
            // E.g. the task was deleted since: nothing to check.
            log.warn("Audit skipped event for task {}: {}", event.taskId(), e.getMessage());
            return false;
        }
    }

    private boolean isExcluded(Task task, AuditContext context) {
        try {
            return excludedTags.excludes(task, context::task);
        } catch (ClickUpApiException e) {
            // A task it's inside can't be read: check it anyway.
            return false;
        }
    }

    public record RunResult(boolean skipped, int tasksChecked, int newIssues) {

        static RunResult notRun() {
            return new RunResult(true, 0, 0);
        }
    }
}
