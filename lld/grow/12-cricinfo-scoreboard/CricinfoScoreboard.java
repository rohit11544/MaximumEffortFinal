import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

enum DeliveryKind { LEGAL, EXTRA }

class BallEvent {
    final int runs;
    final boolean wicket;
    final DeliveryKind kind;

    BallEvent(int runs, boolean wicket, DeliveryKind kind) {
        this.runs = runs;
        this.wicket = wicket;
        this.kind = kind;
    }

    static BallEvent legal(int runs, boolean wicket) {
        return new BallEvent(runs, wicket, DeliveryKind.LEGAL);
    }

    static BallEvent extra(int runs) {
        return new BallEvent(runs, false, DeliveryKind.EXTRA);
    }
}

class InningsSnapshot {
    int runs;
    int wickets;
    int legalBalls;

    String overs() {
        return (legalBalls / 6) + "." + (legalBalls % 6);
    }

    void reset() {
        runs = 0;
        wickets = 0;
        legalBalls = 0;
    }
}

interface DeliveryScoringStrategy {
    void apply(BallEvent event, InningsSnapshot innings);
}

/** Legal ball: runs, wicket, ball count +1. */
class LegalDeliveryScoring implements DeliveryScoringStrategy {
    @Override
    public void apply(BallEvent event, InningsSnapshot innings) {
        innings.runs += event.runs;
        if (event.wicket) {
            innings.wickets++;
        }
        innings.legalBalls++;
    }
}

/** Wide/no-ball: runs only; does not advance the over. */
class ExtraDeliveryScoring implements DeliveryScoringStrategy {
    @Override
    public void apply(BallEvent event, InningsSnapshot innings) {
        innings.runs += event.runs;
    }
}

class DeliveryScoringFactory {
    static DeliveryScoringStrategy forKind(DeliveryKind kind) {
        if (kind == DeliveryKind.EXTRA) {
            return new ExtraDeliveryScoring();
        }
        return new LegalDeliveryScoring();
    }
}

/** Immutable point-in-time payload for observers; InningsSnapshot stays mutable inside the board. */
class ScoreUpdate {
    final int runs;
    final int wickets;
    final String overs;

    ScoreUpdate(int runs, int wickets, String overs) {
        this.runs = runs;
        this.wickets = wickets;
        this.overs = overs;
    }
}

interface ScoreObserver {
    void onUpdate(ScoreUpdate update);
}

/** Live score line to console (Observer impl — no lambda in demo). */
class ConsoleScoreObserver implements ScoreObserver {
    private final String label;

    ConsoleScoreObserver(String label) {
        this.label = label;
    }

    @Override
    public void onUpdate(ScoreUpdate update) {
        System.out.println(label + " " + update.runs + "/" + update.wickets + " (" + update.overs + ")");
    }
}

class MatchScoreboard {
    private final ReentrantLock lock = new ReentrantLock();
    private final List<BallEvent> eventLog = new ArrayList<>();
    private final InningsSnapshot innings = new InningsSnapshot();
    private final List<ScoreObserver> observers = new ArrayList<>();

    void subscribe(ScoreObserver observer) {
        lock.lock();
        try {
            observers.add(observer);
        } finally {
            lock.unlock();
        }
    }

    void append(BallEvent event) {
        lock.lock();
        try {
            eventLog.add(event);
            DeliveryScoringFactory.forKind(event.kind).apply(event, innings);
            notifyObservers();
        } finally {
            lock.unlock();
        }
    }

    void replay() {
        lock.lock();
        try {
            recomputeFromEventLog();
        } finally {
            lock.unlock();
        }
    }

    /** Wrong ball: drop last event from log, rebuild score (do not edit events in place). */
    void correctLastBall() {
        lock.lock();
        try {
            if (!eventLog.isEmpty()) {
                eventLog.remove(eventLog.size() - 1);
            }
            recomputeFromEventLog();
        } finally {
            lock.unlock();
        }
    }

    private void recomputeFromEventLog() {
        innings.reset();
        for (BallEvent event : eventLog) {
            DeliveryScoringFactory.forKind(event.kind).apply(event, innings);
        }
        notifyObservers();
    }

    ScoreUpdate snapshot() {
        lock.lock();
        try {
            return new ScoreUpdate(innings.runs, innings.wickets, innings.overs());
        } finally {
            lock.unlock();
        }
    }

    private void notifyObservers() {
        ScoreUpdate update = new ScoreUpdate(innings.runs, innings.wickets, innings.overs());
        for (ScoreObserver observer : observers) {
            observer.onUpdate(update);
        }
    }
}

class CricinfoService {
    private final Map<String, MatchScoreboard> boardByMatchId = new ConcurrentHashMap<>();

    MatchScoreboard match(String matchId) {
        return boardByMatchId.computeIfAbsent(matchId, id -> new MatchScoreboard());
    }

    void subscribe(String matchId, ScoreObserver observer) {
        match(matchId).subscribe(observer);
    }

    void appendBall(String matchId, BallEvent event) {
        match(matchId).append(event);
    }

    void replay(String matchId) {
        match(matchId).replay();
    }

    void correctLastBall(String matchId) {
        match(matchId).correctLastBall();
    }

    ScoreUpdate getScore(String matchId) {
        return match(matchId).snapshot();
    }
}

public class CricinfoScoreboard {

    public static void main(String[] args) {
        CricinfoService service = new CricinfoService();

        service.subscribe("ind-aus-t20", new ConsoleScoreObserver("IND vs AUS"));

        service.appendBall("ind-aus-t20", BallEvent.legal(4, false));
        service.appendBall("ind-aus-t20", BallEvent.legal(0, true));
        service.appendBall("ind-aus-t20", BallEvent.extra(1));
        service.appendBall("ind-aus-t20", BallEvent.legal(1, false));

        System.out.println("snapshot=" + service.getScore("ind-aus-t20").runs + "/"
                + service.getScore("ind-aus-t20").wickets);

        service.replay("ind-aus-t20");
        System.out.println("after replay=" + service.getScore("ind-aus-t20").overs);

        service.appendBall("ind-aus-t20", BallEvent.legal(99, false));
        System.out.println("wrong ball=" + service.getScore("ind-aus-t20").runs);
        service.correctLastBall("ind-aus-t20");
        System.out.println("after correctLastBall=" + service.getScore("ind-aus-t20").runs);

        service.appendBall("nz-eng-odi", BallEvent.legal(6, false));
        System.out.println("other match concurrent path ok: " + service.getScore("nz-eng-odi").runs);
        System.out.println("cricinfo scoreboard demo ok");
    }
}

/*
 * --- Say this first in the interview ---
 * Scope = live ball-by-ball score only (runs / wickets / overs). Past matches = DB / out of scope.
 * Core bet: many matches at once, each updated safely — accurate derived score under concurrency.
 * Players, formats (T20/ODI), innings-2, tournaments = variable per product; same engine: event log
 * + scoring + per-match lock. This file is Tier A + two Tier-B items below (subscribers, correction).
 *
 * --- Tier A (code here — enough for ~90 min) ---
 * FR: appendBall(matchId, BallEvent); getScore; LEGAL vs EXTRA (extras add runs, no legal ball).
 *      Overs = legalBalls/6 . legalBalls%6. Facade: CricinfoService + matchId → MatchScoreboard.
 * NFR: ConcurrentHashMap for matches; ReentrantLock per match (parallel matches, one writer
 *      serialized per match). No thread pool unless they ask async ingest.
 * SOLID: DeliveryScoringStrategy (legal vs extra). SRP: board owns log + derived innings.
 * Patterns: Facade, Strategy, Observer (live UI), event-sourcing lite (log is source of truth).
 *
 * --- Tier B add-ons (picked for Grow — implemented in this file) ---
 * (1) Live subscribers: subscribe(matchId, ScoreObserver) → onUpdate after every append / recompute.
 *     Interview stretch: copy ScoreUpdate then notify outside lock if callbacks are slow.
 * (2) Wrong ball: never mutate an old BallEvent; fix the log (remove last or replace via
 *     remove + append) then recomputeFromEventLog(). API: correctLastBall(matchId); replay(matchId)
 *     rebuilds without changing the log (e.g. after code fix). Replace middle ball = verbal:
 *     rebuild list or mark event void + replay — same recompute path.
 *
 * --- replay / correctLastBall (when, not every appendBall) ---
 * appendBall already updates innings + log under lock — no replay per ball. Recompute when the log
 * changes without that path (correctLastBall = undo last event) or log reloaded/fixed from DB and
 * projection must be rebuilt; replay on an unchanged log only re-notifies observers.
 *
 * --- Tier B we are NOT coding (mention only if asked) ---
 * Second innings / match phases: inningsId on events or List<InningsSnapshot>.
 * Per-player stats: batsmanId on BallEvent + Map recompute from log.
 * Format caps (20 overs): check legalBalls after each legal delivery.
 */
