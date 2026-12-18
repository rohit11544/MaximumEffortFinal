import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

enum ShuffleKind { CYCLE_SHUFFLE }

interface ShuffleStrategy {
    String nextTrack(ShuffleState state, Random random);
}

/** Shuffle catalog once per cycle (Collections.shuffle), then dequeue. Empty catalog -> null. */
class CycleShuffleStrategy implements ShuffleStrategy {
    @Override
    public String nextTrack(ShuffleState state, Random random) {
        if (state.catalog.isEmpty()) {
            return null;
        }
        if (state.queue.isEmpty()) {
            state.startNewCycle(random);
        }
        return state.queue.pollFirst();
    }
}

class ShuffleStrategyFactory {
    static ShuffleStrategy create(ShuffleKind kind) {
        return new CycleShuffleStrategy();
    }
}

class ShuffleState {
    final List<String> catalog;
    final Deque<String> queue = new ArrayDeque<>();

    ShuffleState(List<String> catalog) {
        this.catalog = new ArrayList<>(catalog);
    }

    void startNewCycle(Random random) {
        queue.clear();
        List<String> copy = new ArrayList<>(catalog);
        Collections.shuffle(copy, random);
        queue.addAll(copy);
    }
}

class PlaylistPlayer {
    private final ReentrantLock lock = new ReentrantLock();
    private final ShuffleState state;
    private final ShuffleStrategy strategy;
    private final Random random = new Random();

    PlaylistPlayer(List<String> catalog, ShuffleStrategy strategy) {
        this.state = new ShuffleState(catalog);
        this.strategy = strategy;
    }

    String next() {
        lock.lock();
        try {
            return strategy.nextTrack(state, random);
        } finally {
            lock.unlock();
        }
    }
}

class MusicShuffleService {
    private final Map<String, PlaylistPlayer> playerByUserId = new ConcurrentHashMap<>();

    void createPlaylist(String userId, List<String> songs, ShuffleKind kind) {
        playerByUserId.put(userId, new PlaylistPlayer(songs, ShuffleStrategyFactory.create(kind)));
    }

    String next(String userId) {
        PlaylistPlayer player = playerByUserId.get(userId);
        if (player == null) {
            throw new IllegalStateException("no playlist for " + userId);
        }
        return player.next();
    }
}

public class MusicShuffle {

    public static void main(String[] args) {
        MusicShuffleService service = new MusicShuffleService();
        List<String> songs = Arrays.asList("alpha", "beta", "gamma");

        service.createPlaylist("u1", songs, ShuffleKind.CYCLE_SHUFFLE);
        System.out.print("shuffle cycle: ");
        for (int i = 0; i < 7; i++) {
            System.out.print(service.next("u1") + " ");
        }
        System.out.println();
        System.out.println("music shuffle demo ok");
    }
}

/*
 * --- Question (as asked) ---
 * Music shuffle: random order, no repeat until all songs played, then new shuffled cycle.
 *
 * --- FR ---
 * next(userId) -> song or null if empty playlist. Per-user player; Strategy + Factory (OCP hook).
 *
 * --- Flow ---
 * queue empty -> Collections.shuffle(catalog) into queue -> pollFirst each next().
 *
 * --- Concurrency ---
 * ReentrantLock per PlaylistPlayer; ConcurrentHashMap userId -> player.
 *
 * --- Patterns ---
 * Strategy: CycleShuffleStrategy. Factory: ShuffleStrategyFactory. Facade: MusicShuffleService.
 */
