# 14 — Shopping cart & checkout

**MVP:** one user, one cart (`Map<sku,qty>`) → **`CheckoutService.checkout`** → **`pay`**.  
**Extension (verbal):** `CartService` with many carts per user — see [**19-cart-crud**](../19-cart-crud/) for add/remove; **14** for checkout hold + pay.

| Class | Role |
|-------|------|
| **InventoryService** | `addStock`, `reserve`, `release`, `finalizePurchase` |
| **CheckoutService** | `checkout`, `pay`, hold sweeper |
| **PaymentClient** | Dummy; same `PaymentRequest` as **13** |

```bash
javac ShoppingCart.java ShoppingCartTest.java && java ShoppingCartTest
```
