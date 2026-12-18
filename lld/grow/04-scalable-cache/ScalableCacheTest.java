public class ScalableCacheTest {
    static void check(boolean c, String m) { if (!c) throw new AssertionError(m); }

    static void testLruEvictsLeastRecent() {
        Cache<String, Integer> c = new Cache<>(EvictionPolicyFactory.policyFactory(EvictionKind.LRU), 2);
        c.put("a", 1);
        c.put("b", 2);
        c.get("a");
        c.put("c", 3);
        check(c.get("b") == null, "b evicted");
        check(c.get("a") != null && c.get("c") != null, "a,c remain");
    }

    static void testLfuEvictsLeastFrequent() {
        Cache<String, Integer> c = new Cache<>(EvictionPolicyFactory.policyFactory(EvictionKind.LFU), 2);
        c.put("a", 1);
        c.put("b", 2);
        c.get("a");
        c.get("a");
        c.put("c", 3);
        check(c.get("b") == null, "b evicted (lower freq)");
        check(c.get("a") != null && c.get("c") != null, "a,c remain");
    }

    public static void main(String[] args) {
        testLruEvictsLeastRecent();
        testLfuEvictsLeastFrequent();
        System.out.println("04-scalable-cache: all tests passed");
    }
}
