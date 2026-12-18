# 20 — Elevator (skim)

**Minimal** one-car LOOK-style stops — **not** multi-elevator dispatch. Deep dive: [`MaximumEffort/ElevatorSystem`](../../../ElevatorSystem/).

| API | Role |
|-----|------|
| `pressFloor(f)` | Add destination |
| `step()` / `runUntilIdle` | Move one floor; stop at targets |
| `TreeSet` up / down | Next stops by direction |

```bash
javac Elevator.java ElevatorTest.java && java ElevatorTest
```

5-min skim: read footer in `Elevator.java` + ME README hall call / dispatcher.
