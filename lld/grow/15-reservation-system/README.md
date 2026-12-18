# 15 — Reservation & checkout

**Same pattern as [14-shopping-cart](../14-shopping-cart/):** `SeatInventoryService` + **`CheckoutService`** + dummy **`PaymentClient`** (real logic in **13**).

| Cart (14) | Reservation (15) |
|-----------|------------------|
| `InventoryService` / SKU | `SeatInventoryService` / seat |
| `reserve` / `finalize` | `hold` / `confirm` |
| `checkout(Map<sku,qty>)` | `checkout(List<seatId>, userId)` |

```bash
javac ReservationSystem.java ReservationSystemTest.java && java ReservationSystemTest
```

Footer in `ReservationSystem.java` — MVP vs multi-booking extension.
