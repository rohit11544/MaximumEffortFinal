# 21 — Issue tracker (skim)

**Minimal** Jira-shaped: create, assign, **workflow transitions**. Full: [`MaximumEffort/IssueTracker`](../../../IssueTracker/).

| API | Role |
|-----|------|
| `create(title)` | New issue → **OPEN** |
| `assign(issueId, userId)` | Owner for **IN_PROGRESS** guard |
| `transition(issueId, status)` | Legal edge only (`Workflow` map) |

```bash
javac IssueTracker.java IssueTrackerTest.java && java IssueTrackerTest
```

Footer in `IssueTracker.java` — guards, observer, audit (verbal).
