import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Grow #18 — Delayed task scheduler (one-shot).
 * DelayQueue (min by run time) + daemon thread; worker pool runs Runnable; soft cancel.
 *
 *   javac DelayTaskScheduler.java && java DelayTaskScheduler
 */

class ScheduledJob implements Delayed {
    private final String taskId;
    private final Runnable task;
    private final long runAtNano;
    private volatile boolean cancelled;

    ScheduledJob(Runnable task, long delayMs) {
        this.taskId = UUID.randomUUID().toString();
        this.task = task;
        this.runAtNano = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
    }

    String getTaskId() {
        return taskId;
    }

    void cancel() {
        cancelled = true;
    }

    boolean isCancelled() {
        return cancelled;
    }

    void runTask() {
        task.run();
    }

    @Override
    public long getDelay(TimeUnit unit) {
        return unit.convert(runAtNano - System.nanoTime(), TimeUnit.NANOSECONDS);
    }

    @Override
    public int compareTo(Delayed other) {
        return Long.compare(this.runAtNano, ((ScheduledJob) other).runAtNano);
    }
}

class DelayTaskSchedulerService {
    private final DelayQueue<ScheduledJob> queue = new DelayQueue<>();
    private final Map<String, ScheduledJob> byId = new ConcurrentHashMap<>();
    private final ExecutorService workers;
    private final Thread dispatcher;
    private volatile boolean running = true;

    DelayTaskSchedulerService(int workerThreads) {
        workers = Executors.newFixedThreadPool(workerThreads);
        dispatcher = new Thread(this::dispatchLoop, "delay-scheduler");
        dispatcher.setDaemon(true);
        dispatcher.start();
    }

    String schedule(Runnable task, long delayMs) {
        ScheduledJob job = new ScheduledJob(task, delayMs);
        byId.put(job.getTaskId(), job);
        queue.offer(job);
        return job.getTaskId();
    }

    boolean cancel(String taskId) {
        ScheduledJob job = byId.remove(taskId);
        if (job == null) {
            return false;
        }
        job.cancel();
        return true;
    }

    private void dispatchLoop() {
        while (running) {
            try {
                ScheduledJob job = queue.take();
                byId.remove(job.getTaskId());
                if (job.isCancelled()) {
                    continue;
                }
                workers.submit(() -> {
                    try {
                        job.runTask();
                    } catch (RuntimeException e) {
                        System.err.println("[task failed] " + e.getMessage());
                    }
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    void shutdown() throws InterruptedException {
        running = false;
        dispatcher.interrupt();
        dispatcher.join(2_000);
        workers.shutdown();
        if (!workers.awaitTermination(3, TimeUnit.SECONDS)) {
            workers.shutdownNow();
        }
    }
}

public class DelayTaskScheduler {
    public static void main(String[] args) throws InterruptedException {
        DelayTaskSchedulerService scheduler = new DelayTaskSchedulerService(2);

        scheduler.schedule(() -> System.out.println("runs after ~1s"), 1000);

        String doomed = scheduler.schedule(() -> System.out.println("should not run"), 2000);
        Thread.sleep(300);
        System.out.println("cancel ok=" + scheduler.cancel(doomed));

        Thread.sleep(900);
        scheduler.shutdown();
    }
}

/*
 * --- MVP (this file) ---
 * schedule(task, delayMs) → taskId; cancel(taskId) soft-delete (O(1) map remove + flag).
 * DelayQueue.take() blocks until earliest job is due — no busy spin (same idea as 04 TTL sweeper).
 * runAt = nanoTime() + delay (monotonic; wall clock NTP jumps don't reorder the heap).
 * Dispatcher thread only waits + hands off; workers run Runnable (task exceptions don't kill daemon).
 *
 * --- vs 04-scalable-cache ---
 * 04: DelayQueue wakes to expire cache keys. Here: wake to run a one-shot job.
 *
 * --- vs MaximumEffort/DelayedTaskScheduler ---
 * ME uses PriorityQueue + ReentrantLock + Condition (signal when new earliest task),
 * scheduleRecurring with non-drift (next = previousRun + interval), abstract Task class.
 * Grow drops recurrence in code — mention in debrief if asked.
 *
 * --- Extensions (verbal) ---
 * Recurring: re-offer with nextRunNano = lastScheduledNano + interval (not now + interval).
 * Scale-out: Redis ZSET score=executeTime; one leader dispatches; DB lease on task row.
 */
