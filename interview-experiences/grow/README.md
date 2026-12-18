# Groww SDE-2 Interview Experience | 3 YOE | Bangalore | October 2026

**Role:** SDE-2
**Location:** Bangalore
**Work mode:** 5 days work from home
**Experience:** 3 years, currently an SDE-1 at a product startup
**Result:** Rejected after the machine-coding round

Initially, HR reached out to me. On that call she asked about a few things, and we went through them one by one:

- my salary expectations
- my current work experience
- the tech stack I have been working on
- how the interview process would go
- the 5 day work from home culture

She told me the first round would be DSA. I asked her to schedule that round after one week, so I would have some time to prepare. In that week I went through coding questions that had been asked recently. I also revised how I would talk about the projects I have worked on, since the start of the round is usually a short discussion and not the coding problem itself.

## Round 1: DSA (about 1 hour)

The round was about an hour. For the first 10 to 15 minutes the interviewer asked basic engineering questions:

- the difference between C++ and Java
- what object-oriented programming is
- two or three questions on the projects I have worked on

After that we moved to one coding problem. I had not seen this exact statement before. I explained a brute-force approach, then a better one, and then the optimal one. I wrote the final solution on a Google Doc, dry-ran the samples, and the interviewer was happy with it.

### Maximum Sum Desirable Subarray

You are given an integer array `a` of length `n` and a non-negative integer `k`.

A subarray `[l, r]` is desirable when `|a[l] - a[r]| = k`.

Return the maximum sum among all desirable subarrays. If none exists, print `IMPOSSIBLE`.

```
1 <= n <= 200000
0 <= k <= 10^9
-10^9 <= a[i] <= 10^9
```

The sum can overflow a 32-bit integer. A single element is desirable only when `k = 0`, because `|x - x| = 0`.

```
Input
4 20
10 20 30 40

Output
90
```

`[20, 30, 40]` has an endpoint difference of `|20 - 40| = 20` and a sum of `90`. `[10, 20, 30]` is also desirable, and its sum is `60`. So the answer is `90`.

**Brute force**

- Look at every pair of indexes `(l, r)`.
- If `|a[l] - a[r]|` is exactly `k`, walk from `l` to `r`, add the elements, and keep the largest sum.
- This is correct. With `n` up to `200000`, it is too slow.

**Better: prefix sums**

- Build a prefix-sum array, so any range sum is constant time.
- Checking every pair is then `O(n^2)`.
- Adding the numbers is no longer the slow part. The slow part is looking at pairs that can never be desirable.

**Optimal: one hash map**

Only the two ends decide whether a subarray is desirable.

- Fix the right index `r`. A left index `l` is valid only when `a[l]` is `a[r] + k` or `a[r] - k`.
- The sum from `l` to `r` is `prefix[r + 1] - prefix[l]`. For a fixed `r`, that sum is largest when `prefix[l]` is as small as possible.
- Keep one hash map: a value, and the smallest prefix seen so far at any earlier index with that value.
- For each `r`, look up those one or two target values, take the best sum, and only then put the current index into the map.
- When `k` is `0`, a single element is valid, because the difference of a number with itself is `0`.
- If the map never finds a valid pair, and `k` is not `0`, the answer is `IMPOSSIBLE`.

This runs in `O(n)` time and uses `O(n)` extra space. This is the version I coded and dry-ran.

```java
static String maxDesirableSum(int[] a, int k) {
    int n = a.length;
    long[] prefix = new long[n + 1];
    for (int i = 0; i < n; i++) {
        prefix[i + 1] = prefix[i] + a[i];
    }

    Map<Long, Long> minPrefix = new HashMap<>();
    boolean found = false;
    long best = 0;

    for (int r = 0; r < n; r++) {
        if (k == 0) {
            long self = a[r];
            best = found ? Math.max(best, self) : self;
            found = true;
            Long earlier = minPrefix.get((long) a[r]);
            if (earlier != null) {
                best = Math.max(best, prefix[r + 1] - earlier);
            }
        } else {
            long[] targets = new long[] {(long) a[r] + k, (long) a[r] - k};
            for (long target : targets) {
                Long earlier = minPrefix.get(target);
                if (earlier == null) continue;
                long sum = prefix[r + 1] - earlier;
                best = found ? Math.max(best, sum) : sum;
                found = true;
            }
        }
        minPrefix.merge((long) a[r], prefix[r], Math::min);
    }
    return found ? Long.toString(best) : "IMPOSSIBLE";
}
```

After the dry run, the interviewer asked if I had any questions. I asked:

- how the team treats coding standards when a deadline is close
- what the day-to-day culture is like

I also wanted to ask something technical. Groww has a stream of price ticks for each symbol, and some service has to consume those ticks and update the values users see. I wanted to know if that really goes through a system like Kafka. The interviewer said to keep my questions on culture rather than on the system, so I left it there.

I got a call the next day. I had cleared the DSA round, and the next round would be machine coding. They were ready to schedule it for the following day. I had not prepared low-level design enough for that, so I asked for one more week. They agreed.

## Round 2: Machine coding (2 hours)

I used that week to prepare:

- machine-coding questions asked at Groww earlier
- the standard low-level design problems that come up often
- the flows a broker actually has: live prices coming in, portfolio and ledger, and how buying and selling are calculated

The problem in the interview was an elevator system for a tech park.

**Setup**

- There can be multiple buildings.
- Each building has multiple floors and multiple elevators.
- The elevators have to move.
- A person requesting an elevator should get the nearest one.

The interviewer split the work into what had to be done and what was a bonus.

**Required**

- A working program.
- The rule for choosing an elevator should be easy to swap.
- Buildings, floors, and elevators should be easy to add.
- Choosing the nearest elevator was part of this required work.

**Bonus**

- Mark a floor as damaged, so the elevator does not stop there.
- If the power goes, move to a nearby floor and stop.
- Sense the weight inside the cabin.

I was told to focus on the required part, and on code that runs.

**How the two hours went**

- About 15 minutes on requirements. I went over the functional and non-functional points, and I kept explaining what I was about to write as I wrote it.
- Coding took around 60 to 70 minutes.
- About 10 minutes were still left.

I did not look up any syntax. I wrote the solution on my own, and it ran. This is that code. I have only cleaned spellings in the comments.

```java
// Question:
// elevator system;
//
// floor - up, down;
// select floor,
// capacity limit;
//
//
// base;
//
// must have:
// 1. add new building and floors should added / removed;
// 2. elevator, weight capacity of elevator, auto close;
// 3. floor selection from inside elevator;
// 4. up down outside;
// state management system;
//
//
//
//
//
// bonus:
// emergency mode;
// close to nearest floor and door should be open;
// observability - tell the floor, build etc;
// strategy for scheduling;



import java.util.*;






// enum state management;
enum ElevatorState{IDEL, UP, DOWN};
enum SafetyState{SAFE, UNSAFE};
enum SelectionStrategy{NEAREST}


// edge cases & assumptions
// 1. number of floors
// take the destination at the haltrequest (latest tech version)




class Floor implements Comparable<Floor>{
    private int level;
    private SafetyState safetyState = SafetyState.SAFE;

    Floor(int level){
        this.level = level;
    }
    
    public int getLevel(){return level;}

    public void setLevel(int level){ this.level = level;}
    
    @Override
    public int compareTo(Floor other){
        return Integer.compare(level, other.level);
    }
}

class Elevator{
    private ElevatorState elevatorState = ElevatorState.IDEL;
    private Floor currentFloor = new Floor(0);
    private TreeSet<Floor> upFloors = new TreeSet<>(); // asc
    private TreeSet<Floor> downFloors = new TreeSet<>(Comparator.reverseOrder()); // des

    // can extend to SafetyStatus and to strategy also

    public Floor getCurrentFloor() {
        return currentFloor;
    }

    void requestHalt(Floor floor){
        System.out.println("elev");
        if(currentFloor.getLevel() == floor.getLevel()){
            openDoors(currentFloor);
        }else if(floor.getLevel() > currentFloor.getLevel()) {
            upFloors.add(floor);
        }else {
            downFloors.add(floor);
        }
        refreshFloors();
    }

    void pressFloorButton(Floor floor){
        requestHalt(floor);
    }
    
    void refreshFloors(){
        if(elevatorState == ElevatorState.UP && !upFloors.isEmpty()){
            if(currentFloor.getLevel() == upFloors.first().getLevel()){
                upFloors.pollFirst();
                openDoors(currentFloor);
            } else {
                currentFloor.setLevel(currentFloor.getLevel() + 1);
            }
        }else if (elevatorState == ElevatorState.DOWN && !downFloors.isEmpty()){
            if(currentFloor.getLevel() == downFloors.first().getLevel()){
                downFloors.pollFirst();
                openDoors(currentFloor);
            } else {
                currentFloor.setLevel(currentFloor.getLevel() - 1);
            }
        } else if(!upFloors.isEmpty()){
            elevatorState = ElevatorState.UP;
            currentFloor.setLevel(currentFloor.getLevel() + 1);
        } else if(!downFloors.isEmpty()){
            elevatorState = ElevatorState.DOWN;
            currentFloor.setLevel(currentFloor.getLevel() - 1);
        }else {
            elevatorState = ElevatorState.IDEL;
        }
    }

    void openDoors(Floor currentFloor){
        System.out.println("Open doors at " + currentFloor.getLevel());
    }
    
    void runSteps(int n){
        while(elevatorState != elevatorState.IDEL && n>=0){
            refreshFloors();
        }
    }

}

interface ElevatorSelectionStrategy{
    public Elevator getElevator(List<Elevator> elevatorList, Floor floor);
}

class NearestFloorSelectionStrategy implements ElevatorSelectionStrategy {
    public Elevator getElevator(List<Elevator> elevatorList, Floor floor) {
        if(elevatorList.isEmpty()) return null;
        Elevator selectedElevator = elevatorList.get(0);
        int minFloor = Integer.MAX_VALUE;
        for (Elevator e : elevatorList) {
            if ((e.getCurrentFloor().getLevel() - floor.getLevel()) < minFloor) {
                selectedElevator = e;
            }
        }
        return selectedElevator;
    }
}

// we can configure multiple strategies here

// class NearestFloorAndDirectionSelectionStrategy implements  ElevatorSelectionStrategy(
//    public int getElevator(List<Elevator> elevatorList, Floor floor){
//       // 
//    }
// )


class ElevatorSelectionFactory{
    public static ElevatorSelectionStrategy chooseStrategy(SelectionStrategy selectionStrategy){
        if(selectionStrategy == SelectionStrategy.NEAREST) return new NearestFloorSelectionStrategy();
        return null; // throw error if product asks
    }
}

class Building{
    private List<Floor> floors;
    private List<Elevator> elevatorList;
    private SafetyState safetyState= SafetyState.SAFE;
    ElevatorSelectionStrategy elevatorSelectionStrategy;
    
    
    Building(List<Floor> floors, List<Elevator> elevatorList, ElevatorSelectionStrategy elevatorSelectionStrategy){
        this.floors = floors;
        this.elevatorList = elevatorList;
        this.elevatorSelectionStrategy = elevatorSelectionStrategy;
    }
    
    // addFloor
    // addElevator
    // setSafetyStatus
    
    void haltRequest(Floor source, Floor destination){
        Elevator selectedElevator =  elevatorSelectionStrategy.getElevator(elevatorList, source);

        selectedElevator.requestHalt(source);
        selectedElevator.pressFloorButton(destination);
        selectedElevator.runSteps(10);
    }
}



class TechPark{
    Map<String, Building> buildings = new HashMap<>();
    
    TechPark(Map<String, Building> buildings){
        this.buildings = buildings;
    }

    void haltRequest(String buildingId, Floor source, Floor dest){
        System.out.println("request");
        buildings.get(buildingId).haltRequest(source, dest);
    }
}


public class Test{
    public static void main(String[] args){

        // floors;
        List<Floor> floors = new ArrayList<>();
        for(int i=0;i<5;i++){
            floors.add(new Floor(i));
        }

        List<Elevator> elevatorList = new ArrayList<>();
        for(int i=0;i<2;i++){
            elevatorList.add(new Elevator());
        }

        Building b1 = new Building(floors, elevatorList, ElevatorSelectionFactory.chooseStrategy(SelectionStrategy.NEAREST));


        // tech park
        Map<String, Building> buildings = new HashMap<>();
        buildings.put("b1", b1);
        TechPark techPark = new TechPark(buildings);
        techPark.haltRequest("b1", floors.get(2), floors.get(4));
        techPark.haltRequest("b1", floors.get(3), floors.get(0));
    }
}
```

After the code ran, I walked the interviewer through:

- the classes
- what happens when someone requests an elevator
- how a floor could be marked unsafe, so the elevator would not stop there

I could not tell what the interviewer was thinking. The basic features were implemented, and I had explained them. I then shared the file on a drive.

For my questions in this round, I stayed on culture. I asked whether the team still insists on a high coding standard when a deadline is close, or whether the deadline usually comes first.

## Result

I did not hear back for two or three days. I called, and there was still no response. I felt the machine-coding round had gone well, so while I waited I started preparing high-level design and kept going for about three days. I called HR. She said she would share the feedback in some time. I waited and called again. This time I was told we needed to discuss. They would not be moving me to the next round, and they thanked me for my interest.

The feedback was confusing. I was told:

- the SOLID principles and the design patterns were not used the way they expected
- each class should have been in its own file

What I had actually done:

- a strategy for choosing an elevator
- a factory, so a new strategy could be added without changing the building
- the strategy was passed into the building through the constructor
- I tried to keep each class to one job
- everything was in one file, so I could finish a running program in the time I had

None of the design points was mentioned. The feedback stayed at a high level, without pointing at a class or a missing case. Separate files would have made the code look cleaner. In a round that asks for a working design, I do not think that changes what is being tested.

The rejection hurt. I had put about three weeks into this while doing my job, and I had started preparing for the later rounds before I knew I was through. There was no detailed feedback on what exactly missed the bar.

Even with that, I would still call this a useful three weeks.

- I practiced a lot of DSA, both individual problems and the patterns behind them, and I got comfortable coding them.
- On low-level design, before this I was mostly reading SOLID and design patterns. For this interview I moved to real questions, including the standard machine-coding problems, and I coded them. That is what made me able to sit in the elevator round and write a working solution, and it is also what made a lot of other LLD questions feel familiar.
- While I was waiting for the result, and before I knew it was a rejection, I also covered a good amount of high-level design.

The process kept me working, and in those three weeks I closed as much of my preparation as I could. I am glad I had that, even though the outcome was a no.

I have also written my Oracle IC3 interview experience here: [Oracle IC3 Interview Experience (OCI)](https://leetcode.com/discuss/post/8645204/oracle-ic3-interview-experience-oci-3-yo-73wr/)
