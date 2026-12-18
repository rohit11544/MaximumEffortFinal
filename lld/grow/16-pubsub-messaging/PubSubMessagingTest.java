public class PubSubMessagingTest {
    public static void main(String[] args) {
        MessagingBroker broker = new MessagingBroker();
        broker.createTopic("orders", 2);

        long off0 = broker.publish("orders", "k1", "a");
        long off1 = broker.publish("orders", "k1", "b");
        if (off1 != off0 + 1) {
            throw new AssertionError("same key should land on one partition with consecutive offsets");
        }

        String g = "g1";
        broker.createConsumerGroup(g, "orders");
        broker.joinGroup(g, "c1");
        broker.joinGroup(g, "c2");
        broker.rebalance(g);

        int total = broker.pollAssigned(g, "c1", 50).size()
                + broker.pollAssigned(g, "c2", 50).size();
        if (total != 2) {
            throw new AssertionError("expected 2 messages consumed, got " + total);
        }

        broker.publish("orders", "k2", "c");
        int after = broker.pollAssigned(g, "c1", 50).size()
                + broker.pollAssigned(g, "c2", 50).size();
        if (after != 1) {
            throw new AssertionError("expected 1 new message, got " + after);
        }

        PubSubMessaging.main(new String[0]);
        System.out.println("16-pubsub-messaging: ok");
    }
}
