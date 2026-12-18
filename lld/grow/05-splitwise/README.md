# 05 — Splitwise

**Source:** [LC 2013143](https://leetcode.com/discuss/post/2013143/groww-machine-coding-round-sde-2-design-i9gou/) — **selected**.

## MVP

- Users, groups, add expense (equal split), balances `who owes whom`  
- **SplitStrategy** for custom splits later  

## Drill-down

| Q | A |
|---|---|
| Simplify debts? | `simplify(groupId)` — greedy heaps on net balances |
| OCP? | `EqualSplitStrategy` + `setSplitStrategy` |

## Run

`javac Splitwise.java SplitwiseTest.java && java SplitwiseTest`
