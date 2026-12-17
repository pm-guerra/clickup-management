package io.chronohealth.clickup.client.dto;

/**
 * @param type       ClickUp's kind of status: open, unstarted, custom, done or closed
 * @param orderindex position of the status in its list's board order
 */
public record TaskStatus(String status, String type, Integer orderindex) {

    private static final String CLOSED = "closed";

    public boolean isClosed() {
        return CLOSED.equalsIgnoreCase(type);
    }
}
