package ru.cdr.office;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

import java.util.List;

final class OfficePractice {
    static final OfficeClient.Organization COMPANY = new OfficeClient.Organization(1, "Пробная контора", "DemoSeller");
    static final JsonObject PRODUCT = json("""
            {"id":11,"name":"Кирпичи","item":"minecraft:bricks","components":{},"active":1,
             "available":128,"price":2,"stack_size":64,"stack_price":96,"unit_sale":1,"category":"crafted"}
            """);
    static final JsonObject ORGANIZATIONS = json("""
            {"organizations":[{"id":1,"name":"Пробная контора","owner":"DemoSeller"}]}
            """);
    static final JsonObject PRODUCTS = json("""
            {"products":[%s]}
            """.formatted(PRODUCT));
    static final JsonObject ORDER = json("""
            {"id":12,"status":"new","organization_name":"Пробная контора","buyer":"DemoBuyer","total":16,
             "mine":true,"managed":false,"created":"2026-01-01T10:00:00+00:00",
             "lines":[{"name":"Кирпичи","quantity":8,"price":2}]}
            """);
    static final JsonObject ORDERS = json("""
            {"orders":[%s]}
            """.formatted(ORDER));
    static final JsonObject INCOMING_ORDER = json("""
            {"id":13,"status":"new","organization_name":"Пробная контора","buyer":"DemoBuyer","total":16,
             "mine":false,"managed":true,"created":"2026-01-01T10:00:00+00:00",
             "lines":[{"name":"Кирпичи","quantity":8,"price":2}],
             "allocations":[{"product_name":"Кирпичи","quantity":8,"container_name":"Строительные материалы",
                             "warehouse_name":"Учебный склад","x":24,"y":64,"z":18,"server":"demo","dimension":"minecraft:overworld"}]}
            """);
    static final JsonObject INCOMING_ORDERS = json("""
            {"orders":[%s]}
            """.formatted(INCOMING_ORDER));
    static final JsonObject TRADE_STATISTICS = json("""
            {"deal_count":1,"turnover":16,"players":[{"name":"DemoSeller","sold":1,"bought":0,"earned":16}]}
            """);
    static final JsonObject ANALYTICS = json("""
            {"deals":1,"revenue":16,"visits":4,"visitors":3,"series":[
              {"date":"2026-01-01","deals":0,"revenue":0,"visits":1},
              {"date":"2026-01-02","deals":1,"revenue":16,"visits":3}]}
            """);
    static final JsonObject SUPPLIER_REQUEST = json("""
            {"id":31,"item":"minecraft:bricks","name":"Кирпичи","components":{},"buyer":"DemoBuyer",
             "buyer_login":"DemoBuyer","price":2,"target":64,"received":0,"pending":0,"status":"open",
             "note":"Нужны кирпичи для стройки","mine":false,"can_supply":true,"deliveries":[]}
            """);
    static final JsonObject OWN_REQUEST = json("""
            {"id":32,"item":"minecraft:bricks","name":"Кирпичи","components":{},"buyer":"DemoBuyer",
             "price":2,"target":null,"received":0,"pending":8,"status":"open","mine":true,"can_supply":false,
             "deliveries":[{"id":22,"seller":"DemoSeller","organization":"Пробная контора","quantity":8,
                            "status":"pending","created":"2026-01-01T10:00:00+00:00"}]}
            """);
    static final JsonObject REQUESTS = json("""
            {"purchases":[%s]}
            """.formatted(SUPPLIER_REQUEST));
    static final JsonObject OWN_BOARD = json("""
            {"purchases":[%s]}
            """.formatted(OWN_REQUEST));
    static final JsonObject CHEST = json("""
            {"id":"demo-container","name":"Строительные материалы","warehouse_name":"Учебный склад",
             "warehouse_owner_name":"DemoKeeper","employee":"DemoKeeper","kind":"chest","x":24,"y":64,"z":18,
             "server":"demo","dimension":"minecraft:overworld","created":"2026-01-01T10:00:00+00:00",
             "scanned":"2026-01-01T10:00:00+00:00"}
            """);
    static final JsonObject WAREHOUSE = json("""
            {"warehouses":[{"id":1,"name":"Учебный склад","owner_name":"DemoKeeper","owner":3}],
             "accounts":[{"id":3,"name":"DemoKeeper","role":"warehouse","enabled":1,"login":"DemoKeeper"}],
             "containers":[%s],"inventory":[{"container":"demo-container","item":"minecraft:bricks","components":{},
                 "product":11,"product_name":"Кирпичи","quantity":128,"max_stack":64,
                 "warehouse_name":"Учебный склад","container_name":"Строительные материалы"}]}
            """.formatted(CHEST));

    private static final int BRASS = 0xffbe8642;
    private final OfficeScreen returnTo;
    private final OfficeClient office;
    private final List<OfficeLesson> lessons;
    private int chapter;
    private int index;

    OfficePractice(OfficeScreen returnTo, OfficeClient liveOffice) {
        this.returnTo = returnTo;
        office = liveOffice.practiceCopy();
        office.selectOrganization(COMPANY);
        lessons = OfficeLesson.guide(office.session(), office.officeKey(), office.warehouseKey());
    }

    OfficeScreen screen() {
        return OfficeScreen.practiceScreen(this, office);
    }

    OfficeScreen returnTo() {
        return returnTo;
    }

    String audience() {
        return OfficeLesson.audience(office.session());
    }

    OfficeLesson.Exercise exercise() {
        return lessons.get(chapter).exercises().get(index);
    }

    boolean advance() {
        if (index + 1 < lessons.get(chapter).exercises().size()) {
            index++;
        } else if (chapter + 1 < lessons.size()) {
            index = 0;
            chapter++;
        } else {
            return false;
        }
        return true;
    }

    void draw(GuiGraphicsExtractor graphics, Font font, int width, int height, AbstractWidget target) {
        int tx = target.getX();
        int ty = target.getY();
        int tw = target.getWidth();
        int th = target.getHeight();
        int bubbleWidth = Math.min(244, width - 18);
        var text = font.split(Component.literal(exercise().description()), bubbleWidth - 20);
        int bubbleHeight = 29 + text.size() * (font.lineHeight + 2);
        var box = Placement.fit(width, height, bubbleWidth, bubbleHeight, tx, ty, tw, th);
        boolean dark = office.darkTheme();
        int ink = OfficeColor.LESSON_INK.forTheme(dark);
        graphics.outline(tx - 2, ty - 2, tw + 4, th + 4, 0xffffce7e);
        graphics.outline(tx - 3, ty - 3, tw + 6, th + 6, 0xff9a5c2c);
        arrow(graphics, box.side(), tx, ty, tw, th);
        graphics.fill(box.x() + 2, box.y() + 3, box.x() + bubbleWidth + 2, box.y() + bubbleHeight + 3, 0x7b362116);
        graphics.fill(box.x(), box.y(), box.x() + bubbleWidth, box.y() + bubbleHeight, OfficeColor.LESSON.forTheme(dark));
        graphics.outline(box.x(), box.y(), bubbleWidth, bubbleHeight, BRASS);
        String title = (chapter + 1) + "/" + lessons.size() + " · " + lessons.get(chapter).title();
        graphics.text(font, Component.literal(title).withStyle(style -> style.withBold(true)), box.x() + 10, box.y() + 8, ink, false);
        graphics.horizontalLine(box.x() + 9, box.x() + bubbleWidth - 10, box.y() + 21, OfficeColor.LESSON_RULE.forTheme(dark));
        int by = box.y() + 25;
        for (var line : text) {
            graphics.text(font, line, box.x() + 10, by, ink, false);
            by += font.lineHeight + 2;
        }
    }

    private static void arrow(GuiGraphicsExtractor g, Side side, int x, int y, int width, int height) {
        int cx = x + width / 2;
        int cy = y + height / 2;
        switch (side) {
            case RIGHT -> g.fill(x + width + 8, cy - 1, x + width + 13, cy + 2, BRASS);
            case LEFT -> g.fill(x - 13, cy - 1, x - 8, cy + 2, BRASS);
            case BELOW -> g.fill(cx - 1, y + height + 8, cx + 2, y + height + 13, BRASS);
            case ABOVE -> g.fill(cx - 1, y - 13, cx + 2, y - 8, BRASS);
        }
        for (int i = 0; i < 6; i++) {
            switch (side) {
                case RIGHT -> g.fill(x + width + 4 + i, cy - i, x + width + 5 + i, cy + i + 1, BRASS);
                case LEFT -> g.fill(x - 5 - i, cy - i, x - 4 - i, cy + i + 1, BRASS);
                case BELOW -> g.fill(cx - i, y + height + 4 + i, cx + i + 1, y + height + 5 + i, BRASS);
                case ABOVE -> g.fill(cx - i, y - 5 - i, cx + i + 1, y - 4 - i, BRASS);
            }
        }
    }

    private enum Side { RIGHT, LEFT, BELOW, ABOVE }

    record Placement(int x, int y, Side side) {
        static Placement fit(int width, int height, int w, int h, int x, int y, int targetWidth, int targetHeight) {
            int gap = 13;
            int cy = Math.clamp(y + (targetHeight - h) / 2, 6, Math.max(6, height - h - 6));
            int cx = Math.clamp(x + (targetWidth - w) / 2, 6, Math.max(6, width - w - 6));
            if (x + targetWidth + gap + w <= width - 6) {
                return new Placement(x + targetWidth + gap, cy, Side.RIGHT);
            }
            if (x - gap - w >= 6) {
                return new Placement(x - gap - w, cy, Side.LEFT);
            }
            if (y + targetHeight + gap + h <= height - 6) {
                return new Placement(cx, y + targetHeight + gap, Side.BELOW);
            }
            return new Placement(cx, Math.max(6, y - h - gap), Side.ABOVE);
        }
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
