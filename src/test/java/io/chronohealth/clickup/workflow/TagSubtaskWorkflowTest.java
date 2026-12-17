package io.chronohealth.clickup.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.chronohealth.clickup.client.ClickUpClient;
import io.chronohealth.clickup.client.ClickUpClientFactory;
import io.chronohealth.clickup.client.dto.CustomField;
import io.chronohealth.clickup.client.dto.CustomFieldValue;
import io.chronohealth.clickup.client.dto.CustomTaskType;
import io.chronohealth.clickup.client.dto.IdRef;
import io.chronohealth.clickup.client.dto.NewSubtask;
import io.chronohealth.clickup.client.dto.Priority;
import io.chronohealth.clickup.client.dto.Tag;
import io.chronohealth.clickup.client.dto.Task;
import io.chronohealth.clickup.client.dto.TaskStatus;
import io.chronohealth.clickup.config.ClickUpProperties;
import io.chronohealth.clickup.webhook.ClickUpEvent;
import io.chronohealth.clickup.webhook.ClickUpWebhookPayload.HistoryItem;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class TagSubtaskWorkflowTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final ClickUpProperties.TagSubtaskRule BACKEND = new ClickUpProperties.TagSubtaskRule(
            "backend", List.of("Story", "Bug", "Change"), "Backend | ", "to do", List.of("backend"),
            List.of(new ClickUpProperties.FixedField("maintenance", "true", List.of("Bug", "Change"), null)),
            List.of("Pre Go Live"), true);
    private static final long BUG = 1001L;
    private static final long CHANGE = 1002L;
    private static final long EPIC = 1003L;
    private static final long STORY = 1004L;

    private final ClickUpClientFactory factory = mock(ClickUpClientFactory.class);
    private final ClickUpClient client = mock(ClickUpClient.class);
    private final TagSubtaskWorkflow workflow = workflow(true);

    @BeforeEach
    void setUp() {
        when(factory.forWorkspace("ws")).thenReturn(client);
        when(client.createSubtask(any(Task.class), any())).thenReturn(task("new", "x", null, List.of()));
        when(client.getCustomTaskTypes("ws")).thenReturn(List.of(
                new CustomTaskType(BUG, "Bug"), new CustomTaskType(CHANGE, "change"), new CustomTaskType(EPIC, "Epic"),
                new CustomTaskType(STORY, "Story")));
    }

    @Test
    void createsBackendSubtaskWithFieldsPriorityStatusAndTag() {
        Task parent = typed(BUG, task("p1", "Fix login", new Priority("2", "high"), List.of(),
                field("f-maint", "maintenance", null), field("f-pgl", "Pre Go Live", "true")));
        when(client.getTask("p1", true)).thenReturn(parent);

        workflow.handle(tagAdded("p1", "backend"));

        ArgumentCaptor<NewSubtask> captor = ArgumentCaptor.forClass(NewSubtask.class);
        verify(client).createSubtask(eq(parent), captor.capture());
        NewSubtask subtask = captor.getValue();
        assertThat(subtask.name()).isEqualTo("Backend | Fix login");
        assertThat(subtask.status()).isEqualTo("to do");
        assertThat(subtask.priority()).isEqualTo(2);
        assertThat(subtask.tags()).containsExactly("backend");
        assertThat(subtask.customFields()).containsExactlyInAnyOrder(
                new CustomFieldValue("f-maint", true),
                new CustomFieldValue("f-pgl", true));
    }

    @Test
    void subtasksOfAChangeStillBeingPlannedWaitInLobby() {
        for (String status : new String[]{"in lobby", "pending"}) {
            Task t = task("p-" + status, "Export", null, List.of());
            Task parent = new Task(t.id(), t.name(), null, CHANGE, new TaskStatus(status, null, null), null, t.list(),
                    List.of(), t.tags(), List.of(), List.of());
            when(client.getTask(parent.id(), true)).thenReturn(parent);

            workflow.handle(tagAdded(parent.id(), "backend"));

            ArgumentCaptor<NewSubtask> captor = ArgumentCaptor.forClass(NewSubtask.class);
            verify(client).createSubtask(eq(parent), captor.capture());
            assertThat(captor.getValue().status()).isEqualTo("in lobby");
        }
    }

    @Test
    void aClosedTaskGetsNoNewSubtasks() {
        Task t = task("p-closed", "Crash", null, List.of());
        when(client.getTask("p-closed", true)).thenReturn(new Task(t.id(), t.name(), null, BUG,
                new TaskStatus("complete", "closed", null), null, t.list(), List.of(), t.tags(), List.of(), List.of()));

        workflow.handle(tagAdded("p-closed", "backend"));

        verify(client, never()).createSubtask(any(Task.class), any());
    }

    @Test
    void bugSubtasksStartInToDoAsBefore() {
        Task t = task("p-bug", "Crash", null, List.of());
        Task parent = new Task(t.id(), t.name(), null, BUG, new TaskStatus("in lobby", null, null), null, t.list(),
                List.of(), t.tags(), List.of(), List.of());
        when(client.getTask(parent.id(), true)).thenReturn(parent);

        workflow.handle(tagAdded(parent.id(), "backend"));

        ArgumentCaptor<NewSubtask> captor = ArgumentCaptor.forClass(NewSubtask.class);
        verify(client).createSubtask(eq(parent), captor.capture());
        assertThat(captor.getValue().status()).isEqualTo("to do");
    }

    @Test
    void setsMaintenanceOnlyUnderBugOrChange() {
        assertMaintenance(CHANGE, true);
        assertMaintenance(STORY, false);
    }

    @Test
    void onlyStoriesBugsAndChangesTriggerTheRule() {
        for (Long type : new Long[]{EPIC, null}) {
            Task parent = typed(type, task("p-" + type, "Fix login", null, List.of()));
            when(client.getTask(parent.id(), true)).thenReturn(parent);

            workflow.handle(tagAdded(parent.id(), "backend"));
        }

        verify(client, never()).createSubtask(any(Task.class), any());
    }

    @Test
    void taggingAGeneratedSubtaskWithAnotherTagDoesNotNest() {
        // "Backend | X" has the default Task type; adding "web" to it must not create "Web | Backend | X".
        ClickUpProperties.TagSubtaskRule web = new ClickUpProperties.TagSubtaskRule("web",
                List.of("Story", "Bug", "Change"), "Web | ", "to do", List.of("web"), List.of(), List.of(), true);
        Task generated = typed(null, task("s1", "Backend | Fix login", null, List.of()));
        when(client.getTask("s1", true)).thenReturn(generated);

        workflow(true, List.of(BACKEND, web)).handle(tagAdded("s1", "web"));

        verify(client, never()).createSubtask(any(Task.class), any());
    }

    @Test
    void omitsEmptyParentValuesAndMissingFields() {
        // "Pre Go Live" unset on the parent, "maintenance" not on this list at all, no priority.
        Task parent = task("p1", "Fix login", null, List.of(), field("f-pgl", "Pre Go Live", null));
        when(client.getTask("p1", true)).thenReturn(parent);

        workflow.handle(tagAdded("p1", "Backend"));

        ArgumentCaptor<NewSubtask> captor = ArgumentCaptor.forClass(NewSubtask.class);
        verify(client).createSubtask(eq(parent), captor.capture());
        assertThat(captor.getValue().customFields()).isNull();
        assertThat(captor.getValue().priority()).isNull();
    }

    @Test
    void doesNotCreateWhenASubtaskAlreadyHasTheTag() {
        // Tag re-added after the parent was renamed: the existing backend subtask has a different title.
        Task existing = task("s1", "Backend | Old title", null, List.of(), List.of(new Tag("Backend")));
        when(client.getTask("p1", true)).thenReturn(task("p1", "Fix login", null, List.of(existing)));

        workflow.handle(tagAdded("p1", "backend"));

        verify(client, never()).createSubtask(any(Task.class), any());
    }

    @Test
    void doesNotCreateWhenASubtaskAlreadyHasTheTitle() {
        Task existing = task("s1", "Backend | Fix login", null, List.of(), List.of());
        when(client.getTask("p1", true)).thenReturn(task("p1", "Fix login", null, List.of(existing)));

        workflow.handle(tagAdded("p1", "backend"));

        verify(client, never()).createSubtask(any(Task.class), any());
    }

    @Test
    void createsWhenOtherSubtasksDoNotHaveTheTag() {
        Task other = task("s1", "Design review", null, List.of(), List.of(new Tag("frontend")));
        Task parent = task("p1", "Fix login", null, List.of(other));
        when(client.getTask("p1", true)).thenReturn(parent);

        workflow.handle(tagAdded("p1", "backend"));

        verify(client).createSubtask(eq(parent), any());
    }

    @Test
    void createsOneSubtaskPerAddedTagAndSkipsTagsThatAlreadyHaveOne() {
        ClickUpProperties.TagSubtaskRule web = new ClickUpProperties.TagSubtaskRule("web", List.of(), "Web | ",
                "to do", List.of("web"), List.of(), List.of(), true);
        ClickUpProperties.TagSubtaskRule mobile = new ClickUpProperties.TagSubtaskRule("mobile", List.of(), "Mobile | ",
                "to do", List.of("mobile"), List.of(), List.of(), true);
        TagSubtaskWorkflow multi = workflow(true, List.of(BACKEND, web, mobile));
        Task existingMobile = task("s1", "Mobile | Fix login", null, List.of(), List.of(new Tag("mobile")));
        Task parent = task("p1", "Fix login", null, List.of(existingMobile));
        when(client.getTask("p1", true)).thenReturn(parent);

        multi.handle(event("p1", new HistoryItem("h", "1", null, "tag", null, null, null,
                MAPPER.readTree("[{\"name\":\"web\"},{\"name\":\"mobile\"}]"))));

        ArgumentCaptor<NewSubtask> captor = ArgumentCaptor.forClass(NewSubtask.class);
        verify(client).createSubtask(eq(parent), captor.capture());
        assertThat(captor.getValue().name()).isEqualTo("Web | Fix login");
        assertThat(captor.getValue().tags()).containsExactly("web");
    }

    @Test
    void doesNotChainOnGeneratedSubtasks() {
        when(client.getTask("s1", true)).thenReturn(task("s1", "Backend | Fix login", null, List.of()));

        workflow.handle(tagAdded("s1", "backend"));

        verify(client, never()).createSubtask(any(Task.class), any());
    }

    @Test
    void ignoresOtherTagsAndRemovals() {
        workflow.handle(tagAdded("p1", "frontend"));
        workflow.handle(event("p1", new HistoryItem("h", "1", null, "tag_removed", null, null,
                MAPPER.readTree("[{\"name\":\"backend\"}]"), null)));

        verify(client, never()).getTask(anyString(), anyBoolean());
        verify(client, never()).createSubtask(any(Task.class), any());
    }

    @Test
    void readsAddedTagsInEitherShape() {
        JsonNode array = MAPPER.readTree("[{\"name\":\"Backend\"},{\"name\":\"ops\"}]");
        JsonNode single = MAPPER.readTree("{\"name\":\"qa\"}");

        assertThat(TagSubtaskWorkflow.addedTags(List.of(
                new HistoryItem("1", null, null, "tag", null, null, null, array),
                new HistoryItem("2", null, null, "tag", null, null, null, single))))
                .containsExactlyInAnyOrder("backend", "ops", "qa");
    }

    @Test
    void subscribesOnlyWhenEnabled() {
        assertThat(workflow.eventTypes()).containsExactly("taskTagUpdated");
        assertThat(workflow(false).eventTypes()).isEmpty();
    }

    private TagSubtaskWorkflow workflow(boolean enabled) {
        return workflow(enabled, List.of(BACKEND));
    }

    private TagSubtaskWorkflow workflow(boolean enabled, List<ClickUpProperties.TagSubtaskRule> rules) {
        ClickUpProperties properties = new ClickUpProperties("id", "secret", "https://x/cb", "ws", "https://api",
                "https://auth", Duration.ofSeconds(1), Duration.ofSeconds(1),
                new ClickUpProperties.RateLimit(0, Duration.ofSeconds(1)),
                new ClickUpProperties.Workflows(new ClickUpProperties.CopyParentFields(false, "{}", ""),
                        new ClickUpProperties.TagSubtasks(enabled, rules),
                        new ClickUpProperties.ParentStatus(false, List.of(), List.of(), "mobile", List.of("Defect"), List.of()),
                        new ClickUpProperties.CreateDefaults(false, List.of()),
                        new ClickUpProperties.RejectionReopen(false, List.of(), List.of(), List.of(), List.of(),
                                "waiting info", List.of()),
                        new ClickUpProperties.PrioritySync(false, List.of(), List.of(), List.of()),
                        new ClickUpProperties.PointsReminder(false, List.of(), List.of())));
        return new TagSubtaskWorkflow(factory, new CustomFieldValueMapper(), new TaskTypeResolver(), properties,
                ParentStatusTestSupport.planning());
    }

    private static ClickUpEvent tagAdded(String taskId, String tag) {
        return event(taskId, new HistoryItem("h-" + taskId, "1", null, "tag", null, null, null,
                MAPPER.readTree("[{\"name\":\"" + tag + "\",\"tag_fg\":\"#000\"}]")));
    }

    private static ClickUpEvent event(String taskId, HistoryItem item) {
        return new ClickUpEvent("key", "wh", "ws", "taskTagUpdated", taskId, List.of(item));
    }

    private static Task task(String id, String name, Priority priority, List<Task> subtasks, CustomField... fields) {
        return task(id, name, priority, subtasks, List.of(new Tag("backend")), fields);
    }

    private static Task task(String id, String name, Priority priority, List<Task> subtasks, List<Tag> tags,
                             CustomField... fields) {
        return new Task(id, name, null, STORY, null, priority, new IdRef("list"), List.of(), tags, List.of(fields),
                subtasks);
    }

    private void assertMaintenance(Long parentType, boolean expected) {
        Task parent = typed(parentType, task("p-" + parentType, "Fix login", null, List.of(),
                field("f-maint", "maintenance", null)));
        when(client.getTask(parent.id(), true)).thenReturn(parent);

        workflow.handle(tagAdded(parent.id(), "backend"));

        ArgumentCaptor<NewSubtask> captor = ArgumentCaptor.forClass(NewSubtask.class);
        verify(client).createSubtask(eq(parent), captor.capture());
        if (expected) {
            assertThat(captor.getValue().customFields()).containsExactly(new CustomFieldValue("f-maint", true));
        } else {
            assertThat(captor.getValue().customFields()).isNull();
        }
    }

    private static Task typed(Long customItemId, Task t) {
        return new Task(t.id(), t.name(), t.parent(), customItemId, t.status(), t.priority(), t.list(), t.assignees(),
                t.tags(), t.customFields(), t.subtasks());
    }

    /**
     * Checkbox values come back from ClickUp as text.
     */
    private static CustomField field(String id, String name, String value) {
        return new CustomField(id, name, "checkbox", null, value == null ? null : MAPPER.valueToTree(value));
    }
}
