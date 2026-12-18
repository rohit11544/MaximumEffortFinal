# 19 — Cart CRUD (add / remove / qty / subtotal)

Classic **e-commerce cart** slice — no hold, no payment. Checkout + reserve + pay → [**14-shopping-cart**](../14-shopping-cart/).

| Class | Role |
|-------|------|
| `ProductCatalog` | sku → price (cents) |
| `Cart` | `Map<sku, qty>` + per-cart lock |
| `CartService` | `addItem`, `updateQuantity`, `removeItem`, `viewCart`, `subtotalCents`, **`totalCents`** |
| **`DiscountStrategy`** | **`Percent` / `Flat`** via **`DiscountStrategyFactory`** (OCP) |

```bash
javac CartCrud.java CartCrudTest.java && java CartCrudTest
```

Footer in `CartCrud.java` — vs **14**, optional extensions.
