# 18 — Delay task scheduler (final optional)

**Grow-sized** one-shot delayed jobs. Full reference: [`MaximumEffort/DelayedTaskScheduler`](../../../DelayedTaskScheduler/).

| Piece | Role |
|-------|------|
| `ScheduledJob` | `Delayed` — `runAtNano`, soft `cancel` |
| `DelayQueue` | Blocks until next due time (no spin) |
| `DelayTaskSchedulerService` | `schedule` / `cancel` / dispatcher + worker pool |

**Simplified vs ME:** no `PriorityQueue`+`Condition`, no `scheduleRecurring`, no abstract `Task` — use `Runnable`.

```bash
javac DelayTaskScheduler.java DelayTaskSchedulerTest.java && java DelayTaskSchedulerTest
```

Footer — vs **04**, recurrence + distributed one-liners.
