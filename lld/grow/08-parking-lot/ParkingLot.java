import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

enum VehicleType { BIKE, CAR, TRUCK }

enum FeeKind { HOURLY, FLAT }

class Vehicle {
    final String plate;
    final VehicleType type;

    Vehicle(String plate, VehicleType type) {
        this.plate = plate;
        this.type = type;
    }
}

interface FeeStrategy {
    long feeCents(VehicleType type, long durationMs);
}

class HourlyFeeStrategy implements FeeStrategy {
    private final Map<VehicleType, Long> centsPerHour = new HashMap<>();

    HourlyFeeStrategy(Map<VehicleType, Long> centsPerHour) {
        this.centsPerHour.putAll(centsPerHour);
    }

    @Override
    public long feeCents(VehicleType type, long durationMs) {
        long rate = centsPerHour.get(type);
        long hours = Math.max(1, (durationMs + 3_599_999) / 3_600_000);
        return hours * rate;
    }
}

class FlatFeeStrategy implements FeeStrategy {
    private final long flatCents;

    FlatFeeStrategy(long flatCents) {
        this.flatCents = flatCents;
    }

    @Override
    public long feeCents(VehicleType type, long durationMs) {
        return flatCents;
    }
}

class FeeStrategyFactory {
    static FeeStrategy create(FeeKind kind, Map<VehicleType, Long> hourlyRates, long flatCents) {
        if (kind == FeeKind.FLAT) {
            return new FlatFeeStrategy(flatCents);
        }
        return new HourlyFeeStrategy(hourlyRates);
    }
}

interface SpotSelectionStrategy {
    ParkingSpot pickSpot(List<ParkingSpot> candidates, Vehicle vehicle);
}

/** First matching free spot in level order (list order). */
class NearestFreeSpotStrategy implements SpotSelectionStrategy {
    @Override
    public ParkingSpot pickSpot(List<ParkingSpot> candidates, Vehicle vehicle) {
        for (ParkingSpot spot : candidates) {
            if (spot.canFit(vehicle)) {
                return spot;
            }
        }
        return null;
    }
}

class ParkingSpot {
    final int spotId;
    final int levelId;
    final VehicleType allowedType;
    private final ReentrantLock lock = new ReentrantLock();
    private Vehicle parked;
    private long parkedAtMs;

    ParkingSpot(int levelId, int spotId, VehicleType allowedType) {
        this.levelId = levelId;
        this.spotId = spotId;
        this.allowedType = allowedType;
    }

    boolean canFit(Vehicle vehicle) {
        if (parked != null || vehicle.type != allowedType) {
            return false;
        }
        return true;
    }

    boolean tryPark(Vehicle vehicle) {
        lock.lock();
        try {
            if (!canFit(vehicle)) {
                return false;
            }
            parked = vehicle;
            parkedAtMs = System.currentTimeMillis();
            return true;
        } finally {
            lock.unlock();
        }
    }

    UnparkResult tryUnpark(FeeStrategy feeStrategy) {
        lock.lock();
        try {
            if (parked == null) {
                return null;
            }
            long durationMs = System.currentTimeMillis() - parkedAtMs;
            long feeCents = feeStrategy.feeCents(parked.type, durationMs);
            Vehicle leaving = parked;
            parked = null;
            parkedAtMs = 0;
            return new UnparkResult(leaving.plate, spotId, feeCents);
        } finally {
            lock.unlock();
        }
    }
}

class UnparkResult {
    final String plate;
    final int spotId;
    final long feeCents;

    UnparkResult(String plate, int spotId, long feeCents) {
        this.plate = plate;
        this.spotId = spotId;
        this.feeCents = feeCents;
    }
}

class ParkingLevel {
    final int levelId;
    private final List<ParkingSpot> spots = new ArrayList<>();

    ParkingLevel(int levelId) {
        this.levelId = levelId;
    }

    void addSpot(ParkingSpot spot) {
        spots.add(spot);
    }

    List<ParkingSpot> spots() {
        return spots;
    }
}

class ParkingLotService {
    private final List<ParkingLevel> levels = new ArrayList<>();
    private final Map<String, ParkingSpot> spotByPlate = new ConcurrentHashMap<>();
    private final SpotSelectionStrategy spotSelection;
    private FeeStrategy feeStrategy;

    ParkingLotService(SpotSelectionStrategy spotSelection, FeeStrategy feeStrategy) {
        this.spotSelection = spotSelection;
        this.feeStrategy = feeStrategy;
    }

    void setFeeStrategy(FeeStrategy feeStrategy) {
        this.feeStrategy = feeStrategy;
    }

    void addLevel(ParkingLevel level) {
        levels.add(level);
    }

    int park(Vehicle vehicle) {
        if (vehicle == null || vehicle.plate == null || vehicle.plate.isEmpty()) {
            throw new IllegalArgumentException("vehicle");
        }
        if (spotByPlate.containsKey(vehicle.plate)) {
            return -1;
        }
        List<ParkingSpot> candidates = new ArrayList<>();
        for (ParkingLevel level : levels) {
            candidates.addAll(level.spots());
        }
        ParkingSpot chosen = spotSelection.pickSpot(candidates, vehicle);
        if (chosen == null) {
            return -1;
        }
        int start = candidates.indexOf(chosen);
        if (start < 0) {
            start = 0;
        }
        for (int i = 0; i < candidates.size(); i++) {
            ParkingSpot spot = candidates.get((start + i) % candidates.size());
            if (!spot.tryPark(vehicle)) {
                continue;
            }
            ParkingSpot existing = spotByPlate.putIfAbsent(vehicle.plate, spot);
            if (existing != null) {
                spot.tryUnpark(feeStrategy);
                return -1;
            }
            return spot.spotId;
        }
        return -1;
    }

    UnparkResult unpark(String plate) {
        ParkingSpot spot = spotByPlate.remove(plate);
        if (spot == null) {
            return null;
        }
        return spot.tryUnpark(feeStrategy);
    }
}

public class ParkingLot {

    public static void main(String[] args) throws Exception {
        Map<VehicleType, Long> hourly = new HashMap<>();
        hourly.put(VehicleType.BIKE, 500L);
        hourly.put(VehicleType.CAR, 2_000L);
        hourly.put(VehicleType.TRUCK, 4_000L);

        ParkingLotService lot = new ParkingLotService(
                new NearestFreeSpotStrategy(),
                FeeStrategyFactory.create(FeeKind.HOURLY, hourly, 0));

        ParkingLevel ground = new ParkingLevel(0);
        ground.addSpot(new ParkingSpot(0, 1, VehicleType.CAR));
        ground.addSpot(new ParkingSpot(0, 2, VehicleType.BIKE));
        ParkingLevel basement = new ParkingLevel(1);
        basement.addSpot(new ParkingSpot(1, 3, VehicleType.CAR));
        lot.addLevel(ground);
        lot.addLevel(basement);

        int spotCar = lot.park(new Vehicle("KA-01", VehicleType.CAR));
        int spotBike = lot.park(new Vehicle("KA-02", VehicleType.BIKE));
        System.out.println("parked car spot=" + spotCar + " bike spot=" + spotBike);
        System.out.println("full car lot: " + lot.park(new Vehicle("KA-03", VehicleType.CAR)));
        System.out.println("dup plate: " + lot.park(new Vehicle("KA-01", VehicleType.CAR)));

        Thread.sleep(50);
        UnparkResult out = lot.unpark("KA-01");
        System.out.println("unpark " + out.plate + " feeCents=" + out.feeCents + " spot=" + out.spotId);

        lot.setFeeStrategy(FeeStrategyFactory.create(FeeKind.FLAT, hourly, 100L));
        lot.park(new Vehicle("KA-99", VehicleType.CAR));
        UnparkResult flat = lot.unpark("KA-99");
        System.out.println("flat fee: " + flat.feeCents);
        System.out.println("parking lot demo ok");
    }
}

/*
 * --- Question (as asked) ---
 * Multi-level parking: park / unpark by vehicle type, assign compatible spot, compute fee on exit.
 * New pricing rule = new FeeStrategy (OCP). Thread-safe per spot; different spots park concurrently.
 *
 * --- FR ---
 * Levels + spots by VehicleType. park(vehicle) → spotId or -1. unpark(plate) → fee.
 * SpotSelectionStrategy (nearest/first free). FeeStrategy hourly or flat (runtime swap ok).
 *
 * --- NFR ---
 * ReentrantLock per ParkingSpot for park/unpark on that spot. spotByPlate = ConcurrentHashMap.
 * No global lot lock — concurrency across different spots / vehicles.
 *
 * --- SOLID ---
 * OCP: HourlyFeeStrategy / FlatFeeStrategy. SRP: spot holds occupancy; service orchestrates.
 *
 * --- Patterns ---
 * Strategy: FeeStrategy, SpotSelectionStrategy. Facade: ParkingLotService.
 */
