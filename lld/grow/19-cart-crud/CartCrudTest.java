public class CartCrudTest {
    public static void main(String[] args) {
        CartService service = new CartService();
        service.addProduct("A", 100);

        service.addItem("u1", "A", 2);
        service.addItem("u1", "A", 1);
        if (service.viewCart("u1").get("A") != 3) {
            throw new AssertionError("add should merge qty");
        }
        if (service.subtotalCents("u1") != 300) {
            throw new AssertionError("subtotal");
        }

        service.applyDiscount("u1", DiscountStrategyFactory.percent(10));
        if (service.totalCents("u1") != 270) {
            throw new AssertionError("10% off 300 = 270");
        }

        service.updateQuantity("u1", "A", 0);
        if (!service.viewCart("u1").isEmpty()) {
            throw new AssertionError("qty 0 should remove line");
        }

        CartCrud.main(new String[0]);
        System.out.println("19-cart-crud: ok");
    }
}
