package ru.cdr.office;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

record CatalogPrice(int stackSize, Integer unit, Integer stack, Integer shulker) {
    static CatalogPrice from(JsonObject product) {
        int size = product.has("stack_size") ? product.get("stack_size").getAsInt() : 64;
        Integer piece = !product.has("unit_sale") || product.get("unit_sale").getAsInt() != 0
                ? product.get("price").getAsInt() : null;
        return new CatalogPrice(size, piece, optional(product, "stack_price"), optional(product, "shulker_price"));
    }

    private static Integer optional(JsonObject product, String name) {
        var value = product.get(name);
        return value == null || value.isJsonNull() ? null : value.getAsInt();
    }

    int shulkerSize() {
        return stackSize * 27;
    }

    int increment() {
        return unit != null ? 1 : stack != null ? stackSize : shulkerSize();
    }

    List<Pack> availablePacks(int quantity) {
        var packs = new ArrayList<Pack>(3);
        if (unit != null && quantity >= 1) {
            packs.add(new Pack("1 шт.", 1));
        }
        if (stack != null && quantity >= stackSize && (unit == null || stackSize > 1)) {
            packs.add(new Pack("Стак", stackSize));
        }
        if (shulker != null && quantity >= shulkerSize()) {
            packs.add(new Pack("Шалкер", shulkerSize()));
        }
        return packs;
    }

    record Pack(String label, int quantity) {}

    long total(int quantity) {
        Long perStack = stack == null ? null : stack.longValue();
        if (unit != null) {
            long pieceRate = (long) unit * stackSize;
            perStack = perStack == null ? pieceRate : Math.min(perStack, pieceRate);
        }
        Long perShulker = shulker == null ? null : shulker.longValue();
        long total = 0;
        if (perShulker != null) {
            long rate = perStack == null ? perShulker : Math.min(perShulker, perStack * 27);
            total += (quantity / shulkerSize()) * rate;
            quantity %= shulkerSize();
        }
        if (perStack != null) {
            total += (quantity / stackSize) * perStack;
            quantity %= stackSize;
        }
        if (unit != null) {
            total += (long) quantity * unit;
            quantity = 0;
        }
        return quantity == 0 ? total : -1;
    }

    String display() {
        var prices = new ArrayList<String>(3);
        if (stack != null) {
            prices.add("Стак " + money(stack));
        }
        if (shulker != null) {
            prices.add("Шалкер " + money(shulker));
        }
        if (unit != null) {
            prices.add(money(unit) + " за шт.");
        }
        return prices.isEmpty() ? "Цена уточняется" : String.join(" · ", prices);
    }

    static String money(long amount) {
        return amount + " АР";
    }
}
