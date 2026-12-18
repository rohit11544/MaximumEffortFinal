public class SolutionTest {
    static void check(boolean c, String m) { if (!c) throw new AssertionError(m); }

    static void testLruEvictsLeastRecent() {
        Solution.ScalableCache<String, Integer> c =
                new Solution.ScalableCache<>(new Solution.LruEviction<String>());
        c.setMaxSize(2);
        c.put("a", 1);
        c.put("b", 2);
        c.get("a");
        c.put("c", 3);
        check(!c.contains("b"), "b evicted");
        check(c.contains("a") && c.contains("c"), "a,c remain");
    }

    static void testLfuEvictsLeastFrequent() {
        Solution.ScalableCache<String, Integer> c =
                new Solution.ScalableCache<>(new Solution.LfuEviction<String>());
        c.setMaxSize(2);
        c.put("a", 1);
        c.put("b", 2);
        c.get("a");
        c.get("a");
        c.put("c", 3);
        check(!c.contains("b"), "b evicted (lower freq)");
        check(c.contains("a") && c.contains("c"), "a,c remain");
    }

    public static void main(String[] args) {
        testLruEvictsLeastRecent();
        testLfuEvictsLeastFrequent();
        System.out.println("04-scalable-cache: all tests passed");
    }
}
