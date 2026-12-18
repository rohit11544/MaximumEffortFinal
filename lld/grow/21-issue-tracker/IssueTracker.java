import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Grow #21 — Issue tracker skim (create, assign, workflow transition).
 * Full reference: MaximumEffort/IssueTracker/
 *
 *   javac IssueTracker.java && java IssueTracker
 */

enum IssueStatus { OPEN, IN_PROGRESS, DONE }

class Issue {
    final String id;
    final String title;
    volatile IssueStatus status;
    volatile String assigneeId;
    final ReentrantLock lock = new ReentrantLock();

    Issue(String id, String title) {
        this.id = id;
        this.title = title;
        this.status = IssueStatus.OPEN;
    }
}

/** Allowed edges: from status → list of valid next statuses. */
class Workflow {
    private final Map<IssueStatus, List<IssueStatus>> next = new EnumMap<>(IssueStatus.class);

    Workflow() {
        next.put(IssueStatus.OPEN, listOf(IssueStatus.IN_PROGRESS));
        next.put(IssueStatus.IN_PROGRESS, listOf(IssueStatus.DONE, IssueStatus.OPEN));
        next.put(IssueStatus.DONE, listOf());
    }

    private static List<IssueStatus> listOf(IssueStatus... targets) {
        List<IssueStatus> list = new ArrayList<>();
        for (IssueStatus s : targets) {
            list.add(s);
        }
        return list;
    }

    boolean canMove(IssueStatus from, IssueStatus to) {
        List<IssueStatus> allowed = next.get(from);
        return allowed != null && allowed.contains(to);
    }
}

class IssueTrackerService {
    private final Workflow workflow = new Workflow();
    private final Map<String, Issue> issues = new ConcurrentHashMap<>();

    Issue create(String title) {
        String id = "BUG-" + UUID.randomUUID().toString().substring(0, 8);
        Issue issue = new Issue(id, title);
        issues.put(id, issue);
        return issue;
    }

    void assign(String issueId, String assigneeId) {
        Issue issue = require(issueId);
        issue.lock.lock();
        try {
            issue.assigneeId = assigneeId;
        } finally {
            issue.lock.unlock();
        }
    }

    boolean transition(String issueId, IssueStatus target) {
        Issue issue = require(issueId);
        issue.lock.lock();
        try {
            if (!workflow.canMove(issue.status, target)) {
                return false;
            }
            if (target == IssueStatus.IN_PROGRESS && issue.assigneeId == null) {
                return false;
            }
            issue.status = target;
            return true;
        } finally {
            issue.lock.unlock();
        }
    }

    IssueStatus status(String issueId) {
        return require(issueId).status;
    }

    List<Issue> listByStatus(IssueStatus status) {
        List<Issue> out = new ArrayList<>();
        for (Issue issue : issues.values()) {
            if (issue.status == status) {
                out.add(issue);
            }
        }
        return out;
    }

    private Issue require(String issueId) {
        Issue issue = issues.get(issueId);
        if (issue == null) {
            throw new IllegalArgumentException("unknown issue: " + issueId);
        }
        return issue;
    }
}

public class IssueTracker {
    public static void main(String[] args) {
        IssueTrackerService tracker = new IssueTrackerService();
        Issue bug = tracker.create("Payment timeout");
        System.out.println("created " + bug.id + " status=" + tracker.status(bug.id));

        System.out.println("start without assignee=" + tracker.transition(bug.id, IssueStatus.IN_PROGRESS));
        tracker.assign(bug.id, "alice");
        System.out.println("start=" + tracker.transition(bug.id, IssueStatus.IN_PROGRESS));
        System.out.println("done=" + tracker.transition(bug.id, IssueStatus.DONE));
        System.out.println("reopen=" + tracker.transition(bug.id, IssueStatus.OPEN));
    }
}

/*
 * --- MVP (skim) ---
 * Issue + per-issue lock. Workflow = EnumMap of legal status edges.
 * create → OPEN; assign; transition checks edge + assignee required for IN_PROGRESS.
 * Workflow: Map<IssueStatus, List<IssueStatus>> of allowed next states (no EnumSet).
 *
 * --- Interview extensions (verbal) ---
 * TransitionGuard strategy per edge; Observer on transition; audit log; IssueType→Workflow registry;
 * epic/story links. See MaximumEffort/IssueTracker/.
 */
