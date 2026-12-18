public class ElevatorTest {
    public static void main(String[] args) {
        ElevatorController ctrl = new ElevatorController(10, 0);
        ctrl.pressFloor(2);
        ctrl.runUntilIdle(10);
        if (ctrl.floor() != 2) {
            throw new AssertionError("expected floor 2");
        }
        Elevator.main(new String[0]);
        System.out.println("20-elevator: ok");
    }
}
