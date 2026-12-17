package io.chronohealth.clickup.client.dto;

import java.util.List;
import java.util.Optional;

/**
 * Subset of ClickUp's task representation. Contains patient-adjacent data (name, field values): never log it.
 * {@code subtasks} is only populated when requested with {@code include_subtasks}. {@code dateClosed} (epoch millis) is
 * only set while the task is closed.
 */
public record Task(
        String id,
        String name,
        String parent,
        Long customItemId,
        TaskStatus status,
        Priority priority,
        IdRef list,
        List<User> assignees,
        List<Tag> tags,
        List<CustomField> customFields,
        List<Task> subtasks,
        Double points,
        String dateClosed
) {

    public Task(String id, String name, String parent, Long customItemId, TaskStatus status, Priority priority,
                IdRef list, List<User> assignees, List<Tag> tags, List<CustomField> customFields, List<Task> subtasks,
                Double points) {
        this(id, name, parent, customItemId, status, priority, list, assignees, tags, customFields, subtasks, points,
                null);
    }

    public Task(String id, String name, String parent, Long customItemId, TaskStatus status, Priority priority,
                IdRef list, List<User> assignees, List<Tag> tags, List<CustomField> customFields, List<Task> subtasks) {
        this(id, name, parent, customItemId, status, priority, list, assignees, tags, customFields, subtasks, null);
    }

    /**
     * Whether its status is a closed one (complete). Approved is done, not closed.
     */
    public boolean isClosed() {
        return status != null && status.isClosed();
    }

    public List<CustomField> customFieldsOrEmpty() {
        return customFields == null ? List.of() : customFields;
    }

    public List<Task> subtasksOrEmpty() {
        return subtasks == null ? List.of() : subtasks;
    }

    public Optional<CustomField> customFieldNamed(String fieldName) {
        return customFieldsOrEmpty().stream()
                .filter(f -> f.name() != null && f.name().trim().equalsIgnoreCase(fieldName.trim()))
                .findFirst();
    }
}
