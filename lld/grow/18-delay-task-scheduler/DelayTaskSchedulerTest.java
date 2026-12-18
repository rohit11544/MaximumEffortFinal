public class DelayTaskSchedulerTest {
    public static void main(String[] args) throws Exception {
        DelayTaskSchedulerService scheduler = new DelayTaskSchedulerService(1);
        final boolean[] ran = {false};

        scheduler.schedule(() -> ran[0] = true, 200);
        Thread.sleep(50);
        Thread.sleep(250);
        if (!ran[0]) {
            throw new AssertionError("delayed task should have run");
        }

        final boolean[] leaked = {false};
        String id = scheduler.schedule(() -> leaked[0] = true, 500);
        if (!scheduler.cancel(id)) {
            throw new AssertionError("cancel should succeed");
        }
        Thread.sleep(600);
        if (leaked[0]) {
            throw new AssertionError("cancelled task should not run");
        }

        scheduler.shutdown();
        DelayTaskScheduler.main(new String[0]);
        System.out.println("18-delay-task-scheduler: ok");
    }
}
