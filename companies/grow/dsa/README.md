# Grow — DSA sprint (3 days)

**Interview:** state **time + space** before code · **5–7 min** clarify · brute force → optimize · edge cases (empty, single, duplicates).

**Target pace:** 10–15 min / medium (timed) · rounds often **medium → harder follow-up** on same pattern.

**Your syllabus map:** [`DSA/DSA_Questions_By_Pattern.md`](../DSA/DSA_Questions_By_Pattern.md) · approaches in [`DSA/DSA_REVISE.md`](../DSA/DSA_REVISE.md) · `Q#` = [`DSA/TEST.md`](../DSA/TEST.md).

**Order in this file:** 1) **DP** (full pattern coverage) → 2) **Graphs** → 3) **Trees** → 4) **HashMap / HashSet** (+ prefix-sum & heap overlap Grow asks for).

---

## Grow-reported + HireStepX (must cover)

| Theme | LeetCode |
|--------|----------|
| Max sum subarray | [53](https://leetcode.com/problems/maximum-subarray/) |
| Longest substring no repeat | [3](https://leetcode.com/problems/longest-substring-without-repeating-characters/) |
| Two Sum → variants | [1](https://leetcode.com/problems/two-sum/), [15](https://leetcode.com/problems/3sum/), [16](https://leetcode.com/problems/3sum-closest/) |
| Merge intervals (sessions) | [56](https://leetcode.com/problems/merge-intervals/) |
| Rotate matrix | [48](https://leetcode.com/problems/rotate-image/) |
| Reverse LL k-group | [25](https://leetcode.com/problems/reverse-nodes-in-k-group/) |
| Cycle / cycle start | [141](https://leetcode.com/problems/linked-list-cycle/), [142](https://leetcode.com/problems/linked-list-cycle-ii/) |
| Merge K sorted lists | [23](https://leetcode.com/problems/merge-k-sorted-lists/) |
| Level order zigzag | [103](https://leetcode.com/problems/binary-tree-zigzag-level-order-traversal/) |
| LCA | [236](https://leetcode.com/problems/lowest-common-ancestor-of-a-binary-tree/) |
| Diameter | [543](https://leetcode.com/problems/diameter-of-binary-tree/) |
| Serialize BT | [297](https://leetcode.com/problems/serialize-and-deserialize-binary-tree/) |
| Coin change min | [322](https://leetcode.com/problems/coin-change/) |
| LIS | [300](https://leetcode.com/problems/longest-increasing-subsequence/) |
| Edit distance | [72](https://leetcode.com/problems/edit-distance/) |
| 0/1 knapsack style | [416](https://leetcode.com/problems/partition-equal-subset-sum/), [494](https://leetcode.com/problems/target-sum/) |
| Islands | [200](https://leetcode.com/problems/number-of-islands/) |
| Dijkstra | [743](https://leetcode.com/problems/network-delay-time/) |
| Cycle directed graph | [207](https://leetcode.com/problems/course-schedule/) |
| Topological sort | [210](https://leetcode.com/problems/course-schedule-ii/) |

**Other Grow threads (add to days below):** [239](https://leetcode.com/problems/sliding-window-maximum/) sliding max · [122](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-ii/) · [135](https://leetcode.com/problems/candy/) · [115](https://leetcode.com/problems/distinct-subsequences/) · [76](https://leetcode.com/problems/minimum-window-substring/) · [1004](https://leetcode.com/problems/max-consecutive-ones-iii/) · [518](https://leetcode.com/problems/coin-change-ii/) ways · [1197](https://leetcode.com/problems/minimum-knight-moves/) · [680](https://leetcode.com/problems/valid-palindrome-ii/) · [162](https://leetcode.com/problems/find-peak-element/) · [540](https://leetcode.com/problems/single-element-in-a-sorted-array/) · [75](https://leetcode.com/problems/sort-colors/) · [11](https://leetcode.com/problems/container-with-most-water/) · delete middle stack (GFG) · remove even-valued LL (custom).

---

## Medium → Hard progression (practice pairs)

Do **A then B** same session; explain how B extends A.

| Medium (A) | Hard / harder (B) |
|------------|-------------------|
| [70](https://leetcode.com/problems/climbing-stairs/) Climbing Stairs | [746](https://leetcode.com/problems/min-cost-climbing-stairs/) Min Cost Stairs |
| [198](https://leetcode.com/problems/house-robber/) House Robber | [213](https://leetcode.com/problems/house-robber-ii/) House Robber II |
| [322](https://leetcode.com/problems/coin-change/) Coin Change min | [518](https://leetcode.com/problems/coin-change-ii/) Coin Change II ways |
| [416](https://leetcode.com/problems/partition-equal-subset-sum/) Partition / subset | [494](https://leetcode.com/problems/target-sum/) Target Sum |
| [1143](https://leetcode.com/problems/longest-common-subsequence/) LCS | [72](https://leetcode.com/problems/edit-distance/) Edit Distance |
| [300](https://leetcode.com/problems/longest-increasing-subsequence/) LIS DP | [354](https://leetcode.com/problems/russian-doll-envelopes/) Russian Doll |
| [121](https://leetcode.com/problems/best-time-to-buy-and-sell-stock/) Stock I | [122](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-ii/) Stock II |
| [122](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-ii/) Stock II | [123](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-iii/) Stock III |
| [123](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-iii/) Stock III | [188](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-iv/) Stock IV |
| [188](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-iv/) Stock IV | [309](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-with-cooldown/) Cooldown |
| [200](https://leetcode.com/problems/number-of-islands/) Islands | [695](https://leetcode.com/problems/max-area-of-island/) Max Area Island |
| [207](https://leetcode.com/problems/course-schedule/) Course I | [210](https://leetcode.com/problems/course-schedule-ii/) Course II |
| [102](https://leetcode.com/problems/binary-tree-level-order-traversal/) Level order | [103](https://leetcode.com/problems/binary-tree-zigzag-level-order-traversal/) Zigzag |
| [104](https://leetcode.com/problems/maximum-depth-of-binary-tree/) Max depth | [124](https://leetcode.com/problems/binary-tree-maximum-path-sum/) Max path sum |
| [543](https://leetcode.com/problems/diameter-of-binary-tree/) Diameter | [124](https://leetcode.com/problems/binary-tree-maximum-path-sum/) Max path sum |
| [1](https://leetcode.com/problems/two-sum/) Two Sum | [15](https://leetcode.com/problems/3sum/) 3Sum |
| [3](https://leetcode.com/problems/longest-substring-without-repeating-characters/) Longest substr | [76](https://leetcode.com/problems/minimum-window-substring/) Min window |
| [560](https://leetcode.com/problems/subarray-sum-equals-k/) Subarray sum K | [974](https://leetcode.com/problems/subarray-sums-divisible-by-k/) Divisible by K |
| [239](https://leetcode.com/problems/sliding-window-maximum/) Sliding max | [42](https://leetcode.com/problems/trapping-rain-water/) Trapping rain (stack/2ptr) |

---

## 1. Dynamic Programming (all patterns from `DSA/` — do this block first)

### 1D DP — `Q115–Q121`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [70](https://leetcode.com/problems/climbing-stairs/) | Climbing Stairs | E | Q115 |
| [198](https://leetcode.com/problems/house-robber/) | House Robber | M | Q116 |
| [213](https://leetcode.com/problems/house-robber-ii/) | House Robber II | M | Q117 |
| [746](https://leetcode.com/problems/min-cost-climbing-stairs/) | Min Cost Climbing Stairs | M | Q118 |
| [91](https://leetcode.com/problems/decode-ways/) | Decode Ways | M | Q119 |
| [53](https://leetcode.com/problems/maximum-subarray/) | Maximum Subarray (Kadane) | M | Q120 |
| [55](https://leetcode.com/problems/jump-game/) | Jump Game | M | Q121 |
| [45](https://leetcode.com/problems/jump-game-ii/) | Jump Game II | M | Q148 |

### Grid DP — `Q122–Q125`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [62](https://leetcode.com/problems/unique-paths/) | Unique Paths | M | Q122 |
| [63](https://leetcode.com/problems/unique-paths-ii/) | Unique Paths II | M | Q123 |
| [64](https://leetcode.com/problems/minimum-path-sum/) | Minimum Path Sum | M | Q124 |
| [120](https://leetcode.com/problems/triangle/) | Triangle | M | Q125 |

### Knapsack family — `Q126–Q132` (+ Grow coin / subset)

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| — | Subset Sum (classic) | M | Q126 |
| [416](https://leetcode.com/problems/partition-equal-subset-sum/) | Partition Equal Subset Sum | M | Q127 |
| [494](https://leetcode.com/problems/target-sum/) | Target Sum | M | Q128 |
| [1049](https://leetcode.com/problems/last-stone-weight-ii/) | Last Stone Weight II | M | Q129 |
| [322](https://leetcode.com/problems/coin-change/) | Coin Change (min coins) | M | Q130 |
| [518](https://leetcode.com/problems/coin-change-ii/) | Coin Change II (# ways) | M | Q131 |
| [343](https://leetcode.com/problems/integer-break/) | Integer Break | M | Q132 |

### String DP — `Q133–Q136`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [1143](https://leetcode.com/problems/longest-common-subsequence/) | Longest Common Subsequence | M | Q133 |
| [72](https://leetcode.com/problems/edit-distance/) | Edit Distance | M | Q134 |
| [516](https://leetcode.com/problems/longest-palindromic-subsequence/) | Longest Palindromic Subsequence | M | Q135 |
| [139](https://leetcode.com/problems/word-break/) | Word Break | M | Q136 |
| [115](https://leetcode.com/problems/distinct-subsequences/) | Distinct Subsequences | H | Grow |

### Subsequence DP — `Q137–Q139`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [300](https://leetcode.com/problems/longest-increasing-subsequence/) | LIS (DP O(n²)) | M | Q137 |
| [300](https://leetcode.com/problems/longest-increasing-subsequence/) | LIS (patience O(n log n)) | M | Q138 |
| [354](https://leetcode.com/problems/russian-doll-envelopes/) | Russian Doll Envelopes | H | Q139 |

### Tree DP — `Q140–Q142`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [337](https://leetcode.com/problems/house-robber-iii/) | House Robber III | M | Q140 |
| [124](https://leetcode.com/problems/binary-tree-maximum-path-sum/) | Binary Tree Maximum Path Sum | H | Q141 |
| [543](https://leetcode.com/problems/diameter-of-binary-tree/) | Diameter of Binary Tree | M | Q142 |

### Stock / transaction DP (all levels — Grow)

| LC | Problem | Diff | Note |
|----|---------|------|------|
| [121](https://leetcode.com/problems/best-time-to-buy-and-sell-stock/) | Best Time I (1 txn) | E | |
| [122](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-ii/) | Best Time II (unlimited) | M | Grow |
| [123](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-iii/) | Best Time III (2 txn) | H | |
| [188](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-iv/) | Best Time IV (k txn) | H | |
| [309](https://leetcode.com/problems/best-time-to-buy-and-sell-stock-with-cooldown/) | With Cooldown | M | state machine DP |

### Greedy often asked with DP (Grow)

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [135](https://leetcode.com/problems/candy/) | Candy | H | Q144 |

### Hard DP (1–2 if time — interview stretch)

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [312](https://leetcode.com/problems/burst-balloons/) | Burst Balloons | H | Q193 |
| [1463](https://leetcode.com/problems/cherry-pickup-ii/) | Cherry Pickup II | H | Q194 |

**DP block total:** 28 core (`Q115–Q142`) + 5 stock + candy + distinct subseq ≈ **35** — **Day 1 focus.**

---

## 2. Graphs (full `DSA/` graph section + HireStepX)

### BFS — `Q59–Q66`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [200](https://leetcode.com/problems/number-of-islands/) | Number of Islands | M | Q59 |
| [994](https://leetcode.com/problems/rotting-oranges/) | Rotting Oranges | M | Q60 |
| [1091](https://leetcode.com/problems/shortest-path-in-binary-matrix/) | Shortest Path in Binary Matrix | M | Q61 |
| [752](https://leetcode.com/problems/open-the-lock/) | Open the Lock | M | Q62 |
| [127](https://leetcode.com/problems/word-ladder/) | Word Ladder | H | Q63 |
| [286](https://leetcode.com/problems/walls-and-gates/) | Walls and Gates | M | Q64 |
| [133](https://leetcode.com/problems/clone-graph/) | Clone Graph | M | Q65 |
| [197](https://leetcode.com/problems/find-if-path-exists-in-graph/) | Path Exists | E | Q66 |
| [1197](https://leetcode.com/problems/minimum-knight-moves/) | Minimum Knight Moves | M | Grow BFS |

### DFS — `Q67–Q69`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [695](https://leetcode.com/problems/max-area-of-island/) | Max Area of Island | M | Q67 |
| [130](https://leetcode.com/problems/surrounded-regions/) | Surrounded Regions | M | Q68 |
| [417](https://leetcode.com/problems/pacific-atlantic-water-flow/) | Pacific Atlantic Water Flow | M | Q69 |

### Union Find — `Q70–Q73`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [547](https://leetcode.com/problems/number-of-provinces/) | Number of Provinces | M | Q70 |
| [684](https://leetcode.com/problems/redundant-connection/) | Redundant Connection | M | Q71 |
| [721](https://leetcode.com/problems/accounts-merge/) | Accounts Merge | M | Q72 |
| [305](https://leetcode.com/problems/number-of-islands-ii/) | Number of Islands II | H | Q73 |

### Topological sort — `Q74–Q78`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [207](https://leetcode.com/problems/course-schedule/) | Course Schedule | M | Q74 |
| [210](https://leetcode.com/problems/course-schedule-ii/) | Course Schedule II | M | Q75 |
| [269](https://leetcode.com/problems/alien-dictionary/) | Alien Dictionary | H | Q76 |
| [1136](https://leetcode.com/problems/parallel-courses/) | Parallel Courses | M | Q77 |
| [310](https://leetcode.com/problems/minimum-height-trees/) | Minimum Height Trees | M | Q78 |

### Dijkstra / weighted — `Q79–Q83`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [743](https://leetcode.com/problems/network-delay-time/) | Network Delay Time | M | Q79 |
| [787](https://leetcode.com/problems/cheapest-flights-within-k-stops/) | Cheapest Flights Within K Stops | M | Q80 |
| [1514](https://leetcode.com/problems/path-with-maximum-probability/) | Path with Maximum Probability | M | Q81 |
| [1631](https://leetcode.com/problems/path-with-minimum-effort/) | Path With Minimum Effort | M | Q82 |
| [778](https://leetcode.com/problems/swim-in-rising-water/) | Swim in Rising Water | H | Q83 |

**Graph block total:** **26** (`Q59–Q83`) + knight — **Day 2 focus.**

---

## 3. Trees / BST / Heap (Grow tree list + `DSA/`)

### Binary tree DFS — `Q84–Q91`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [104](https://leetcode.com/problems/maximum-depth-of-binary-tree/) | Max Depth | E | Q84 |
| [110](https://leetcode.com/problems/balanced-binary-tree/) | Balanced Binary Tree | E | Q85 |
| [101](https://leetcode.com/problems/symmetric-tree/) | Symmetric Tree | E | Q86 |
| [100](https://leetcode.com/problems/same-tree/) | Same Tree | E | Q87 |
| [572](https://leetcode.com/problems/subtree-of-another-tree/) | Subtree of Another Tree | E | Q88 |
| [112](https://leetcode.com/problems/path-sum/) | Path Sum | E | Q89 |
| [113](https://leetcode.com/problems/path-sum-ii/) | Path Sum II | M | Q89 |
| [236](https://leetcode.com/problems/lowest-common-ancestor-of-a-binary-tree/) | LCA of BT | M | Q90 |
| [297](https://leetcode.com/problems/serialize-and-deserialize-binary-tree/) | Serialize / Deserialize | H | Q91 |

### Binary tree BFS — `Q92–Q95`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [102](https://leetcode.com/problems/binary-tree-level-order-traversal/) | Level Order | M | Q92 |
| [199](https://leetcode.com/problems/binary-tree-right-side-view/) | Right Side View | M | Q93 |
| [103](https://leetcode.com/problems/binary-tree-zigzag-level-order-traversal/) | Zigzag Level Order | M | Q94 |
| [637](https://leetcode.com/problems/average-of-levels-in-binary-tree/) | Average of Levels | E | Q95 |

### BST — `Q96–Q101`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [98](https://leetcode.com/problems/validate-binary-search-tree/) | Validate BST | M | Q96 |
| [235](https://leetcode.com/problems/lowest-common-ancestor-of-a-binary-search-tree/) | LCA of BST | M | Q97 |
| [700](https://leetcode.com/problems/search-in-a-binary-search-tree/) | Search BST | E | Q98 |
| [701](https://leetcode.com/problems/insert-into-a-binary-search-tree/) | Insert BST | M | Q98 |
| [450](https://leetcode.com/problems/delete-node-in-a-bst/) | Delete BST | M | Q98 |
| [230](https://leetcode.com/problems/kth-smallest-element-in-a-bst/) | Kth Smallest in BST | M | Q99 |
| [108](https://leetcode.com/problems/convert-sorted-array-to-binary-search-tree/) | Sorted Array → BST | M | Q100 |
| [530](https://leetcode.com/problems/minimum-absolute-difference-in-bst/) | Min Abs Diff BST | E | Q101 |

### Heap (Grow: top-K stocks / queries) — `Q102–Q109`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [215](https://leetcode.com/problems/kth-largest-element-in-an-array/) | Kth Largest | M | Q102 |
| [347](https://leetcode.com/problems/top-k-frequent-elements/) | Top K Frequent | M | Q103 |
| [23](https://leetcode.com/problems/merge-k-sorted-lists/) | Merge K Sorted Lists | H | Q105 |
| [239](https://leetcode.com/problems/sliding-window-maximum/) | Sliding Window Maximum | H | Grow |
| [295](https://leetcode.com/problems/find-median-from-data-stream/) | Find Median from Data Stream | H | Q106 |
| [621](https://leetcode.com/problems/task-scheduler/) | Task Scheduler | M | Q108 |

**Tree + heap block:** **~30** — **Day 3 AM.**

---

## 4. HashMap / HashSet (+ prefix sum + sliding window Grow arrays)

### Hashing / frequency — `Q22–Q26`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [1](https://leetcode.com/problems/two-sum/) | Two Sum | E | Q22 |
| [242](https://leetcode.com/problems/valid-anagram/) | Valid Anagram | E | Q23 |
| [49](https://leetcode.com/problems/group-anagrams/) | Group Anagrams | M | Q24 |
| [128](https://leetcode.com/problems/longest-consecutive-sequence/) | Longest Consecutive Sequence | M | Q25 |
| [347](https://leetcode.com/problems/top-k-frequent-elements/) | Top K Frequent (bucket) | M | Q26 |

### Prefix sum + HashMap — `Q17–Q20`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [560](https://leetcode.com/problems/subarray-sum-equals-k/) | Subarray Sum Equals K | M | Q17 |
| [525](https://leetcode.com/problems/contiguous-array/) | Contiguous Array | M | Q19 |
| [974](https://leetcode.com/problems/subarray-sums-divisible-by-k/) | Subarray Sums Divisible by K | M | Q20 |

### Two pointers / sliding (Grow strings & arrays) — `Q4–Q16`

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [15](https://leetcode.com/problems/3sum/) | 3Sum | M | Q5 |
| [16](https://leetcode.com/problems/3sum-closest/) | 3Sum Closest | M | Grow variant |
| [11](https://leetcode.com/problems/container-with-most-water/) | Container With Most Water | M | Q7 |
| [3](https://leetcode.com/problems/longest-substring-without-repeating-characters/) | Longest Substring | M | Q12 |
| [76](https://leetcode.com/problems/minimum-window-substring/) | Minimum Window Substring | H | Q14 |
| [1004](https://leetcode.com/problems/max-consecutive-ones-iii/) | Max Consecutive Ones III | M | Grow |
| [239](https://leetcode.com/problems/sliding-window-maximum/) | Sliding Window Maximum | H | Grow |

### Intervals / matrix (HireStepX)

| LC | Problem | Diff | Q# |
|----|---------|------|-----|
| [56](https://leetcode.com/problems/merge-intervals/) | Merge Intervals | M | Q27 |
| [57](https://leetcode.com/problems/insert-interval/) | Insert Interval | M | Q28 |
| [48](https://leetcode.com/problems/rotate-image/) | Rotate Image | M | Q54 |

### Binary search (Grow)

| LC | Problem | Diff |
|----|---------|------|
| [162](https://leetcode.com/problems/find-peak-element/) | Find Peak Element | M |
| [540](https://leetcode.com/problems/single-element-in-a-sorted-array/) | Single Element Sorted Array | M |

**Hash + array block:** **~25** — **Day 3 PM.**

---

## 5. Linked list & stack (Grow extras — if time)

| LC | Problem | Diff | Note |
|----|---------|------|------|
| [25](https://leetcode.com/problems/reverse-nodes-in-k-group/) | Reverse K Group | H | HireStepX |
| [141](https://leetcode.com/problems/linked-list-cycle/) | Cycle | E | Q149 |
| [142](https://leetcode.com/problems/linked-list-cycle-ii/) | Cycle Start | M | Q150 |
| [2095](https://leetcode.com/problems/delete-the-middle-node-of-a-linked-list/) | Delete Middle | M | |
| [75](https://leetcode.com/problems/sort-colors/) | Sort 0 1 2 | M | Grow |
| [496](https://leetcode.com/problems/next-greater-element-i/) | Next Greater | E | Q51 |
| — | Delete middle of stack | M | GFG |

---

## 3-day schedule (6 h/day — realistic)

| Day | Block | What |
|-----|--------|------|
| **Day 1** | DP | All §1 tables: knapsack + string + LIS + **full stock I→IV + cooldown** + tree DP 124/543/337 |
| **Day 2** | Graph | BFS islands/oranges/knight + **207/210** + **743** + clone + word ladder if time |
| **Day 3 AM** | Trees | 102/103/236/297/543/98/230 + serialize |
| **Day 3 PM** | Hash | 1/560/49/128 + window 3/76/1004/239 + 56/53 + 162/540 |

**Volume:** ~**90–100 distinct LC** in list above (your repo’s **P0/P1** for DP+Graph+Tree+Hash). You do **not** need 108 solves in 3 days — prioritize **timed** mediums + **one hard follow-up** per pattern.

**Friday mock (45–60 min):** 1 DP (stock or knapsack) + 1 graph (topo or BFS) — full aloud protocol.

---

## Verbal only

- Poison wine **10 rats** (2¹⁰)  
- Newspaper pages (pairs sum to 65)

---

## Checklist before interview

- [ ] Stated **TC/SC** before code on last 10 problems  
- [ ] Stock **121 → 122 → 123 → 188** (and cooldown) once each  
- [ ] **Coin 322 + 518** + subset **416**  
- [ ] **LCS → Edit**  
- [ ] **200 + 207/210 + 743**  
- [ ] **103 + 236 + 297 + 543**  
- [ ] **560 + 3 + 76**  

Code templates: [`DSA/DSA_revise_code.md`](../DSA/DSA_revise_code.md).
