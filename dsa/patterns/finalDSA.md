# finalDSA — interview day

## Mindset

- (DO IT)
- BE SUPER CONFIDENT
- (THINK AND CODE WITH CONFIDENCE!!!) < BE CONFIDENT AND FASTTTTT!!!!
- absolute defination of dont memorize when stuck

---

## Explain (this is what they score)

- EXPLAIN!!!!!! EXPLAIN!!!!!! EXPLAIN!!!!!! Not how you write but how you explain the prob and solution. show your efforts
- IF possible explain the approach on test case
- speak out lound how you think for a optimal solution

---

## Read problem + edge cases

- read que properly
- edge cases
- please check edge cases (length =1 and 2 also imp) + x<= also

---

## New question (not practiced before) — time box, move fast

- if found a new question IMPORTANTTTTTTTTTTTT!!!!!!!!!
- code the brute force if not able to identify for **20min**
- if stuck for **30 min** then ask for small hint
- somehow get the code up and running you can use the debug logs corrent the code its fine but dont sit, move fast.

---

## Patterns (don’t memorize — know when)

- dp works for overlapping subproblems < relate to sotcks

---

## Other

- google docs

---

## Java snippets (quick ref)

**int → char digit**

```java
int digit = 5;
char ch = (char) (digit + '0');
System.out.println(ch); // Output: 5
```

**String**

```java
if (target.equals("0000") == true) return 0;

temp = cur.toCharArray();
String.valueOf(temp)   // not temp.toString()

substring(int beginIndex, int endIndex)
```

**Heap**

```java
PriorityQueue<Integer> maxHeap = new PriorityQueue<>(Comparator.reverseOrder());

PriorityQueue<ListNode> pq = new PriorityQueue<>(Comparator.comparingInt(a -> a.val));
```

**Sort** — please check sorting.

```java
Arrays.sort(nums);   // int[]

Arrays.sort(intervals, (a, b) -> Integer.compare(a[0], b[0]));
// similar idea for PriorityQueue comparator
```

**Mod**

```java
// , -1 % 2 evaluates to -1.
```
