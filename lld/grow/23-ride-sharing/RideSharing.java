import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Grow #23 — Ride sharing skim (request, accept, complete).
 * Full reference: MaximumEffort/RideSharing/ + hldfinal/Uber — Ride Hailing — HLD.md
 *
 *   javac RideSharing.java && java RideSharing
 */

enum DriverStatus { AVAILABLE, ON_TRIP }

enum RideStatus { REQUESTED, ON_TRIP, COMPLETED, CANCELLED }

class Location {
    final double lat;
    final double lon;

    Location(double lat, double lon) {
        this.lat = lat;
        this.lon = lon;
    }

    double distanceTo(Location other) {
        double dLat = lat - other.lat;
        double dLon = lon - other.lon;
        return Math.sqrt(dLat * dLat + dLon * dLon);
    }
}

class Driver {
    final String driverId;
    volatile DriverStatus status;
    volatile Location location;
    final ReentrantLock lock = new ReentrantLock();

    Driver(String driverId, Location location) {
        this.driverId = driverId;
        this.location = location;
        this.status = DriverStatus.AVAILABLE;
    }
}

class Ride {
    final String rideId;
    final String riderId;
    final Location pickup;
    final Location drop;
    volatile String driverId;
    volatile RideStatus status;
    final ReentrantLock lock = new ReentrantLock();

    Ride(String riderId, Location pickup, Location drop) {
        this.rideId = "R-" + UUID.randomUUID().toString().substring(0, 8);
        this.riderId = riderId;
        this.pickup = pickup;
        this.drop = drop;
        this.status = RideStatus.REQUESTED;
    }
}

/** Pick closest AVAILABLE driver to pickup (linear scan — skim). */
interface DriverMatchStrategy {
    String pickDriver(Map<String, Driver> drivers, Location pickup);
}

class NearestAvailableDriverStrategy implements DriverMatchStrategy {
    @Override
    public String pickDriver(Map<String, Driver> drivers, Location pickup) {
        String bestId = null;
        double bestDist = Double.MAX_VALUE;
        for (Driver driver : drivers.values()) {
            driver.lock.lock();
            try {
                if (driver.status != DriverStatus.AVAILABLE) {
                    continue;
                }
                double d = driver.location.distanceTo(pickup);
                if (d < bestDist) {
                    bestDist = d;
                    bestId = driver.driverId;
                }
            } finally {
                driver.lock.unlock();
            }
        }
        return bestId;
    }
}

class RideSharingService {
    private final Map<String, Driver> drivers = new ConcurrentHashMap<>();
    private final Map<String, Ride> rides = new ConcurrentHashMap<>();
    private final DriverMatchStrategy matchStrategy;

    RideSharingService(DriverMatchStrategy matchStrategy) {
        this.matchStrategy = matchStrategy;
    }

    void registerDriver(String driverId, Location location) {
        drivers.put(driverId, new Driver(driverId, location));
    }

    Ride requestRide(String riderId, Location pickup, Location drop) {
        Ride ride = new Ride(riderId, pickup, drop);
        rides.put(ride.rideId, ride);
        return ride;
    }

    /** Auto-assign nearest available driver; false if none. */
    boolean matchRide(String rideId) {
        Ride ride = requireRide(rideId);
        ride.lock.lock();
        try {
            if (ride.status != RideStatus.REQUESTED) {
                return false;
            }
            String driverId = matchStrategy.pickDriver(drivers, ride.pickup);
            if (driverId == null) {
                return false;
            }
            return assignDriverLocked(ride, driverId);
        } finally {
            ride.lock.unlock();
        }
    }

    boolean accept(String rideId, String driverId) {
        Ride ride = requireRide(rideId);
        ride.lock.lock();
        try {
            if (ride.status != RideStatus.REQUESTED) {
                return false;
            }
            return assignDriverLocked(ride, driverId);
        } finally {
            ride.lock.unlock();
        }
    }

    private boolean assignDriverLocked(Ride ride, String driverId) {
        Driver driver = drivers.get(driverId);
        if (driver == null) {
            return false;
        }
        driver.lock.lock();
        try {
            if (driver.status != DriverStatus.AVAILABLE) {
                return false;
            }
            driver.status = DriverStatus.ON_TRIP;
            ride.driverId = driverId;
            ride.status = RideStatus.ON_TRIP;
            return true;
        } finally {
            driver.lock.unlock();
        }
    }

    boolean complete(String rideId) {
        Ride ride = requireRide(rideId);
        ride.lock.lock();
        try {
            if (ride.status != RideStatus.ON_TRIP || ride.driverId == null) {
                return false;
            }
            Driver driver = drivers.get(ride.driverId);
            if (driver == null) {
                return false;
            }
            driver.lock.lock();
            try {
                driver.status = DriverStatus.AVAILABLE;
                ride.status = RideStatus.COMPLETED;
                return true;
            } finally {
                driver.lock.unlock();
            }
        } finally {
            ride.lock.unlock();
        }
    }

    boolean cancel(String rideId) {
        Ride ride = requireRide(rideId);
        ride.lock.lock();
        try {
            if (ride.status != RideStatus.REQUESTED) {
                return false;
            }
            ride.status = RideStatus.CANCELLED;
            return true;
        } finally {
            ride.lock.unlock();
        }
    }

    RideStatus status(String rideId) {
        return requireRide(rideId).status;
    }

    private Ride requireRide(String rideId) {
        Ride ride = rides.get(rideId);
        if (ride == null) {
            throw new IllegalArgumentException("unknown ride: " + rideId);
        }
        return ride;
    }
}

public class RideSharing {
    public static void main(String[] args) {
        RideSharingService svc = new RideSharingService(new NearestAvailableDriverStrategy());
        svc.registerDriver("d1", new Location(12.97, 77.59));
        svc.registerDriver("d2", new Location(12.99, 77.60));

        Ride ride = svc.requestRide("rider1", new Location(12.971, 77.594), new Location(12.98, 77.61));
        System.out.println("matched=" + svc.matchRide(ride.rideId) + " status=" + svc.status(ride.rideId));
        System.out.println("complete=" + svc.complete(ride.rideId) + " status=" + svc.status(ride.rideId));
    }
}

/*
 * --- MVP (skim) ---
 * RideSharingService: registerDriver, requestRide, matchRide (NearestAvailableDriverStrategy) or accept,
 * complete (free driver), cancel (REQUESTED only). Per-ride + per-driver locks; CHM for lookup.
 *
 * --- Interview extensions (verbal) ---
 * Trip state machine (IN_PROGRESS), pricing strategy, spatial grid index, tryLock per driver,
 * rider cancel on trip, payment. See MaximumEffort/RideSharing/.
 */
