package io.chronohealth.clickup.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.chronohealth.clickup.client.ClickUpClient;
import io.chronohealth.clickup.client.ClickUpClient.TaskPage;
import io.chronohealth.clickup.client.ClickUpClientFactory;
import io.chronohealth.clickup.client.dto.CustomTaskType;
import io.chronohealth.clickup.client.dto.IdRef;
import io.chronohealth.clickup.client.dto.Task;
import io.chronohealth.clickup.client.dto.TaskStatus;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {"app.audit.notify-channel-id=chan-1", "app.audit.notify-user-id=42",
        "app.audit.list-ids=list"})
class AuditJobIntegrationTest {

    private static final long BUG = 1001L;
    private static final long STORY = 1004L;

    @Autowired
    private AuditJob job;
    @Autowired
    private AuditRepository repository;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private io.chronohealth.clickup.event.EventRepository events;
    @MockitoBean
    private ClickUpClientFactory factory;

    private final ClickUpClient client = mock(ClickUpClient.class);

    @BeforeEach
    void setUp() {
        jdbc.sql("delete from audit_violation").update();
        jdbc.sql("delete from audit_state").update();
        jdbc.sql("delete from webhook_event").update();
        when(factory.forWorkspace(anyString())).thenReturn(client);
        when(client.getCustomTaskTypes(anyString())).thenReturn(List.of(
                new CustomTaskType(BUG, "Bug"), new CustomTaskType(STORY, "Story")));
    }

    @Test
    void reportsANewViolationOnceAndResolvesItWhenFixed() {
        Task parent = task("bug", "Login bug", null, BUG, "in testing");
        Task wrong = task("s1", "Mobile | Login bug", "bug", null, "in testing");
        changed(parent, wrong);

        assertThat(job.run().newIssues()).isEqualTo(1);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(client).sendChatMessage(anyString(), eq("chan-1"), message.capture());
        assertThat(message.getValue())
                .contains("1 new issue")
                .contains("[Mobile | Login bug](https://app.clickup.com/t/s1)")
                .contains("'in testing'")
                .contains("📖 Rules: [How we work](https://app.clickup.com/");

        // Still wrong on the next run: not reported again.
        changed(parent, wrong);
        assertThat(job.run().newIssues()).isZero();
        verify(client, times(1)).sendChatMessage(anyString(), anyString(), anyString());

        // Fixed: resolved, nothing open.
        changed(task("bug", "Login bug", null, BUG, "review"), task("s1", "Mobile | Login bug", "bug", null, "review"));
        job.run();
        assertThat(repository.findOpen()).isEmpty();
    }

    @Test
    void aTaskThatCanNoLongerBeReadDoesNotStopTheRun() {
        when(client.getTask("gone")).thenThrow(new io.chronohealth.clickup.client.ClickUpApiException(404, "ITEM_013"));
        changed(task("s1", "Sub of deleted parent", "gone", null, "in testing"),
                task("bug", "Login bug", null, BUG, "in testing"),
                task("s2", "Mobile | Login bug", "bug", null, "in testing"));

        assertThat(job.run().newIssues()).isEqualTo(1);
    }

    @Test
    void sendsNothingWhenEverythingIsAligned() {
        changed(task("bug", "Login bug", null, BUG, "in progress"),
                task("s1", "Mobile | Login bug", "bug", null, "in progress"),
                task("other", "Top-level task", null, null, "review"));

        assertThat(job.run().tasksChecked()).isEqualTo(3);
        verify(client, never()).sendChatMessage(anyString(), anyString(), anyString());
    }

    @Test
    void bugsAndChangesNestedUnderAStoryAreNotStreamTasks() {
        // A Bug filed as a subtask of a Story, waiting in "in lobby": valid, not a stream task.
        changed(task("story", "Sign-up story", null, STORY, "to do"),
                task("nested", "(web) Sign-up error", "story", BUG, "in lobby"));

        assertThat(job.run().newIssues()).isZero();
    }

    @Test
    void subtasksOfOtherTypesAreNotStreamTasks() {
        changed(task("epic", "Epic", null, 2002L, "in progress"),
                task("s1", "Sub", "epic", null, "approved"));

        assertThat(job.run().newIssues()).isZero();
    }

    @Test
    void secondRunOnlyAsksForChangesSinceTheFirst() {
        changed();
        job.run();
        job.run();

        ArgumentCaptor<java.time.Instant> since = ArgumentCaptor.forClass(java.time.Instant.class);
        verify(client, times(2)).getTasksUpdatedSince(anyString(), since.capture(), anyList(), anyInt());
        assertThat(since.getAllValues().get(1)).isAfter(since.getAllValues().get(0));
    }

    @Test
    void reportsWrongChangesMadeAfterTheFirstRun() throws InterruptedException {
        changed();
        job.run(); // first run only sets the starting point for change checks

        Task bug = task("bug", "Login bug", null, BUG, "in progress");
        when(client.getTask("bug")).thenReturn(bug);
        storeEvent("taskStatusUpdated", "bug", "status", 112510284L, // Luís (backend dev) moving a Bug
                "{\"status\":\"to do\"}", "{\"status\":\"in progress\"}");
        storeEvent("taskTagUpdated", "bug", "tag", 100796657L, null, "[{\"name\":\"web\"}]"); // Pedro (admin): fine
        // A run checks changes received before it starts; make sure the clock has moved past the stored events.
        Thread.sleep(5);

        assertThat(job.run().newIssues()).isEqualTo(1);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(client).sendChatMessage(anyString(), eq("chan-1"), message.capture());
        assertThat(message.getValue()).contains("[Login bug](https://app.clickup.com/t/bug)")
                .contains("Luís (backend dev) moved it from 'to do' to 'in progress'");

        // Reported once, then closed.
        assertThat(repository.findOpen()).isEmpty();
        assertThat(job.run().newIssues()).isZero();
    }

    @Test
    void aChangeClickUpSendsTwiceIsReportedOnce() throws InterruptedException {
        changed();
        job.run(); // first run only sets the starting point for change checks

        Task bug = new Task("bug", "Login bug", null, BUG, new TaskStatus("in progress", null, null), null,
                new IdRef("list"), List.of(), List.of(), List.of(), List.of());
        when(client.getTask("bug")).thenReturn(bug);
        storeEvent("taskPriorityUpdated", "bug", "priority", 112510284L, "{\"priority\":\"high\"}",
                "{\"priority\":\"low\"}");
        storeEvent("taskUpdated", "bug", "priority", 112510284L, "{\"priority\":\"high\"}",
                "{\"priority\":\"low\"}");
        Thread.sleep(5);

        assertThat(job.run().newIssues()).isEqualTo(1);
    }

    @Test
    void changesOnTasksTaggedTechAreNotReported() throws InterruptedException {
        changed();
        job.run(); // first run only sets the starting point for change checks

        Task tech = new Task("tech", "Tooling", null, BUG, new TaskStatus("in progress", null, null), null,
                new IdRef("list"), List.of(), List.of(new io.chronohealth.clickup.client.dto.Tag("tech")), List.of(),
                List.of());
        when(client.getTask("tech")).thenReturn(tech);
        storeEvent("taskStatusUpdated", "tech", "status", 112510284L, // Luís (backend dev) moving a Bug
                "{\"status\":\"to do\"}", "{\"status\":\"in progress\"}");
        Thread.sleep(5);

        assertThat(job.run().newIssues()).isZero();
    }

    @Test
    void changesOnOtherListsAreNotReported() throws InterruptedException {
        changed();
        job.run(); // first run only sets the starting point for change checks

        Task elsewhere = new Task("other", "Design review", null, BUG, new TaskStatus("in progress", null, null), null,
                new IdRef("another-list"), List.of(), List.of(), List.of(), List.of());
        when(client.getTask("other")).thenReturn(elsewhere);
        storeEvent("taskStatusUpdated", "other", "status", 112510284L, // Luís (backend dev) moving a Bug
                "{\"status\":\"to do\"}", "{\"status\":\"in progress\"}");
        Thread.sleep(5);

        assertThat(job.run().newIssues()).isZero();
        verify(client, never()).sendChatMessage(anyString(), anyString(), anyString());
    }

    private void storeEvent(String type, String taskId, String field, long userId, String before, String after) {
        String key = "wh:" + java.util.UUID.randomUUID();
        String payload = "{\"idempotency_key\":\"" + key + "\",\"webhook_id\":\"wh\",\"workspace_id\":\"9001\","
                + "\"type\":\"" + type + "\",\"task_id\":\"" + taskId + "\",\"history_items\":[{\"id\":\"h-" + key
                + "\",\"field\":\"" + field + "\",\"user\":{\"id\":" + userId + "},\"before\":" + before
                + ",\"after\":" + after + "}]}";
        events.insert(new io.chronohealth.clickup.event.EventRepository.NewEvent(key, "wh", "9001", type, taskId,
                payload));
    }

    private void changed(Task... tasks) {
        when(client.getTasksUpdatedSince(anyString(), any(), anyList(), anyInt()))
                .thenReturn(new TaskPage(List.of(tasks), true));
        // Fetched with subtasks: the other changed tasks whose parent it is.
        for (Task task : tasks) {
            List<Task> subtasks = java.util.Arrays.stream(tasks).filter(t -> task.id().equals(t.parent())).toList();
            when(client.getTask(task.id(), true)).thenReturn(new Task(task.id(), task.name(), task.parent(),
                    task.customItemId(), task.status(), task.priority(), task.list(), task.assignees(), task.tags(),
                    task.customFields(), subtasks));
        }
    }

    private static Task task(String id, String name, String parent, Long type, String status) {
        return new Task(id, name, parent, type, new TaskStatus(status, null, null), null, new IdRef("list"),
                List.of(), List.of(), List.of(), List.of());
    }
}
