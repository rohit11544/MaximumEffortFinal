# 03 — Stock broker + order matching

**Source:** [LC 8021077](https://leetcode.com/discuss/post/8021077/sde2-groww-interview-experience-by-_blac-btqn/) — **passed**.

## MVP

- User, wallet, holdings, place limit buy/sell  
- Match when `buyPrice >= sellPrice` · best price · FIFO at price · **partial fills**  
- Match history records  
- ±20% price band (simplified: vs last trade price)  

## Classes

`User`, `Wallet`, `Order`, `OrderBook`, `MatchingEngine`, `MatchRecord`, `BrokerService`

## Patterns

**Facade** `BrokerService` · order book = `TreeMap` price → queues

## Drill-down

| Q | A |
|---|---|
| Partial fill? | Reduce qty both sides; leave remainder on book |
| FIFO? | `Deque` per price level |
| Band? | Reject if price outside `[ref*0.8, ref*1.2]` |
| Admin/RBAC? | `Role.ADMIN` → `listStock`; users trade listed symbols only |
| vs exchange? | We implement **internal matching** for interview |

## Run

`javac Solution.java SolutionTest.java && java SolutionTest`
