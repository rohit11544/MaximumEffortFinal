import java.util.Arrays;
import java.util.concurrent.PriorityBlockingQueue;

public class NotificationTest {
    static void check(boolean c, String m) { if (!c) throw new AssertionError(m); }

    static void testDedupe() throws Exception {
        NotificationService service =
                new NotificationService(NotificationFactory.defaultProviders());
        NotificationRequest request = new NotificationRequest("d1", "u", "m",
                Priority.LOW, Arrays.asList(ChannelType.PUSH));
        service.submit(request);
        service.submit(request);
        Thread.sleep(300);
        service.shutdown();
    }

    static void testPriorityOrder() {
        PriorityBlockingQueue<NotificationRequest> q = new PriorityBlockingQueue<>();
        q.offer(new NotificationRequest("l", "u", "m", Priority.LOW, Arrays.asList(ChannelType.PUSH)));
        q.offer(new NotificationRequest("h", "u", "m", Priority.HIGH, Arrays.asList(ChannelType.PUSH)));
        check(q.poll().dedupeKey.equals("h"), "HIGH first");
    }

    public static void main(String[] args) throws Exception {
        testDedupe();
        testPriorityOrder();
        System.out.println("06-notification-service: all tests passed");
    }
}
