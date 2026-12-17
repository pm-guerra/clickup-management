package io.chronohealth.clickup.audit;

import io.chronohealth.clickup.audit.TaskKinds.Classification;
import io.chronohealth.clickup.audit.TaskKinds.Kind;
import io.chronohealth.clickup.config.PlanningProperties;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * The permission rules, shared by the hourly report and the real-time enforcement so they never disagree. Admins
 * (Pedro, José, Octo bot) may do everything; everyone else by team:
 * <ul>
 *   <li>Features and Changes (planned work): the Product and Planning teams move them between pending and in lobby,
 *       the Planning team from in lobby to to do (and from waiting info back to to do once Octo bot's questions are
 *       answered), testers from in testing to approved / complete. From to do on they
 *       follow their subtasks, so other moves are for admins only;</li>
 *   <li>other main tasks (Bug, Defect, Epic): testers, and a Bug between pending and in lobby also the
 *       Product team, who write it up there like a Feature;</li>
 *   <li>a Defect: the Tech team too, who fix it, except for the testers' verdict (out of in testing, or to or from
 *       approved / complete);</li>
 *   <li>stream tasks (and sub-subtasks in them): the Tech team;</li>
 *   <li>other tasks: anyone;</li>
 *   <li>stream tags (backend/web/mobile): the Planning team, and on a Defect the Tech team too;</li>
 *   <li>plain subtasks under a Feature, Change, Bug or Defect: the Planning team (stream tasks come from the tags);
 *       inside a stream task: the Tech team too. Typed subtasks (a Defect, a nested Bug) aren't limited;</li>
 *   <li>priority and Product Priority of a task where work has started: admins only.</li>
 * </ul>
 */
@Component
public class Permissions {

    private static final String IN_TESTING = "in testing";
    private static final String WAITING_INFO = "waiting info";
    private static final Set<String> AFTER_TESTING = Set.of("approved", "complete");
    private static final Set<String> TESTED_FROM = Set.of(IN_TESTING, "approved");
    private static final String PLAIN = "task";
    private static final String DEFECT = "defect";
    private static final Set<String> MANAGED_PARENTS = Set.of("feature", "change", "bug", "defect");
    // Not planned, but written up by the Product team like a Feature, so they move these between pending and in lobby
    private static final Set<String> PRODUCT_WRITE_UP_TYPES = Set.of("bug");

    private final People people;
    private final PlanningProperties planning;

    public Permissions(People people, PlanningProperties planning) {
        this.people = people;
        this.planning = planning;
    }

    /**
     * @param from the status it was in
     * @param to   the status it was moved to
     */
    public boolean canMoveStatus(Long userId, Classification kind, String from, String to) {
        if (kind.kind() == Kind.OTHER || people.isAdmin(userId)) {
            return true;
        }
        if (kind.kind() == Kind.STREAM) {
            return people.inTeam(userId, People.TECH);
        }
        if (!planning.isPlanned(kind.type())) {
            return people.inTeam(userId, People.TESTERS)
                    || (isProductWriteUp(kind, from, to) && people.inTeam(userId, People.PRODUCT))
                    || (isDefect(kind) && !isVerdict(from, to) && people.inTeam(userId, People.TECH));
        }
        return switch (plannedMove(from, to)) {
            case WRITE_UP -> people.inTeam(userId, People.PRODUCT) || people.inTeam(userId, People.PLANNING);
            case PLANNED, ANSWERED -> people.inTeam(userId, People.PLANNING);
            case TESTED -> people.inTeam(userId, People.TESTERS);
            case OTHER -> false;
        };
    }

    /**
     * @param kind the tagged task; only looked up when the answer depends on it
     */
    public boolean canChangeStreamTags(Long userId, Supplier<Classification> kind) {
        return people.isAdmin(userId) || people.inTeam(userId, People.PLANNING)
                || (people.inTeam(userId, People.TECH) && isDefect(kind.get()));
    }

    /**
     * @param parent  the task the subtask was created under
     * @param newType the new subtask's type, lower case ("task", "defect", ...)
     */
    public boolean canCreateSubtask(Long userId, Classification parent, String newType) {
        // Only plain subtasks (would-be stream tasks) under the managed task types, or inside a stream task, are
        // checked: typed ones (a Feature in an Epic, a nested Bug, a Defect), Epics and plain Tasks are left alone.
        boolean managedParent = parent.kind() == Kind.STREAM
                || (parent.kind() == Kind.MAIN && MANAGED_PARENTS.contains(parent.type()));
        if (!PLAIN.equals(newType) || !managedParent) {
            return true;
        }
        if (people.isAdmin(userId) || people.inTeam(userId, People.PLANNING)) {
            return true;
        }
        return parent.kind() == Kind.STREAM && people.inTeam(userId, People.TECH);
    }

    public String whoMayCreateSubtask() {
        return "Only the Planning team creates subtasks here (stream tasks come from the backend / web / mobile tags),"
                + " and the Tech team inside a stream task. To report a problem, create a Defect instead.";
    }

    public String whyNoSubtaskOnceClosed() {
        return "This task is closed, and closed tasks get no new subtasks. Create a new task instead, or ask an admin to"
                + " reopen this one first.";
    }

    public boolean canChangeLockedPriority(Long userId) {
        return people.isAdmin(userId);
    }

    public String whoMayMove(Classification kind, String from, String to) {
        if (kind.kind() == Kind.STREAM) {
            return "Only the Tech team and admins may move stream tasks.";
        }
        if (!planning.isPlanned(kind.type())) {
            if (isProductWriteUp(kind, from, to)) {
                return "Only the Product team, testers and admins may move a Bug between "
                        + planning.pendingStatus() + " and " + planning.lobbyStatus() + ".";
            }
            if (isDefect(kind)) {
                return isVerdict(from, to)
                        ? "Only testers and admins may accept, reject or reopen a Defect once it's in testing."
                        : "Only the Tech team, testers and admins may move a Defect.";
            }
            return "Only testers and admins may move Bugs and Epics.";
        }
        return switch (plannedMove(from, to)) {
            case WRITE_UP -> "Only the Product and Planning teams and admins may move a Feature or Change between "
                    + planning.pendingStatus() + " and " + planning.lobbyStatus() + ".";
            case PLANNED -> "Only the Planning team and admins may move a Feature or Change to "
                    + planning.toDoStatus() + ".";
            case ANSWERED -> "Only the Planning team and admins may move a Feature or Change from waiting info back to "
                    + planning.toDoStatus() + ".";
            case TESTED -> "Only testers and admins may move a Feature or Change to approved or complete.";
            case OTHER -> "Only admins may move a Feature or Change from '" + from + "' to '" + to
                    + "': from " + planning.toDoStatus() + " on it follows its subtasks.";
        };
    }

    public String whoMayTag(Classification kind) {
        return isDefect(kind)
                ? "Only the Planning and Tech teams and admins may add or remove stream tags on a Defect."
                : "Only the Planning team and admins may add or remove stream tags.";
    }

    public String whoMayChangeLockedPriority() {
        return "Once work has started, only admins may change the priority or Product Priority.";
    }

    /**
     * Whether this is the write-up move (between pending and in lobby) on a task type the Product team writes up
     * itself although it isn't planned: a Bug.
     */
    private boolean isProductWriteUp(Classification kind, String from, String to) {
        return PRODUCT_WRITE_UP_TYPES.contains(kind.type()) && plannedMove(from, to) == PlannedMove.WRITE_UP;
    }

    private static boolean isDefect(Classification kind) {
        return DEFECT.equals(kind.type());
    }

    /**
     * Whether this move accepts or rejects tested work, or reopens it: the testers' call.
     */
    private static boolean isVerdict(String from, String to) {
        return IN_TESTING.equals(normalize(from)) || AFTER_TESTING.contains(normalize(from))
                || AFTER_TESTING.contains(normalize(to));
    }

    private enum PlannedMove { WRITE_UP, PLANNED, ANSWERED, TESTED, OTHER }

    private PlannedMove plannedMove(String from, String to) {
        if (planning.isBeforePlanningDone(from) && planning.isBeforePlanningDone(to)) {
            return PlannedMove.WRITE_UP;
        }
        if (planning.isLobby(from) && planning.isToDo(to)) {
            return PlannedMove.PLANNED;
        }
        if (WAITING_INFO.equals(normalize(from)) && planning.isToDo(to)) {
            return PlannedMove.ANSWERED;
        }
        if (TESTED_FROM.contains(normalize(from)) && AFTER_TESTING.contains(normalize(to))) {
            return PlannedMove.TESTED;
        }
        return PlannedMove.OTHER;
    }

    private static String normalize(String status) {
        return status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
    }
}
