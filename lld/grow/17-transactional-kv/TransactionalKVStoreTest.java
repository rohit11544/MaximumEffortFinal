public class TransactionalKVStoreTest {
    public static void main(String[] args) {
        TransactionalKeyValueStore store = new TransactionalKeyValueStore();
        store.put("k", "v0");

        store.begin();
        store.put("k", "v1");
        store.rollback();
        if (!"v0".equals(store.get("k"))) {
            throw new AssertionError("rollback should discard txn write");
        }

        store.begin();
        store.remove("k");
        if (store.get("k") != null) {
            throw new AssertionError("tombstone should hide key in txn");
        }
        store.rollback();
        if (!"v0".equals(store.get("k"))) {
            throw new AssertionError("global should survive txn rollback");
        }

        store.begin();
        store.put("a", "1");
        store.put("b", "2");
        store.commit();
        if (!"1".equals(store.get("a")) || !"2".equals(store.get("b"))) {
            throw new AssertionError("root commit should flush all keys");
        }

        TransactionalKVStore.main(new String[0]);
        System.out.println("17-transactional-kv: ok");
    }
}
