import java.util.Collections;
import java.util.TreeSet;

/**
 * Grow #20 — Elevator skim (one car, LOOK-style stops).
 * Full reference: MaximumEffort/ElevatorSystem/
 *
 *   javac Elevator.java && java Elevator
 */

enum Direction { UP, DOWN, IDLE }

class ElevatorCar {
    private int currentFloor;
    private Direction direction = Direction.IDLE;
    private final TreeSet<Integer> stopsAbove = new TreeSet<>();
    private final TreeSet<Integer> stopsBelow = new TreeSet<>(Collections.reverseOrder());

    ElevatorCar(int startFloor) {
        this.currentFloor = startFloor;
    }

    int getFloor() {
        return currentFloor;
    }

    Direction getDirection() {
        return direction;
    }

    /** Inside panel or hall — add floor to visit. */
    void requestFloor(int floor) {
        if (floor == currentFloor) {
            return;
        }
        if (floor > currentFloor) {
            stopsAbove.add(floor);
        } else {
            stopsBelow.add(floor);
        }
        refreshDirection();
    }

    /** Move one floor; open/stop when a stop matches. Returns true if moved or stopped at a target. */
    boolean step() {
        refreshDirection();
        if (direction == Direction.IDLE) {
            return false;
        }
        if (direction == Direction.UP) {
            currentFloor++;
            if (stopsAbove.remove(currentFloor) && stopsAbove.isEmpty() && stopsBelow.isEmpty()) {
                direction = Direction.IDLE;
            } else if (stopsAbove.isEmpty()) {
                direction = stopsBelow.isEmpty() ? Direction.IDLE : Direction.DOWN;
            }
        } else {
            currentFloor--;
            if (stopsBelow.remove(currentFloor) && stopsAbove.isEmpty() && stopsBelow.isEmpty()) {
                direction = Direction.IDLE;
            } else if (stopsBelow.isEmpty()) {
                direction = stopsAbove.isEmpty() ? Direction.IDLE : Direction.UP;
            }
        }
        return true;
    }

    private void refreshDirection() {
        if (direction == Direction.UP && !stopsAbove.isEmpty()) {
            return;
        }
        if (direction == Direction.DOWN && !stopsBelow.isEmpty()) {
            return;
        }
        if (!stopsAbove.isEmpty()) {
            direction = Direction.UP;
        } else if (!stopsBelow.isEmpty()) {
            direction = Direction.DOWN;
        } else {
            direction = Direction.IDLE;
        }
    }
}

class ElevatorController {
    private final ElevatorCar car;

    ElevatorController(int floors, int startFloor) {
        if (startFloor < 0 || startFloor >= floors) {
            throw new IllegalArgumentException("startFloor");
        }
        this.car = new ElevatorCar(startFloor);
    }

    void pressFloor(int floor) {
        car.requestFloor(floor);
    }

    void runUntilIdle(int maxSteps) {
        int n = 0;
        while (car.getDirection() != Direction.IDLE && n < maxSteps) {
            car.step();
            n++;
        }
    }

    int floor() {
        return car.getFloor();
    }

    Direction direction() {
        return car.getDirection();
    }
}

public class Elevator {
    public static void main(String[] args) {
        ElevatorController ctrl = new ElevatorController(10, 0);
        ctrl.pressFloor(3);
        ctrl.pressFloor(1);
        ctrl.runUntilIdle(20);
        System.out.println("floor=" + ctrl.floor() + " dir=" + ctrl.direction());

        ctrl.pressFloor(5);
        ctrl.runUntilIdle(20);
        System.out.println("floor=" + ctrl.floor() + " dir=" + ctrl.direction());
    }
}

/*
 * --- MVP (skim) ---
 * One ElevatorCar: stopsAbove (TreeSet), stopsBelow (reverse TreeSet), step() one floor at a time.
 * requestFloor → split above/below current; refreshDirection → UP/DOWN/IDLE.
 *
 * --- Interview extensions (verbal) ---
 * Hall call (floor + UP/DOWN); multiple cars + DispatcherStrategy (LOOK/nearest idle);
 * ReentrantLock per car; OUT_OF_SERVICE. See MaximumEffort/ElevatorSystem/.
 *
 * --- vs 08-parking-lot ---
 * Parking = spot + fee strategy. Elevator = state machine + stop queues + scan direction.
 */
