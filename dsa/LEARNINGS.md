# DSA — Learnings & interview notes

Short, reusable snippets (not full problem lists).  
Syllabus: [`DSA_REVISE.md`](./DSA_REVISE.md) · patterns: [`DSA_Questions_By_Pattern.md`](./DSA_Questions_By_Pattern.md) · Grow sprint: [`../grow/dsa/README.md`](../grow/dsa/README.md).

---

## Binary search — midpoint & base cases

### 1. Midpoint formulas

```java
// Lower mid (round down)
int mid = left + (right - left) / 2;

// Upper mid (round up)
int mid = left + (right - left + 1) / 2;
```

- Prefer these over `(left + right) / 2` to avoid integer overflow.
- **Lower mid:** midpoint rounded **down**.
- **Upper mid:** midpoint rounded **up**.

### 2. Which midpoint should I use?

**Lower mid** — when updating `right = mid`:

```java
while (left < right) {
    int mid = left + (right - left) / 2;

    if (condition(mid)) {
        right = mid;
    } else {
        left = mid + 1;
    }
}
```

- Typical use: find the **first** valid index / first `true`.
- Converges to the **leftmost** valid answer.

**Upper mid** — when updating `left = mid`:

```java
while (left < right) {
    int mid = left + (right - left + 1) / 2;

    if (condition(mid)) {
        left = mid;
    } else {
        right = mid - 1;
    }
}
```

- Typical use: find the **last** valid index / last `true`.
- Prevents an **infinite loop** when `left` and `right` differ by 1.

### 3. Standard binary search — exact target

```java
while (left <= right) {
    int mid = left + (right - left) / 2;

    if (nums[mid] == target) return mid;
    else if (nums[mid] < target) left = mid + 1;
    else right = mid - 1;
}
return -1;
```

- Use `left <= right` because the search range is **inclusive**.
- Either midpoint works here; **lower mid** is conventional.

### 4. Base cases / loop conditions

| Search style | Loop condition | Typical use |
|--------------|----------------|-------------|
| Exact target | `left <= right` | Find target or return -1 |
| Boundary search | `left < right` | Find first/last valid position |
| Answer-space BS | Depends on boundary updates | Minimum feasible / maximum feasible answer |

### 5. Quick interview rules

- `right = mid` → **lower mid**.
- `left = mid` → **upper mid**.
- `left = mid + 1` and `right = mid - 1` → ordinary **lower mid** is fine.
- Always ensure **every iteration shrinks** the search range.
- **Answer-space** binary search:
  - Find **minimum** feasible answer → usually **lower mid**.
  - Find **maximum** feasible answer → usually **upper mid**.
- For **sorted array to BST**, either middle is valid; **lower mid** is a common choice.

---

*Add more sections below as you collect notes (sliding window, graph templates, DP state, …).*
