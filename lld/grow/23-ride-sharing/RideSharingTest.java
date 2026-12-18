public class RideSharingTest {
    public static void main(String[] args) {
        RideSharingService svc = new RideSharingService(new NearestAvailableDriverStrategy());
        svc.registerDriver("d1", new Location(0, 0));
        Ride ride = svc.requestRide("r1", new Location(1, 0), new Location(5, 0));
        if (!svc.matchRide(ride.rideId)) {
            throw new AssertionError("match");
        }
        if (!svc.complete(ride.rideId) || svc.status(ride.rideId) != RideStatus.COMPLETED) {
            throw new AssertionError("complete");
        }
        RideSharing.main(new String[0]);
        System.out.println("23-ride-sharing: ok");
    }
}
