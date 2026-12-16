package ru.cdr.office;

import java.util.ArrayList;
import java.util.List;

record OfficeLesson(String title, List<Exercise> exercises) {
    enum Cue {
        CATALOG, COMPANY, ADD_ITEM, ADD_QUANTITY, CART, CHECKOUT, VIEW_ORDER, WRITE_REVIEW, RATE_REVIEW, PUBLISH_REVIEW,
        PURCHASES, MAKE_REQUEST, PICK_ITEM, PUBLISH, STANDING, MY_REQUESTS, VIEW_REQUEST, RECEIVE,
        REPLY, SUPPLY, RECORD_SUPPLY, WAREHOUSE, WAREHOUSE_MODE, CHOOSE_WAREHOUSE, PICK_WAREHOUSE, REGISTER,
        CONTENTS, REFRESH, ADMIN, WAREHOUSES, ACCESS, ASSORTMENT, ADD_PRODUCT, SAVE_PRODUCT,
        ORDERS, ACCEPT_ORDER, COMPLETE_ORDER, TRADE_STATISTICS, ANALYTICS
    }

    enum Scene {
        DIRECTORY, CATALOG, PRODUCT, CART, ORDERS, ORDER, ORDER_REVIEW, REVIEW_RATING, REVIEW_PUBLISH,
        PURCHASE_BOARD, PURCHASE_ITEMS, NEW_REQUEST,
        STANDING_REQUEST, PUBLISHED_REQUEST, OWN_BOARD, OWN_REQUEST, SUPPLIER_REQUEST, SUPPLY,
        WAREHOUSE, REGISTER, WAREHOUSE_PICKER, STOCK, MANAGEMENT, WAREHOUSES, ACCESS, PRODUCT_PICKER, EDIT_PRODUCT,
        INCOMING_ORDERS, INCOMING_ORDER, PREPARED_ORDER, TRADE_STATISTICS, ANALYTICS
    }

    record Exercise(Scene scene, Cue cue, String description) {}

    static List<OfficeLesson> guide(OfficeClient.Session session, String officeKey, String warehouseKey) {
        return session.employee() ? sellerGuide(session.owner(), warehouseKey) : buyerGuide(officeKey);
    }

    static String audience(OfficeClient.Session session) {
        if (session.owner()) {
            return "директора";
        }
        return session.employee() ? "сотрудника склада" : "покупателя";
    }

    private static List<OfficeLesson> buyerGuide(String officeKey) {
        var lessons = new ArrayList<OfficeLesson>();
        lessons.add(lesson("Как открыть контору",
                step(Scene.DIRECTORY, Cue.CATALOG,
                        "«" + officeKey + "» открывает АТС в мире. Нажмите «Каталог», чтобы увидеть конторы. Кнопка «?» повторяет обучение.")));
        lessons.add(lesson("Выбор продавца",
                step(Scene.DIRECTORY, Cue.COMPANY,
                        "На плитке есть название конторы и ник владельца. Нажмите плитку, чтобы посмотреть её товары.")));
        lessons.add(lesson("Заказ из каталога",
                step(Scene.CATALOG, Cue.ADD_ITEM, "В списке видны цена и остаток. Нажмите «В корзину», чтобы выбрать количество."),
                step(Scene.PRODUCT, Cue.ADD_QUANTITY, "Проверьте количество и сумму. Нажмите «Добавить», чтобы положить товар в корзину."),
                step(Scene.CATALOG, Cue.CART, "Товар добавлен. Откройте «Корзину», чтобы проверить весь заказ у этого продавца."),
                step(Scene.CART, Cue.CHECKOUT, "Кнопка «Оформить заказ» резервирует товар. Передачу и оплату согласуйте с продавцом в игре."),
                step(Scene.ORDERS, Cue.VIEW_ORDER, "Нажмите «Открыть», чтобы посмотреть состав и состояние заказа."),
                step(Scene.ORDER_REVIEW, Cue.WRITE_REVIEW, "После выдачи заказа можно оценить контору. Нажмите «Оставить отзыв»."),
                step(Scene.REVIEW_RATING, Cue.RATE_REVIEW, "Выберите оценку от 1 до 5. В этом примере нажмите на пятёрку."),
                step(Scene.REVIEW_PUBLISH, Cue.PUBLISH_REVIEW, "Можно добавить комментарий. Нажмите «Опубликовать», чтобы отзыв появился в каталоге конторы.")));
        lessons.add(lesson("Предложение о покупке",
                step(Scene.ORDER, Cue.PURCHASES, "Если нужного товара нет в продаже, откройте «Закупки» и предложите свою цену."),
                step(Scene.PURCHASE_BOARD, Cue.MAKE_REQUEST, "Нажмите «Создать заявку» и выберите, какой предмет хотите купить."),
                step(Scene.PURCHASE_ITEMS, Cue.PICK_ITEM, "Нажмите «Выбрать» у нужного предмета. Особый вариант можно взять кнопкой «Из руки»."),
                step(Scene.NEW_REQUEST, Cue.PUBLISH, "У разовой закупки есть цена за штуку и точное количество. Нажмите «Опубликовать».")));
        lessons.add(lesson("Постоянная закупка",
                step(Scene.NEW_REQUEST, Cue.STANDING, "Нажмите «Постоянная», если готовы покупать снова. Предложение действует до ручного закрытия."),
                step(Scene.STANDING_REQUEST, Cue.PUBLISH, "У постоянной закупки указывают цену за штуку. Нажмите «Опубликовать»."),
                step(Scene.PUBLISHED_REQUEST, Cue.MY_REQUESTS, "В разделе «Мои» видны ваши заявки и поставки. Нажмите, чтобы открыть его."),
                step(Scene.OWN_BOARD, Cue.VIEW_REQUEST, "Откройте свою заявку, чтобы увидеть предложенные партии."),
                step(Scene.OWN_REQUEST, Cue.RECEIVE, "Нажимайте «Получил» после передачи партии в игре. Разовая закупка закроется, когда вы получите всё.")));
        return List.copyOf(lessons);
    }

    private static List<OfficeLesson> sellerGuide(boolean director, String warehouseKey) {
        var lessons = new ArrayList<OfficeLesson>();
        if (director) {
            lessons.add(lesson("Управление конторой",
                    step(Scene.MANAGEMENT, Cue.ADMIN, "Откройте «Управление», чтобы настроить свою контору. Позже этот урок можно повторить через «?»."),
                    step(Scene.MANAGEMENT, Cue.WAREHOUSES, "В «Складах» можно создать склад и назначить того, кто ведёт инвентаризацию."),
                    step(Scene.WAREHOUSES, Cue.ACCESS, "В разделе «Доступ» можно выдать сотруднику ключ, сбросить или отозвать доступ.")));
            lessons.add(lesson("Публикация товаров",
                    step(Scene.ACCESS, Cue.ASSORTMENT, "Откройте «Ассортимент», чтобы увидеть карточки товаров своей конторы."),
                    step(Scene.MANAGEMENT, Cue.ADD_PRODUCT, "Нажмите «Добавить товар». На складе ту же задачу выполняет кнопка «В ассортимент»."),
                    step(Scene.PRODUCT_PICKER, Cue.PICK_ITEM, "Выберите предмет. Кнопка «Из руки» берёт точный вариант с его свойствами."),
                    step(Scene.EDIT_PRODUCT, Cue.SAVE_PRODUCT, "Проверьте цены и видимость товара. Нажмите «Сохранить», чтобы выставить карточку.")));
        }
        lessons.add(lesson("Регистрация контейнера",
                step(director ? Scene.MANAGEMENT : Scene.DIRECTORY, Cue.WAREHOUSE,
                        "Откройте «Склад», чтобы посмотреть контейнеры и остатки своей конторы."),
                step(Scene.WAREHOUSE, Cue.WAREHOUSE_MODE,
                        "Включите «Режим учёта». В мире наведитесь на контейнер и нажмите «" + warehouseKey + "» или «Учёт АТС» в сундуке."),
                step(Scene.REGISTER, Cue.CHOOSE_WAREHOUSE, "Укажите название контейнера и выберите склад, к которому он относится."),
                step(Scene.WAREHOUSE_PICKER, Cue.PICK_WAREHOUSE, "Нажмите «Выбрать» у нужного склада."),
                step(Scene.REGISTER, Cue.REGISTER, "Нажмите «Зарегистрировать», чтобы добавить контейнер в ведомость.")));
        lessons.add(lesson("Обновление склада",
                step(Scene.WAREHOUSE, Cue.CONTENTS, "Откройте «Содержимое», чтобы увидеть последний учёт контейнера."),
                step(Scene.STOCK, Cue.REFRESH, "Нажмите «Обновить», чтобы загрузить свежую ведомость. Чтобы записать новые остатки, владелец склада открывает контейнер в игре.")));
        lessons.add(lesson("Выдача заказа",
                step(Scene.WAREHOUSE, Cue.ORDERS, "Откройте «Заказы», чтобы увидеть заказы покупателей своей конторы."),
                step(Scene.INCOMING_ORDERS, Cue.VIEW_ORDER, "Откройте заказ. В карточке видны товары и места, где их собрать."),
                step(Scene.INCOMING_ORDER, Cue.ACCEPT_ORDER, "Нажмите «Принять заказ», чтобы начать сборку. Соберите товар по складским координатам."),
                step(Scene.PREPARED_ORDER, Cue.COMPLETE_ORDER, "Передайте товар в игре. После повторного учёта использованных контейнеров нажмите «Подтвердить выдачу».")));
        if (!director) {
            lessons.add(lesson("Отклик на закупку",
                    step(Scene.INCOMING_ORDERS, Cue.PURCHASES, "Откройте «Закупки», чтобы найти заявки игроков, которым можно продать товар."),
                    step(Scene.PURCHASE_BOARD, Cue.VIEW_REQUEST, "Откройте чужую заявку, чтобы узнать предмет, цену и оставшееся количество."),
                    step(Scene.SUPPLIER_REQUEST, Cue.REPLY, "«Откликнуться» открывает чат с /m и ником покупателя. В игре допишите сообщение и нажмите Enter."),
                    step(Scene.SUPPLIER_REQUEST, Cue.SUPPLY, "Нажмите «Предложить поставку», чтобы записать количество для покупателя."),
                    step(Scene.SUPPLY, Cue.RECORD_SUPPLY, "Проверьте количество и предложите партию. Покупатель подтвердит её после передачи в игре.")));
        }
        lessons.add(lesson("Статистика продаж",
                step(Scene.INCOMING_ORDERS, Cue.TRADE_STATISTICS, "Нажмите «Статистика», чтобы посмотреть оборот и выручку игроков."),
                step(Scene.TRADE_STATISTICS, Cue.REFRESH, "Здесь учитываются выданные заказы и полученные поставки. Нажмите «Обновить», чтобы загрузить последнюю ведомость.")));
        if (director) {
            lessons.add(lesson("Аналитика конторы",
                    step(Scene.MANAGEMENT, Cue.ANALYTICS, "Нажмите «Аналитика», чтобы увидеть продажи и посещения каталога своей конторы."),
                    step(Scene.ANALYTICS, Cue.REFRESH, "В сводке видны сделки, выручка и посещения за выбранный период. Наведите на день на графике, чтобы увидеть его итоги.")));
        }
        return List.copyOf(lessons);
    }

    private static OfficeLesson lesson(String title, Exercise... exercises) {
        return new OfficeLesson(title, List.of(exercises));
    }

    private static Exercise step(Scene scene, Cue cue, String description) {
        return new Exercise(scene, cue, description);
    }
}
