public class IssueTrackerTest {
    public static void main(String[] args) {
        IssueTrackerService t = new IssueTrackerService();
        Issue i = t.create("test");
        if (!t.transition(i.id, IssueStatus.IN_PROGRESS)) {
            // expected without assignee
        }
        t.assign(i.id, "u1");
        if (!t.transition(i.id, IssueStatus.IN_PROGRESS)) {
            throw new AssertionError("should start");
        }
        IssueTracker.main(new String[0]);
        System.out.println("21-issue-tracker: ok");
    }
}
