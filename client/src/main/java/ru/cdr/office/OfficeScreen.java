package ru.cdr.office;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ChatComponent.ChatMethod;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TooltipFlag;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static ru.cdr.office.OfficeLesson.Cue;
import static ru.cdr.office.OfficeLesson.Scene;

import static ru.cdr.office.OfficeColor.*;

final class OfficeScreen extends Screen {
    enum Page {
        LOGIN("Вход в контору"), CATALOG("Каталог"), CART("Корзина"), ORDERS("Заказы"), PURCHASES("Закупки"),
        WAREHOUSE("Склад"), ADMIN("Управление"), REGISTER("Регистрация контейнера"),
        REVIEWS("Отзывы о конторе"), REVIEW("Отзыв о сделке"), STATISTICS("Статистика сделок"),
        ORGANIZATIONS("Каталог"), CREATE_ORGANIZATION("Создание организации"), ANALYTICS("Аналитика конторы"),
        ROLE("Роль в АТС");

        final String label;

        Page(String label) {
            this.label = label;
        }
    }

    private enum Section {
        CONTAINERS, BALANCE, CONTAINER_STOCK, PRODUCTS, ACCOUNTS, WAREHOUSES, PICK_ITEM, EDIT_PRODUCT, EDIT_ACCOUNT,
        EDIT_WAREHOUSE, KEY, ORDER, PURCHASE, NEW_PURCHASE, SUPPLY, CLOSE_PURCHASE, CATALOG_FILTER, CATALOG_PRODUCT,
        REGISTER_WAREHOUSE, WAREHOUSE_OWNER, PRODUCT_CATEGORY
    }

    private enum AuthForm {
        LOGIN, REGISTER, LINK
    }

    private enum MaterialCategory {
        ALL("", "Все категории"), STONE("stone", "Каменные"), EARTH("earth", "Земляные"),
        LOOSE("loose", "Сыпучие"), WOOD("wood", "Древесина"), CRAFTED("crafted", "Обработанные"),
        NETHER("nether", "Нижний мир"), END("end", "Край"), SPECIAL("special", "Особые");

        final String key;
        final String label;

        MaterialCategory(String key, String label) {
            this.key = key;
            this.label = label;
        }

        static MaterialCategory from(String key) {
            for (var entry : values()) {
                if (entry != ALL && entry.key.equals(key)) {
                    return entry;
                }
            }
            return SPECIAL;
        }

    }

    private static final int BRASS = 0xffc19b61;
    private static final int WOOD = 0xff2a1c16;
    private static final int LIGHT = 0xffffe9c2;
    private static final Identifier LOGO = Identifier.fromNamespaceAndPath("cdr_office", "textures/gui/ats.png");
    private static final int LOGO_IMAGE_SIZE = 256;
    private static final int HEADER_LOGO_SIZE = 22;
    private static final int HEADER_GAP = 4;
    private static final int REFRESH_WIDTH = 72;
    private static final int THEME_WIDTH = 19;
    private static final int ROLE_BUTTON_WIDTH = 121;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
            .withZone(ZoneId.systemDefault());
    private static final int ROW_HEIGHT = 35;
    private static final long SYNC_INTERVAL = Duration.ofSeconds(4).toNanos();
    private static final long TAB_TRANSITION_NANOS = Duration.ofMillis(155).toNanos();
    private final OfficeClient office;
    private final Page page;
    private final Map<String, String> draft = new HashMap<>();
    private final List<Row> rows = new ArrayList<>();
    private final List<OfficeClient.Organization> companies = new ArrayList<>();
    private final List<Button> rowButtons = new ArrayList<>();
    private final List<Label> labels = new ArrayList<>();
    private final List<EditBox> fields = new ArrayList<>();
    private final long openedAt = System.nanoTime();
    private JsonObject data;
    private JsonObject detail;
    private JsonArray registrationSlots;
    private WarehouseCapture.Target target;
    private Section section;
    private AuthForm authForm = AuthForm.LOGIN;
    private boolean directorRegistration;
    private boolean standingPurchase;
    private boolean ownPurchases;
    private UUID purchaseRequest;
    private MaterialCategory category = MaterialCategory.ALL;
    private String status = "";
    private boolean error;
    private boolean busy;
    private boolean loaded;
    private boolean syncing;
    private boolean tabTransitionPending;
    private long tabTransitionStart;
    private boolean catalogVisitPending;
    private int analyticsDays = 7;
    private long nextSyncAt;
    private long requestGeneration;
    private String snapshotPath;
    private String snapshotTag;
    private OfficePractice practice;
    private Button practiceTarget;
    private List<SurvivalItems.Entry> survivalChoices;
    private ItemStack purchaseIcon = ItemStack.EMPTY;
    private String purchaseTooltip;
    private OfficeScreen catalogReturn;
    private OfficeScreen reviewReturn;
    private OfficeScreen roleReturn;
    private OfficeClient.Organization reviewCompany;
    private ReviewSource reviewSource;
    private int reviewRating;
    private CompanyGrid companyGrid;
    private Frame frame;
    private Panel panel;
    private int catalogScroll;
    private int x, y, w, h, left, right, top, bottom, listTop, listBottom, scroll, selectedWarehouse;

    OfficeScreen(OfficeClient office, Page page) {
        super(Component.literal(page.label + " · " + OfficeClient.BRAND));
        this.office = office;
        this.page = page;
        section = page == Page.ADMIN ? Section.PRODUCTS : Section.CONTAINERS;
    }

    static OfficeScreen registration(OfficeClient office, WarehouseCapture.Target target, String name, JsonArray slots) {
        var screen = new OfficeScreen(office, Page.REGISTER);
        screen.target = target;
        screen.registrationSlots = slots;
        screen.draft.put("container", name);
        return screen;
    }

    private OfficeScreen tutorialFor(OfficeScreen returnTo) {
        return new OfficePractice(returnTo, office).screen();
    }

    static OfficeScreen practiceScreen(OfficePractice practice, OfficeClient demo) {
        var exercise = practice.exercise();
        var scene = exercise.scene();
        Page page = switch (scene) {
            case DIRECTORY -> Page.ORGANIZATIONS;
            case CATALOG, PRODUCT -> Page.CATALOG;
            case CART -> Page.CART;
            case ORDERS, ORDER, ORDER_REVIEW, INCOMING_ORDERS, INCOMING_ORDER, PREPARED_ORDER -> Page.ORDERS;
            case TRADE_STATISTICS -> Page.STATISTICS;
            case ANALYTICS -> Page.ANALYTICS;
            case REVIEW_RATING, REVIEW_PUBLISH -> Page.REVIEW;
            case WAREHOUSE, STOCK -> Page.WAREHOUSE;
            case REGISTER, WAREHOUSE_PICKER -> Page.REGISTER;
            case MANAGEMENT, WAREHOUSES, ACCESS, PRODUCT_PICKER, EDIT_PRODUCT -> Page.ADMIN;
            default -> Page.PURCHASES;
        };
        var screen = new OfficeScreen(demo, page);
        screen.practice = practice;
        screen.preparePractice(scene, exercise.cue());
        return screen;
    }

    private void preparePractice(Scene scene, Cue cue) {
        switch (scene) {
            case DIRECTORY -> data = OfficePractice.ORGANIZATIONS;
            case CATALOG -> {
                data = OfficePractice.PRODUCTS;
                if (cue == Cue.CART) {
                    office.changeCart(OfficePractice.PRODUCT, 8);
                }
            }
            case PRODUCT -> {
                data = OfficePractice.PRODUCTS;
                detail = OfficePractice.PRODUCT;
                section = Section.CATALOG_PRODUCT;
                draft.put("catalogQuantity", "8");
            }
            case ORDERS, ORDER, ORDER_REVIEW -> {
                data = OfficePractice.ORDERS;
                if (scene != Scene.ORDERS) {
                    detail = OfficePractice.ORDER;
                    section = Section.ORDER;
                }
                if (scene == Scene.ORDER_REVIEW) {
                    detail = detail.deepCopy();
                    detail.addProperty("status", "completed");
                    detail.addProperty("can_review", true);
                }
            }
            case INCOMING_ORDERS -> data = OfficePractice.INCOMING_ORDERS;
            case INCOMING_ORDER, PREPARED_ORDER -> {
                detail = OfficePractice.INCOMING_ORDER.deepCopy();
                if (scene == Scene.PREPARED_ORDER) {
                    detail.addProperty("status", "processing");
                }
                section = Section.ORDER;
            }
            case TRADE_STATISTICS -> data = OfficePractice.TRADE_STATISTICS;
            case ANALYTICS -> data = OfficePractice.ANALYTICS;
            case REVIEW_RATING, REVIEW_PUBLISH -> {
                reviewSource = new ReviewSource("order", 12, OfficePractice.COMPANY.name());
                reviewRating = scene == Scene.REVIEW_PUBLISH ? 5 : 0;
            }
            case PURCHASE_BOARD -> data = OfficePractice.REQUESTS;
            case PURCHASE_ITEMS, PRODUCT_PICKER -> {
                section = Section.PICK_ITEM;
                survivalChoices = List.of(new SurvivalItems.Entry(Identifier.withDefaultNamespace("bricks"),
                        item("minecraft:bricks"), false));
            }
            case NEW_REQUEST, STANDING_REQUEST -> {
                detail = OfficePractice.PRODUCT;
                section = Section.NEW_PURCHASE;
                standingPurchase = scene == Scene.STANDING_REQUEST;
                draft.put("purchasePrice", "2");
                draft.put("purchaseQuantity", "64");
            }
            case PUBLISHED_REQUEST, OWN_BOARD -> {
                data = OfficePractice.OWN_BOARD;
                ownPurchases = scene == Scene.OWN_BOARD;
            }
            case OWN_REQUEST, SUPPLIER_REQUEST, SUPPLY -> {
                detail = scene == Scene.OWN_REQUEST ? OfficePractice.OWN_REQUEST : OfficePractice.SUPPLIER_REQUEST;
                section = scene == Scene.SUPPLY ? Section.SUPPLY : Section.PURCHASE;
                draft.put("supplyQuantity", "8");
            }
            case WAREHOUSE, REGISTER, WAREHOUSE_PICKER, STOCK, WAREHOUSES, ACCESS -> {
                data = OfficePractice.WAREHOUSE;
                if (scene == Scene.REGISTER || scene == Scene.WAREHOUSE_PICKER) {
                    target = new WarehouseCapture.Target("demo", "minecraft:overworld", new BlockPos(24, 64, 18), "chest");
                    if (scene == Scene.WAREHOUSE_PICKER) {
                        section = Section.REGISTER_WAREHOUSE;
                    }
                } else if (scene == Scene.STOCK) {
                    detail = OfficePractice.CHEST;
                    section = Section.CONTAINER_STOCK;
                } else if (scene == Scene.WAREHOUSES) {
                    section = Section.WAREHOUSES;
                } else if (scene == Scene.ACCESS) {
                    section = Section.ACCOUNTS;
                }
            }
            case MANAGEMENT -> data = OfficePractice.PRODUCTS;
            case EDIT_PRODUCT -> {
                section = Section.EDIT_PRODUCT;
                detail = OfficePractice.PRODUCT;
                draft.put("name", "Кирпичи");
                draft.put("item", "minecraft:bricks");
                draft.put("price", "2");
                draft.put("stack_price", "96");
                draft.put("category", "crafted");
            }
            case CART -> { }
        }
    }

    @Override
    protected void init() {
        layout();
        if (practice == null && !loaded) {
            loaded = true;
            reload();
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (practice == null && !busy && !syncing && snapshotTag != null && System.nanoTime() >= nextSyncAt && syncVisibleSection()) {
            refresh(reloadPath(), true);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        if (practice != null) {
            minecraft.gui.setScreen(practice.returnTo());
        } else if (roleReturn != null && !busy) {
            minecraft.gui.setScreen(roleReturn);
        } else {
            super.onClose();
        }
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {}

    private void layout() {
        clearFocus();
        clearWidgets();
        rowButtons.clear();
        labels.clear();
        fields.clear();
        rows.clear();
        companies.clear();
        companyGrid = null;
        panel = null;
        practiceTarget = null;
        purchaseIcon = ItemStack.EMPTY;
        purchaseTooltip = null;
        listTop = 0;
        listBottom = 0;
        boolean navigation = hasOfficeNavigation();
        frame = Frame.fit(width, height, navigation);
        x = frame.x();
        y = frame.y();
        w = frame.width();
        h = frame.height();
        left = frame.left();
        right = frame.right();
        top = frame.top();
        bottom = frame.bottom();
        if (practice == null) {
            addRenderableWidget(new ThemeButton(themeButtonX(), y + 7, office.darkTheme(), this::toggleTheme));
        }
        if (hasRoleControl()) {
            button(right - ROLE_BUTTON_WIDTH, bottom + 4, ROLE_BUTTON_WIDTH, "Роль · " + roleLabel(office.session().role()), true,
                    "Переключиться между покупателем и директором", this::openRoleChooser).active = !busy;
        }
        if (navigation) {
            var help = new HelpButton(font, helpButtonX(), y + 7, OfficeLesson.audience(office.session()),
                    () -> minecraft.gui.setScreen(tutorialFor(this)));
            help.active = !busy;
            addRenderableWidget(help);
            addRenderableWidget(new LogoutButton(font, right - 42, y + 7, this::logout));
            if (syncVisibleSection()) {
                var refresh = guided(new RefreshButton(font, refreshButtonX(), y + 7,
                        controlAction(Cue.REFRESH, this::reload)), Cue.REFRESH);
                refresh.active = !busy;
                addRenderableWidget(refresh);
            }
            navigation();
        }
        switch (page) {
            case LOGIN -> login();
            case CATALOG -> catalog();
            case CART -> cart();
            case ORDERS -> orders();
            case STATISTICS -> statistics();
            case PURCHASES -> purchases();
            case WAREHOUSE -> warehouse();
            case ADMIN -> admin();
            case ANALYTICS -> analytics();
            case REGISTER -> register();
            case ORGANIZATIONS -> organizations();
            case REVIEWS -> companyReviews();
            case REVIEW -> reviewForm();
            case CREATE_ORGANIZATION -> createOrganization();
            case ROLE -> roles();
        }
        refreshRowButtons();
        if (practice != null) {
            practiceControls();
        }
    }

    private boolean hasOfficeNavigation() {
        return office.session() != null && page != Page.LOGIN && page != Page.REGISTER && page != Page.REVIEW
                && page != Page.CREATE_ORGANIZATION && page != Page.ROLE;
    }

    private boolean hasRoleControl() {
        return practice == null && page != Page.LOGIN && page != Page.ROLE && office.session() != null
                && !office.session().role().equals("warehouse");
    }

    private int themeButtonX() {
        if (!hasOfficeNavigation()) {
            return right - THEME_WIDTH;
        }
        return (syncVisibleSection() ? refreshButtonX() : helpButtonX()) - HEADER_GAP - THEME_WIDTH;
    }

    private int refreshButtonX() {
        return helpButtonX() - HEADER_GAP - REFRESH_WIDTH;
    }

    private int helpButtonX() {
        return right - 66;
    }

    private void toggleTheme() {
        if (!office.toggleTheme()) {
            feedback("Не удалось сохранить тему.", true);
        }
        layout();
    }

    private int color(OfficeColor color) {
        return color.forTheme(office.darkTheme());
    }

    private void logout() {
        office.logout();
        OfficeClient.show(minecraft, Page.LOGIN);
    }

    private void practiceControls() {
        for (var child : children()) {
            if (child instanceof AbstractWidget widget) {
                widget.active = widget == practiceTarget;
                widget.setTooltip(null);
            }
        }
        if (practiceTarget == null) {
            practiceTarget = addRenderableWidget(new LedgerButton(font, left, bottom - 21, 86,
                    "Продолжить", true, this::advancePractice));
        }
        addRenderableWidget(new LedgerButton(font, right - 91, y + h - 23, 91,
                "Выйти из урока", false, this::onClose));
    }

    private void advancePractice() {
        switch (practice.exercise().cue()) {
            case CHECKOUT -> office.changeCart(OfficePractice.PRODUCT, 0);
            case WAREHOUSE_MODE -> office.toggleWarehouse();
            default -> { }
        }
        if (practice.advance()) {
            minecraft.gui.setScreen(practice.screen());
        } else {
            OfficeClient.notice(minecraft, "Обучение завершено.");
            onClose();
        }
    }

    private boolean isPracticeCue(Cue cue) {
        return practice != null && practice.exercise().cue() == cue && practiceTarget == null;
    }

    private Runnable controlAction(Cue cue, Runnable normal) {
        if (practice == null) {
            return normal;
        }
        return isPracticeCue(cue) ? this::advancePractice : () -> {};
    }

    private <T extends Button> T guided(T widget, Cue cue) {
        if (isPracticeCue(cue)) {
            practiceTarget = widget;
        }
        return widget;
    }

    private void navigation() {
        var session = office.session();
        if (session == null) {
            return;
        }
        List<Page> pages = session.owner() ? new ArrayList<>(List.of(Page.ORDERS))
                : new ArrayList<>(List.of(Page.ORGANIZATIONS, Page.CART, Page.ORDERS, Page.PURCHASES));
        if (session.employee()) {
            pages.add(Page.WAREHOUSE);
        }
        if (session.owner()) {
            pages.add(Page.ADMIN);
        }
        boolean rail = frame.rail() > 0;
        int tab = rail ? frame.rail() - 16 : (right - left - 3 * (pages.size() - 1)) / pages.size();
        int i = 0;
        for (var destination : pages) {
            String label = destination.label;
            if (destination == Page.CART && !office.cart().lines.isEmpty() && tab >= 74) {
                label += " · " + office.cart().lines.size();
            }
            boolean current = destination == page || (destination == Page.ORDERS && page == Page.STATISTICS)
                    || (destination == Page.ADMIN && page == Page.ANALYTICS)
                    || (destination == Page.ORGANIZATIONS && (page == Page.CATALOG || page == Page.REVIEWS));
            int tx = rail ? x + 9 : left + i * (tab + 3);
            int ty = rail ? y + 46 + i * 27 : y + 35;
            Cue cue = switch (destination) {
                case ORGANIZATIONS -> Cue.CATALOG;
                case CART -> Cue.CART;
                case ORDERS -> Cue.ORDERS;
                case PURCHASES -> Cue.PURCHASES;
                case WAREHOUSE -> Cue.WAREHOUSE;
                case ADMIN -> Cue.ADMIN;
                default -> null;
            };
            Runnable navigate = controlAction(cue, () -> {
                if (destination == Page.ORGANIZATIONS && page == Page.CATALOG && catalogReturn != null) {
                    showTab(catalogReturn);
                } else if (destination != page) {
                    showTab(new OfficeScreen(office, destination));
                }
            });
            addRenderableWidget(guided(new NavigationButton(font, tx, ty, tab, rail, label, navigationIcon(destination),
                    current, navigate), cue));
            i++;
        }
    }

    private void showTab(OfficeScreen next) {
        next.beginTabTransition();
        minecraft.gui.setScreen(next);
    }

    private void beginTabTransition() {
        tabTransitionPending = data == null && reloadPath() != null;
        tabTransitionStart = tabTransitionPending ? 0 : System.nanoTime();
    }

    private static Item navigationIcon(Page destination) {
        return switch (destination) {
            case ORGANIZATIONS -> Items.COMPASS;
            case CART -> Items.CHEST_MINECART;
            case ORDERS -> Items.WRITABLE_BOOK;
            case PURCHASES -> Items.EMERALD;
            case WAREHOUSE -> Items.BARREL;
            case ADMIN -> Items.LECTERN;
            default -> Items.PAPER;
        };
    }

    private void login() {
        int formWidth = Math.min(346, right - left - 18);
        int formX = x + (w - formWidth) / 2;
        int panelY = top + Math.max(0, (bottom - top - 159) / 2);
        panel = new Panel(formX - 9, panelY - 5, formX + formWidth + 9, Math.min(bottom, panelY + 155));
        int base = panelY + 26;
        int half = (formWidth - 8) / 2;
        int second = formX + half + 8;
        int tab = (formWidth - 8) / 3;
        button(formX, panelY, tab, "Вход", authForm == AuthForm.LOGIN, null,
                () -> selectAuth(AuthForm.LOGIN)).active = !busy;
        button(formX + tab + 4, panelY, tab, "Регистрация", authForm == AuthForm.REGISTER, null,
                () -> selectAuth(AuthForm.REGISTER)).active = !busy;
        button(formX + 2 * (tab + 4), panelY, tab, "Есть ключ", authForm == AuthForm.LINK,
                "Привязать доступ по выданному ключу", () -> selectAuth(AuthForm.LINK)).active = !busy;
        label(formX, base, "Ник Minecraft", INK);
        field("nickname", playerNickname(), formX, base + 11, half, 16, false, null).setEditable(false);
        label(second, base, authForm == AuthForm.LOGIN ? "Пароль" : "Придумайте пароль", INK);
        field("password", "", second, base + 11, formWidth - half - 8, 128, true, null).setEditable(!busy);
        label(formX, base + 34, "Адрес службы HTTPS", INK);
        field("address", office.address(), formX, base + 45, formWidth, 240, false, null).setEditable(!busy);
        if (authForm == AuthForm.LINK) {
            label(formX, base + 68, "Ключ, выданный владельцем", INK);
            field("token", "", formX, base + 79, formWidth, 43, true, null).setEditable(!busy);
        } else if (authForm == AuthForm.REGISTER) {
            label(formX, base + 68, "Кем вы хотите стать?", INK);
            button(formX, base + 79, half, "Покупатель", !directorRegistration, "Оформлять заказы и закупки",
                    () -> selectRegistrationRole(false)).active = !busy;
            button(second, base + 79, formWidth - half - 8, "Директор", directorRegistration,
                    "Открыть свою торговую контору", () -> selectRegistrationRole(true)).active = !busy;
        }
        String submit = switch (authForm) {
            case LOGIN -> "Войти";
            case REGISTER -> "Зарегистрироваться";
            case LINK -> "Привязать и войти";
        };
        int submitY = authForm == AuthForm.LOGIN ? base + 79 : base + 104;
        int submitWidth = Math.min(150, formWidth);
        button(formX + formWidth - submitWidth, submitY, submitWidth, submit, true, null, this::signIn).active = !busy;
    }

    private void selectRegistrationRole(boolean director) {
        if (directorRegistration != director) {
            directorRegistration = director;
            layout();
        }
    }

    private String playerNickname() {
        return minecraft.player == null ? "" : minecraft.player.getGameProfile().name();
    }

    private void selectAuth(AuthForm form) {
        if (authForm != form && !busy) {
            authForm = form;
            clearAuthInputs();
            feedback("", false);
            layout();
        }
    }

    private void clearAuthInputs() {
        draft.remove("password");
        draft.remove("token");
    }

    private void signIn() {
        if (busy) {
            return;
        }
        String endpoint = value("address", office.address());
        try {
            String key = authForm == AuthForm.LINK ? value("token", "").strip() : null;
            var task = office.login(endpoint, playerNickname(), value("password", ""), authForm != AuthForm.LOGIN, key,
                    directorRegistration);
            busy = true;
            feedback(authForm == AuthForm.LOGIN ? "Вход в контору…" : "Регистрация в конторе…", false);
            layout();
            OfficeClient.onClient(minecraft, task, (session, failure) -> {
                if (!visible()) {
                    return;
                }
                busy = false;
                if (failure != null) {
                    String message = OfficeApi.cause(failure) instanceof OfficeApi.Failure response && response.status == 404
                            ? "Обновите службу АТС для входа по паролю." : OfficeApi.message(failure);
                    feedback(message, true);
                    layout();
                } else {
                    clearAuthInputs();
                    office.signedIn(session, endpoint);
                    minecraft.gui.setScreen(landingAfterSignIn());
                }
            });
        } catch (OfficeApi.Failure failure) {
            feedback(failure.getMessage(), true);
        }
    }

    static Page homePage(OfficeClient.Session session) {
        if (session == null) {
            return Page.LOGIN;
        }
        if (session.needsOrganization()) {
            return Page.CREATE_ORGANIZATION;
        }
        return session.owner() ? Page.ADMIN : Page.ORGANIZATIONS;
    }

    private OfficeScreen landingAfterSignIn() {
        Page page = homePage(office.session());
        var home = new OfficeScreen(office, page);
        return page != Page.CREATE_ORGANIZATION && office.startPracticeOnLogin() ? tutorialFor(home) : home;
    }

    private void createOrganization() {
        int formWidth = Math.min(346, right - left - 18);
        int formX = x + (w - formWidth) / 2;
        int base = top + Math.max(12, (bottom - top - 108) / 2);
        panel = new Panel(formX - 9, base - 10, formX + formWidth + 9, base + 93);
        label(formX, base, "Выберите название своей организации", INK);
        label(formX, base + 16, "Покупатели увидят его при выборе каталога.", MUTED);
        field("organizationName", "", formX, base + 36, formWidth, 64, false, null)
                .setHint(hint("Название организации"));
        button(formX, base + 66, 75, "Выйти", false, null, this::logout).active = !busy;
        button(formX + formWidth - 143, base + 66, 143, "Создать организацию", true, null, () -> {
            var payload = new JsonObject();
            payload.addProperty("name", value("organizationName", ""));
            send("organizations", payload, response -> {
                office.createdOrganization(OfficeClient.Organization.from(response));
                if (visible()) {
                    minecraft.gui.setScreen(landingAfterSignIn());
                } else {
                    OfficeClient.notice(minecraft, "Организация создана.");
                }
            });
        }).active = !busy;
    }

    private void organizations() {
        label(left, top + 3, "Конторы", INK);
        var session = office.session();
        if (session != null && !session.role().equals("warehouse")) {
            String caption = session.owner() ? "Стать покупателем" : "Стать директором";
            int buttonWidth = Math.min(135, (right - left) / 2);
            button(right - buttonWidth, top - 2, buttonWidth, caption, true,
                    "Переключить роль в этой учётной записи", this::openRoleChooser).active = !busy;
        }
        field("companySearch", "", left, top + 19, right - left, 80, false, search -> {
            scroll = 0;
            fillOrganizations(search);
            refreshRowButtons();
        }).setHint(hint("Поиск конторы или владельца"));
        listTop = top + 47;
        listBottom = bottom;
        companyGrid = CompanyGrid.fit(left, listTop, right, listBottom);
        fillOrganizations(value("companySearch", ""));
    }

    private void fillOrganizations(String search) {
        companies.clear();
        String filter = normalizedSearch(search.strip());
        for (var entry : array(data, "organizations")) {
            var company = OfficeClient.Organization.from(entry.getAsJsonObject());
            if (normalizedSearch(company.name()).contains(filter) || normalizedSearch(company.owner()).contains(filter)) {
                companies.add(company);
            }
        }
    }

    private void openCatalog(OfficeClient.Organization company) {
        office.selectOrganization(company);
        var catalog = new OfficeScreen(office, Page.CATALOG);
        catalog.catalogReturn = this;
        catalog.catalogVisitPending = true;
        showTab(catalog);
    }

    private void openRoleChooser() {
        var chooser = new OfficeScreen(office, Page.ROLE);
        chooser.roleReturn = this;
        minecraft.gui.setScreen(chooser);
    }

    private void roles() {
        int width = Math.min(350, right - left - 12);
        int start = left + (right - left - width) / 2;
        int base = top + Math.max(0, (bottom - top - 109) / 2);
        panel = new Panel(start - 6, base - 5, start + width + 6, base + 105);
        var session = office.session();
        label(start, base + 6, "Текущая роль · " + roleLabel(session.role()), INK);
        label(start, base + 23, "Роль сохраняется после выхода.", MUTED);
        int half = (width - 7) / 2;
        button(start, base + 45, half, session.owner() ? "Стать покупателем" : "Покупатель", session.owner(),
                "Покупки, заказы и заявки на закупку", () -> switchRole("customer")).active = !busy && session.owner();
        button(start + half + 7, base + 45, width - half - 7, session.owner() ? "Директор" : "Стать директором", !session.owner(),
                "Склад, ассортимент и управление своей конторой", () -> switchRole("owner")).active = !busy && !session.owner();
        button(start, base + 78, 64, "Назад", false, null, this::onClose).active = !busy;
    }

    private void switchRole(String role) {
        var payload = new JsonObject();
        payload.addProperty("role", role);
        send("account/role", payload, response -> {
            office.changedRole(response);
            if (visible()) {
                minecraft.gui.setScreen(new RoleWelcome(office.session().owner(), office.darkTheme(), this::landingAfterSignIn));
            } else {
                OfficeClient.notice(minecraft, "Вы вошли как " + roleLabel(office.session().role()).toLowerCase(Locale.ROOT) + ".");
            }
        });
    }

    private void catalog() {
        boolean products = section == Section.CONTAINERS;
        button(left, top, 77, products ? "‹ Конторы" : "‹ Товары", false, null, this::catalogBack);
        var company = office.catalogOrganization();
        if (company != null) {
            if (products) {
                int reviewWidth = Math.min(104, (right - left) / 3);
                button(right - reviewWidth, top, reviewWidth, company.reviewCount() == 0 ? "Отзывы" : company.ratingLabel() + " · Отзывы",
                        false, "Оценки покупателей", () -> openReviews(company)).active = !busy;
                label(left + 86, top + 5, trim(company.name(), right - reviewWidth - left - 93), INK);
            } else {
                label(left + 86, top + 5, company.name(), INK);
            }
        }
        if (section == Section.CATALOG_FILTER) {
            catalogCategories();
            return;
        }
        if (section == Section.CATALOG_PRODUCT) {
            catalogProduct();
            return;
        }
        int filterWidth = Math.min(115, (right - left) / 2);
        field("search", "", left, top + 24, right - left - filterWidth - 7, 80, false, search -> {
            scroll = 0;
            fillCatalog(search);
            refreshRowButtons();
        }).setHint(hint("Найти товар"));
        button(right - filterWidth, top + 24, filterWidth, category.label + "  ▾", false, "Выбрать категорию", () -> {
            catalogScroll = scroll;
            switchSection(Section.CATALOG_FILTER);
        }).active = !busy;
        list(top + 50, bottom);
        fillCatalog(value("search", ""));
    }

    private void openReviews(OfficeClient.Organization company) {
        var reviews = new OfficeScreen(office, Page.REVIEWS);
        reviews.reviewCompany = company;
        reviews.catalogReturn = this;
        minecraft.gui.setScreen(reviews);
    }

    private void companyReviews() {
        button(left, top, 77, "‹ Товары", false, null, this::catalogBack);
        var company = data != null && data.get("organization") instanceof JsonObject organization
                ? OfficeClient.Organization.from(organization) : reviewCompany;
        label(left + 87, top + 5, company.name(), INK);
        label(left, top + 27, company.reviewCount() == 0 ? "Пока без оценок"
                : company.ratingLabel() + " из 5 · Отзывов " + company.reviewCount(), MUTED);
        list(top + 43, bottom);
        for (var entry : array(data, "reviews")) {
            var review = entry.getAsJsonObject();
            String comment = string(review, "comment");
            rows.add(new Row(string(review, "author"), comment.isEmpty() ? "Оценка без комментария" : comment,
                    ItemStack.EMPTY, date(string(review, "created")) + (comment.isEmpty() ? "" : "\n" + comment),
                    null, null, new Badge("★ " + number(review, "rating") + " из 5", Tone.WAITING)));
        }
    }

    private void openReview(ReviewSource source) {
        var review = new OfficeScreen(office, Page.REVIEW);
        review.reviewSource = source;
        review.reviewReturn = this;
        minecraft.gui.setScreen(review);
    }

    private void reviewForm() {
        int width = Math.min(420, right - left - 16);
        int start = left + (right - left - width) / 2;
        int base = top + Math.max(0, (bottom - top - 130) / 2);
        panel = new Panel(start - 8, base - 4, start + width + 8, base + 126);
        button(start, base, 72, "‹ Сделка", false, null, this::backFromReview).active = !busy;
        label(start + 81, base + 5, trim(reviewSource.company(), width - 81), INK);
        label(start, base + 27, "Оценка от 1 до 5", INK);
        int buttonWidth = (width - 16) / 5;
        for (int i = 1; i <= 5; i++) {
            int rating = i;
            button(start + (i - 1) * (buttonWidth + 4), base + 38, buttonWidth, i + " ★", reviewRating == i,
                    "Оценить на " + i + " из 5", () -> {
                        reviewRating = rating;
                        layout();
                    }, i == 5 ? Cue.RATE_REVIEW : null).active = !busy;
        }
        label(start, base + 64, "Комментарий к сделке", INK);
        field("reviewComment", "", start, base + 75, width, 240, false, null)
                .setHint(hint("По желанию"));
        button(start + width - 116, base + 101, 116, "Опубликовать", true, null, this::publishReview, Cue.PUBLISH_REVIEW)
                .active = !busy && reviewRating > 0;
    }

    private void publishReview() {
        if (busy || reviewRating == 0) {
            return;
        }
        var payload = new JsonObject();
        payload.addProperty("source", reviewSource.kind());
        payload.addProperty("id", reviewSource.id());
        payload.addProperty("rating", reviewRating);
        payload.addProperty("comment", value("reviewComment", ""));
        send("reviews", payload, response -> {
            OfficeClient.notice(minecraft, "Отзыв опубликован.");
            backFromReview();
            reviewReturn.reload();
        });
    }

    private void backFromReview() {
        minecraft.gui.setScreen(reviewReturn);
    }

    private void catalogBack() {
        if (section != Section.CONTAINERS) {
            returnToProducts();
        } else if (catalogReturn != null) {
            minecraft.gui.setScreen(catalogReturn);
        } else {
            OfficeClient.show(minecraft, Page.ORGANIZATIONS);
        }
    }

    private void catalogCategories() {
        label(left, top + 30, "Категория товаров", INK);
        var categories = java.util.EnumSet.of(MaterialCategory.ALL);
        for (var entry : array(data, "products")) {
            categories.add(MaterialCategory.from(string(entry.getAsJsonObject(), "category")));
        }
        categoryChoices(categories, category, group -> {
            if (category != group) {
                catalogScroll = 0;
            }
            category = group;
            returnToProducts();
        });
    }

    private void categoryChoices(Iterable<MaterialCategory> categories, MaterialCategory selected,
                                 Consumer<MaterialCategory> choose) {
        int columns = right - left >= 240 ? 3 : 2;
        int width = Math.min(144, (right - left - 8 * (columns - 1)) / columns);
        int index = 0;
        for (var group : categories) {
            int bx = left + index % columns * (width + 8);
            int by = top + 46 + index / columns * 22;
            button(bx, by, width, group.label, group == selected, group.label, () -> choose.accept(group));
            index++;
        }
    }

    private void returnToProducts() {
        section = Section.CONTAINERS;
        detail = null;
        scroll = catalogScroll;
        layout();
    }

    private void fillCatalog(String search) {
        rows.clear();
        for (var entry : array(data, "products")) {
            var product = entry.getAsJsonObject();
            String name = string(product, "name");
            String item = string(product, "item");
            var group = MaterialCategory.from(string(product, "category"));
            if ((category != MaterialCategory.ALL && group != category) || !matchesProduct(product, search)) {
                continue;
            }
            int amount = office.amount(number(product, "id"));
            int available = number(product, "available");
            var rates = CatalogPrice.from(product);
            String summary = (available == 0 ? "Нет в наличии" : "В наличии " + available + " шт.") + " · " + rates.display();
            if (amount > 0) {
                summary += " · В корзине " + amount;
            }
            var icon = item(product);
            String description = string(product, "description");
            String tooltip = (description.isEmpty() ? "" : description + "\n") + group.label + " · " + item
                    + "\n" + rates.display() + "\nСтак " + rates.stackSize() + " шт. · Шалкер " + rates.shulkerSize() + " шт."
                    + itemDetails(icon);
            var packs = rates.availablePacks(availableToAdd(product));
            Action add = packs.isEmpty() ? null : new Action("В корзину", "Выбрать количество", () -> {
                catalogScroll = scroll;
                draft.put("catalogQuantity", Integer.toString(packs.getFirst().quantity()));
                openDetail(Section.CATALOG_PRODUCT, product);
            }, Cue.ADD_ITEM);
            rows.add(new Row(name, summary, icon, tooltip, add, null));
        }
    }

    private int availableToAdd(JsonObject product) {
        int amount = office.amount(number(product, "id"));
        return amount == 0 && office.cart().lines.size() >= 64 ? 0
                : Math.max(0, Math.min(100_000, number(product, "available")) - amount);
    }

    private void catalogProduct() {
        var product = detail;
        var rates = CatalogPrice.from(product);
        var packs = rates.availablePacks(availableToAdd(product));
        int inCart = office.amount(number(product, "id"));
        purchaseIcon = item(product);
        purchaseTooltip = string(product, "item") + itemDetails(purchaseIcon);
        label(left + 23, top + 24, string(product, "name"), INK);
        label(left + 23, top + 37, rates.display(), MUTED);
        int remaining = availableToAdd(product);
        label(left, top + 54, "Количество · доступно " + remaining + " шт.", INK);
        int summaryY = top + 87;
        int summaryIndex = labels.size();
        label(left, summaryY, "", MUTED);
        var add = button(right - 99, bottom - 21, 99, "Добавить", true, null, this::addCatalogQuantity, Cue.ADD_QUANTITY);
        Consumer<String> preview = input -> {
            int quantity = selectedQuantity(input);
            long total = quantity <= remaining ? rates.total(inCart + quantity) : -1;
            add.active = !busy && quantity > 0 && quantity <= remaining && rates.total(quantity) >= 0 && total >= 0;
            String summary = add.active ? "В корзине будет " + (inCart + quantity) + " шт. на " + price(total)
                    : packs.isEmpty() ? "Сейчас партия недоступна" : "Укажите доступное количество";
            labels.set(summaryIndex, new Label(left, summaryY, summary, MUTED));
        };
        var quantity = field("catalogQuantity", "", left, top + 64, 62, 6, false, preview);
        preview.accept(quantity.getValue());
        if (packs.size() > 1) {
            int bx = left + 69;
            int width = Math.min(65, (right - bx - 4 * (packs.size() - 1)) / packs.size());
            for (var pack : packs) {
                button(bx, top + 64, width, pack.label(), false, pack.quantity() + " шт.",
                        () -> quantity.setValue(Integer.toString(pack.quantity())));
                bx += width + 4;
            }
        }
    }

    private void addCatalogQuantity() {
        int quantity = selectedQuantity(value("catalogQuantity", ""));
        int id = number(detail, "id");
        int combined = office.amount(id) + quantity;
        var rates = CatalogPrice.from(detail);
        if (!busy && quantity > 0 && quantity <= availableToAdd(detail) && rates.total(quantity) >= 0 && rates.total(combined) >= 0) {
            office.changeCart(detail, combined);
            feedback("В корзине · " + string(detail, "name") + " × " + office.amount(id), false);
            returnToProducts();
        }
    }

    private static int selectedQuantity(String input) {
        try {
            return Math.max(0, Integer.parseInt(input.strip()));
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    private static String normalizedSearch(String value) {
        return value.toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    private static boolean matchesProduct(JsonObject product, String search) {
        String filter = normalizedSearch(search.strip());
        return normalizedSearch(string(product, "name")).contains(filter)
                || string(product, "item").contains(filter);
    }

    private void cart() {
        var company = office.catalogOrganization();
        if (company != null) {
            label(left, top + 6, company.name(), INK);
            if (!office.cart().lines.isEmpty()) {
                button(right - 102, top, 102, "К товарам", false, "Продолжить покупки в этой конторе",
                        () -> OfficeClient.show(minecraft, Page.CATALOG));
            }
        }
        list(top + (company == null ? 0 : 20), bottom - 25);
        if (office.cart().lines.isEmpty()) {
            button(right - 102, bottom - 23, 102, "В каталог", true, null,
                    () -> OfficeClient.show(minecraft, Page.ORGANIZATIONS));
            return;
        }
        long total = 0;
        boolean rowPriceUnavailable = false;
        for (var line : office.cart().lines.values()) {
            var product = line.product();
            int quantity = line.quantity();
            var rates = CatalogPrice.from(product);
            int step = rates.increment();
            long subtotal = rates.total(quantity);
            boolean valid = subtotal >= 0;
            if (!valid) {
                rowPriceUnavailable = true;
            }
            total += Math.max(0, subtotal);
            rows.add(new Row(string(product, "name"), quantity + " шт. · " + (valid ? price(subtotal) : "Недоступно"),
                    item(string(product, "item")), rates.display(),
                    new Action("+", "Добавить " + step + " шт.", busy || !valid ? null : () -> changeQuantity(product, quantity + step)),
                    new Action("−", "Убрать " + step + " шт.", busy ? null : () -> changeQuantity(product, valid ? quantity - step : 0))));
        }
        label(left, bottom - 16, "Итого · " + price(total), INK);
        button(right - 134, bottom - 23, 134, "Оформить заказ", true, "Зарезервировать позиции",
                this::checkout, Cue.CHECKOUT).active = !office.cart().lines.isEmpty() && !busy && !rowPriceUnavailable;
    }

    private void changeQuantity(JsonObject product, int amount) {
        if (amount > Math.min(100_000, number(product, "available"))) {
            feedback("Достигнут доступный остаток.", true);
            return;
        }
        office.changeCart(product, amount);
        layout();
    }

    private void checkout() {
        var cart = office.cart();
        var request = cart.requestId;
        var payload = new JsonObject();
        var lines = new JsonArray();
        payload.addProperty("request", request.toString());
        payload.addProperty("organization", office.catalogOrganizationId());
        for (var line : cart.lines.values()) {
            var entry = new JsonObject();
            entry.addProperty("product", number(line.product(), "id"));
            entry.addProperty("quantity", line.quantity());
            lines.add(entry);
        }
        payload.add("lines", lines);
        send("orders", payload, response -> {
            cart.placed(request);
            OfficeClient.notice(minecraft, "Заказ №" + number(response, "id") + " оформлен.");
            if (visible()) {
                OfficeClient.show(minecraft, Page.ORDERS);
            }
        });
    }

    private void orders() {
        if (section == Section.ORDER && detail != null) {
            orderDetail();
            return;
        }
        button(right - 93, top, 93, "Статистика", false, "Сделки и выручка игроков",
                () -> OfficeClient.show(minecraft, Page.STATISTICS), Cue.TRADE_STATISTICS);
        list(top + 24, bottom);
        for (var entry : array(data, "orders")) {
            var order = entry.getAsJsonObject();
            int id = number(order, "id");
            String state = string(order, "status");
            String party = flag(order, "mine") ? string(order, "organization_name") : string(order, "buyer");
            rows.add(new Row("Заказ №" + id, party + " · " + price(numberLong(order, "total")),
                    new ItemStack(Items.WRITABLE_BOOK), date(string(order, "created")),
                    new Action("Открыть", null, () -> openDetail(Section.ORDER, order), Cue.VIEW_ORDER), null,
                    new Badge(orderStatus(state), statusTone(state))));
        }
    }

    private void statistics() {
        button(left, top, 69, "‹ Заказы", false, null, () -> OfficeClient.show(minecraft, Page.ORDERS));
        if (data != null) {
            label(left, top + 25, "Сделок " + numberLong(data, "deal_count"), INK);
            String turnover = "Оборот " + price(numberLong(data, "turnover"));
            label(right - font.width(turnover), top + 25, turnover, INK);
        }
        field("statisticSearch", "", left, top + 40, right - left, 64, false, search -> {
            scroll = 0;
            fillStatistics(search);
            refreshRowButtons();
        }).setHint(hint("Найти игрока"));
        list(top + 65, bottom);
        fillStatistics(value("statisticSearch", ""));
    }

    private void fillStatistics(String search) {
        rows.clear();
        String query = search.strip().toLowerCase(Locale.ROOT);
        for (var entry : array(data, "players")) {
            var player = entry.getAsJsonObject();
            String name = string(player, "name");
            if (!name.toLowerCase(Locale.ROOT).contains(query)) {
                continue;
            }
            String activity = "Продаж " + numberLong(player, "sold") + " · Покупок " + numberLong(player, "bought");
            String earnings = price(numberLong(player, "earned"));
            rows.add(new Row(name, activity, ItemStack.EMPTY, activity + "\nВыручка " + earnings, null, null,
                    new Badge(earnings, Tone.POSITIVE)));
        }
    }

    private void analytics() {
        button(left, top, 92, "‹ Управление", false, null,
                () -> OfficeClient.show(minecraft, Page.ADMIN)).active = !busy;
        button(right - 97, top, 45, "7 дней", analyticsDays == 7, null, () -> selectAnalyticsDays(7)).active = !busy;
        button(right - 49, top, 49, "30 дней", analyticsDays == 30, null, () -> selectAnalyticsDays(30)).active = !busy;
    }

    private void selectAnalyticsDays(int days) {
        if (analyticsDays != days && !busy) {
            analyticsDays = days;
            data = null;
            reload();
        }
    }

    private void drawAnalytics(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        int half = (right - left - 6) / 2;
        int second = left + half + 6;
        metric(graphics, left, top + 23, half, "Выручка", price(numberLong(data, "revenue")));
        metric(graphics, second, top + 23, right - second, "Сделки", Long.toString(numberLong(data, "deals")));
        metric(graphics, left, top + 48, half, "Посещения", Long.toString(numberLong(data, "visits")));
        metric(graphics, second, top + 48, right - second, "Посетители", Long.toString(numberLong(data, "visitors")));

        var days = array(data, "series");
        int plotTop = top + 89;
        int baseline = bottom - 13;
        if (days.isEmpty() || baseline <= plotTop) {
            return;
        }
        int visitsColor = color(CHART_VISITS);
        int dealsColor = color(CHART_DEALS);
        graphics.fill(left, plotTop - 13, left + 6, plotTop - 7, visitsColor);
        graphics.text(font, "Посещения", left + 10, plotTop - 14, color(MUTED), false);
        graphics.fill(left + 86, plotTop - 13, left + 92, plotTop - 7, dealsColor);
        graphics.text(font, "Сделки", left + 96, plotTop - 14, color(MUTED), false);
        graphics.horizontalLine(left, right - 1, baseline, color(RULE));

        long highest = 0;
        for (var entry : days) {
            var day = entry.getAsJsonObject();
            highest = Math.max(highest, Math.max(numberLong(day, "visits"), numberLong(day, "deals")));
        }
        int hover = mouseX >= left && mouseX < right && mouseY >= plotTop && mouseY <= baseline
                ? ((mouseX - left + 1) * days.size() - 1) / (right - left) : -1;
        for (int i = 0; i < days.size(); i++) {
            var day = days.get(i).getAsJsonObject();
            int start = left + i * (right - left) / days.size();
            int end = left + (i + 1) * (right - left) / days.size();
            int width = Math.max(1, Math.min(7, (end - start - 3) / 2));
            int center = (start + end) / 2;
            if (i == hover) {
                graphics.fill(start, plotTop, end, baseline, color(CARD));
            }
            drawAnalyticsBar(graphics, center - width - 1, baseline, width, baseline - plotTop,
                    numberLong(day, "visits"), highest, visitsColor);
            drawAnalyticsBar(graphics, center, baseline, width, baseline - plotTop,
                    numberLong(day, "deals"), highest, dealsColor);
        }
        if (highest == 0) {
            graphics.text(font, "За этот период данных пока нет", left + 6, plotTop + 4, color(MUTED), false);
        }
        String first = analyticsDate(days.get(0).getAsJsonObject());
        String last = analyticsDate(days.get(days.size() - 1).getAsJsonObject());
        graphics.text(font, first, left, baseline + 4, color(MUTED), false);
        graphics.text(font, last, right - font.width(last), baseline + 4, color(MUTED), false);
        if (hover >= 0) {
            var day = days.get(hover).getAsJsonObject();
            drawTooltip(graphics, analyticsDate(day) + "\nПосещений " + numberLong(day, "visits")
                    + " · Сделок " + numberLong(day, "deals") + "\nВыручка " + price(numberLong(day, "revenue")), mouseX, mouseY);
        }
    }

    private void metric(GuiGraphicsExtractor graphics, int x, int y, int width, String name, String value) {
        graphics.fill(x, y, x + width, y + 22, color(CARD));
        graphics.outline(x, y, width, 22, color(ROW_BORDER));
        graphics.text(font, name, x + 5, y + 7, color(MUTED), false);
        String amount = trim(value, width - font.width(name) - 16);
        graphics.text(font, amount, x + width - 5 - font.width(amount), y + 7, color(INK), false);
    }

    private static void drawAnalyticsBar(GuiGraphicsExtractor graphics, int x, int baseline, int width, int height,
                                         long value, long highest, int color) {
        if (value > 0) {
            int bar = Math.max(1, (int) Math.round((double) value / highest * height));
            graphics.fill(x, baseline - bar, x + width, baseline, color);
        }
    }

    private static String analyticsDate(JsonObject day) {
        String iso = string(day, "date");
        return iso.length() == 10 ? iso.substring(8) + "." + iso.substring(5, 7) : iso;
    }

    private void orderDetail() {
        var order = detail;
        String state = string(order, "status");
        button(left, top, 61, "Назад", false, null, () -> switchSection(Section.CONTAINERS));
        label(left + 70, top + 5, "Заказ №" + number(order, "id") + " · " + orderStatus(state), INK);
        label(left, top + 25, "Организация · " + string(order, "organization_name"), MUTED);
        list(top + 39, bottom - 25);
        for (var entry : array(order, "lines")) {
            var line = entry.getAsJsonObject();
            long lineTotal = line.has("line_total") ? numberLong(line, "line_total")
                    : numberLong(line, "quantity") * numberLong(line, "price");
            rows.add(new Row(string(line, "name"), number(line, "quantity") + " шт. · " + price(lineTotal),
                    ItemStack.EMPTY, null, null, null));
        }
        boolean employee = order.has("managed") && order.get("managed").getAsBoolean();
        if (employee && (state.equals("new") || state.equals("processing"))) {
            for (var entry : array(order, "allocations")) {
                var pick = entry.getAsJsonObject();
                String coords = coordinateString(pick);
                String destination = string(pick, "server") + " " + string(pick, "dimension") + " " + coords;
                rows.add(new Row(number(pick, "quantity") + " шт. из «" + string(pick, "container_name") + "»",
                        string(pick, "product_name") + "  •  " + string(pick, "warehouse_name") + "  •  " + coords,
                        new ItemStack(Items.CHEST), destination,
                        new Action("Координаты", "Копировать место выдачи", () -> {
                            minecraft.keyboardHandler.setClipboard(destination);
                            feedback("Координаты скопированы.", false);
                        }), null));
            }
        }
        boolean own = order.has("mine") && order.get("mine").getAsBoolean();
        if ((state.equals("new") && (own || employee)) || (state.equals("processing") && employee)) {
            button(left, bottom - 21, 95, "Отменить заказ", false, "Освободить зарезервированный остаток",
                    () -> orderAction("cancelled")).active = !busy;
        }
        if (employee && state.equals("new")) {
            button(right - 102, bottom - 21, 102, "Принять заказ", true, null,
                    () -> orderAction("processing"), Cue.ACCEPT_ORDER).active = !busy;
        }
        if (employee && state.equals("processing")) {
            button(right - 125, bottom - 21, 125, "Подтвердить выдачу", true,
                    "После выдачи владельцы складов должны снова открыть использованные контейнеры",
                    () -> orderAction("completed"), Cue.COMPLETE_ORDER).active = !busy;
        }
        if (flag(order, "can_review")) {
            button(right - 118, bottom - 21, 118, "Оставить отзыв", true, "Оценить контору за этот заказ",
                    () -> openReview(new ReviewSource("order", number(order, "id"), string(order, "organization_name"))),
                    Cue.WRITE_REVIEW).active = !busy;
        } else if (own && number(order, "reviewed") != 0) {
            label(left, bottom - 15, "Отзыв оставлен", MUTED);
        }
    }

    private void orderAction(String action) {
        var payload = new JsonObject();
        payload.addProperty("id", number(detail, "id"));
        payload.addProperty("action", action);
        send("orders/action", payload, ignored -> {
            switchSection(Section.CONTAINERS);
            reload();
        });
    }

    private void purchases() {
        switch (section) {
            case PICK_ITEM -> chooseItem();
            case NEW_PURCHASE -> newPurchase();
            case PURCHASE -> purchaseDetail();
            case SUPPLY -> supplyPurchase();
            case CLOSE_PURCHASE -> closePurchase();
            default -> purchaseBoard();
        }
    }

    private void purchaseBoard() {
        button(left, top, 65, "Все", !ownPurchases, null, () -> purchaseFilter(false)).active = !busy;
        button(left + 71, top, 57, "Мои", ownPurchases, "Ваши предложения о покупке", () -> purchaseFilter(true),
                Cue.MY_REQUESTS).active = !busy;
        button(right - 108, top, 108, "Создать заявку", true, "Предложение о покупке", () -> {
            draft.remove("itemSearch");
            draft.remove("purchaseQuantity");
            draft.remove("purchasePrice");
            draft.remove("purchaseNote");
            standingPurchase = false;
            purchaseRequest = UUID.randomUUID();
            switchSection(Section.PICK_ITEM);
        }, Cue.MAKE_REQUEST).active = !busy;
        field("purchaseSearch", "", left, top + 24, right - left, 80, false, search -> {
            scroll = 0;
            fillPurchases(search);
            refreshRowButtons();
        }).setHint(hint("Поиск по предмету или нику покупателя"));
        list(top + 47, bottom);
        fillPurchases(value("purchaseSearch", ""));
    }

    private void purchaseFilter(boolean mine) {
        if (ownPurchases != mine) {
            ownPurchases = mine;
            data = null;
            scroll = 0;
            beginTabTransition();
            reload();
        }
    }

    private void fillPurchases(String search) {
        rows.clear();
        String filter = search.strip().toLowerCase(Locale.ROOT);
        for (var entry : array(data, "purchases")) {
            var offer = entry.getAsJsonObject();
            if (!matchesProduct(offer, filter) && !string(offer, "buyer").toLowerCase(Locale.ROOT).contains(filter)) {
                continue;
            }
            var icon = item(offer);
            String note = string(offer, "note");
            String state = string(offer, "status");
            rows.add(new Row(string(offer, "name"),
                    string(offer, "buyer") + " · " + price(numberLong(offer, "price")) + " за шт. · " + purchaseProgress(offer),
                    icon, string(offer, "item") + itemDetails(icon) + (note.isEmpty() ? "" : "\n" + note),
                    new Action("Открыть", null, () -> showPurchase(offer), Cue.VIEW_REQUEST), null,
                    new Badge(purchaseStatus(state), statusTone(state))));
        }
    }

    private void showPurchase(JsonObject offer) {
        openDetail(Section.PURCHASE, offer);
        reload();
    }

    private void newPurchase() {
        button(left, top, 60, "Предмет", false, "Выбрать другой предмет", () -> switchSection(Section.PICK_ITEM)).active = !busy;
        label(left + 67, top + 5, trim(variantName(detail, item(detail)), right - left - 67), INK);
        button(left, top + 24, 93, "Разовая", !standingPurchase, "Задайте нужное количество", () -> {
            standingPurchase = false;
            layout();
        }).active = !busy;
        button(left + 100, top + 24, 103, "Постоянная", standingPurchase, "Принимать партии до ручного закрытия", () -> {
            standingPurchase = true;
            layout();
        }, Cue.STANDING).active = !busy;
        int half = (right - left - 8) / 2;
        int second = left + half + 8;
        label(left, top + 48, "Цена за штуку (АР)", INK);
        field("purchasePrice", "", left, top + 58, half, 8, false, null).setEditable(!busy);
        if (!standingPurchase) {
            label(second, top + 48, "Количество", INK);
            field("purchaseQuantity", "", second, top + 58, right - second, 6, false, null).setEditable(!busy);
        }
        label(left, top + 78, "Комментарий к покупке", INK);
        field("purchaseNote", "", left, top + 88, right - left, 160, false, null).setEditable(!busy);
        button(right - 101, bottom - 21, 101, "Опубликовать", true, null, this::publishPurchase, Cue.PUBLISH).active = !busy;
    }

    private void publishPurchase() {
        var payload = new JsonObject();
        payload.addProperty("request", purchaseRequest.toString());
        payload.addProperty("item", string(detail, "item"));
        payload.add("components", detail.getAsJsonObject("components"));
        payload.addProperty("name", variantName(detail, item(detail)));
        payload.addProperty("note", value("purchaseNote", ""));
        payload.addProperty("mode", standingPurchase ? "standing" : "fixed");
        try {
            payload.addProperty("price", Integer.parseInt(value("purchasePrice", "").strip()));
            if (!standingPurchase) {
                payload.addProperty("quantity", Integer.parseInt(value("purchaseQuantity", "").strip()));
            }
        } catch (NumberFormatException exception) {
            feedback(standingPurchase ? "Укажите цену целым числом." : "Укажите цену и количество целыми числами.", true);
            return;
        }
        send("purchases", payload, response -> {
            ownPurchases = true;
            backToPurchaseBoard();
        });
    }

    private void purchaseDetail() {
        if (detail == null) {
            return;
        }
        var offer = detail;
        button(left, top, 59, "Назад", false, null, this::backToPurchaseBoard).active = !busy;
        label(left + 67, top + 5, "№" + number(offer, "id") + " · " + purchaseStatus(string(offer, "status")), INK);
        purchaseHeading(offer);
        label(left + 22, top + 37, string(offer, "buyer") + " · " + purchaseProgress(offer), MUTED);
        String note = string(offer, "note");
        if (!note.isEmpty()) {
            label(left, top + 50, trim(note, right - left), MUTED);
        }
        boolean mine = flag(offer, "mine");
        boolean open = string(offer, "status").equals("open");
        list(top + (note.isEmpty() ? 52 : 65), bottom - 24);
        for (var entry : array(offer, "deliveries")) {
            var delivery = entry.getAsJsonObject();
            String state = string(delivery, "status");
            boolean pending = state.equals("pending");
            Action receive = pending && mine ? new Action("Получил", "Подтвердить только после передачи в игре",
                    () -> purchaseAction("received", delivery), Cue.RECEIVE) : null;
            if (flag(delivery, "can_review")) {
                receive = new Action("Оценить", "Оставить отзыв о поставщике", () -> openReview(
                        new ReviewSource("delivery", number(delivery, "id"), string(delivery, "organization"))));
            }
            Action cancel = pending && (mine || flag(delivery, "can_cancel"))
                    ? new Action(mine ? "Отклонить" : "Отозвать", null,
                            () -> purchaseAction(mine ? "declined" : "cancelled", delivery)) : null;
            int amount = number(delivery, "quantity");
            rows.add(new Row(string(delivery, "organization") + " · " + string(delivery, "seller"),
                    amount + " шт. · " + price(amount * numberLong(offer, "price"))
                            + (mine && number(delivery, "reviewed") != 0 ? " · Отзыв оставлен" : ""),
                    new ItemStack(Items.CHEST), date(string(delivery, "created")), receive, cancel,
                    new Badge(deliveryStatus(state), statusTone(state))));
        }
        if (flag(offer, "can_supply")) {
            int supplyWidth = Math.min(125, (right - left - 6) / 2);
            int replyWidth = Math.min(104, right - left - supplyWidth - 6);
            button(right - supplyWidth - replyWidth - 6, bottom - 21, supplyWidth, "Предложить поставку", false,
                    "Записать количество в ведомость", () -> {
                purchaseRequest = UUID.randomUUID();
                draft.remove("supplyQuantity");
                openDetail(Section.SUPPLY, offer);
            }, Cue.SUPPLY).active = !busy;
            String command = buyerChatDraft(offer);
            button(right - replyWidth, bottom - 21, replyWidth, "Откликнуться", true,
                    command.isEmpty() ? "Ник покупателя неизвестен" : "Открыть личный чат с покупателем",
                    () -> openBuyerChat(command), Cue.REPLY).active = !busy && !command.isEmpty();
        } else if (mine && open) {
            button(right - 120, bottom - 21, 120, "Закрыть предложение", false, null,
                    () -> openDetail(Section.CLOSE_PURCHASE, offer)).active = !busy;
        }
    }

    private void supplyPurchase() {
        var offer = detail;
        button(left, top, 59, "Назад", false, null, () -> showPurchase(offer)).active = !busy;
        purchaseHeading(offer);
        label(left + 22, top + 41, "Покупатель · " + string(offer, "buyer"), MUTED);
        long remaining = numberLong(offer, "target") - numberLong(offer, "received") - numberLong(offer, "pending");
        label(left, top + 58, remaining > 0 ? "Количество к поставке, до " + remaining + " шт." : "Количество к поставке", INK);
        field("supplyQuantity", "", left, top + 68, 130, 6, false, null).setEditable(!busy);
        label(left, top + 93, "Передача предметов и оплата проходят в игре.", MUTED);
        button(right - 112, bottom - 21, 112, "Предложить", true, null, () -> {
            var payload = new JsonObject();
            payload.addProperty("id", number(offer, "id"));
            payload.addProperty("request", purchaseRequest.toString());
            try {
                payload.addProperty("quantity", Integer.parseInt(value("supplyQuantity", "").strip()));
            } catch (NumberFormatException exception) {
                feedback("Укажите количество целым числом.", true);
                return;
            }
            send("purchases/supply", payload, ignored -> {
                String command = buyerChatDraft(offer);
                if (command.isEmpty()) {
                    showPurchase(offer);
                } else {
                    OfficeClient.notice(minecraft, "Поставка записана.");
                    openBuyerChat(command);
                }
            });
        }, Cue.RECORD_SUPPLY).active = !busy;
    }

    private static String buyerChatDraft(JsonObject offer) {
        String nickname = string(offer, "buyer_login");
        return OfficeClient.validNickname(nickname) ? "/m " + nickname + " " : "";
    }

    private void openBuyerChat(String command) {
        if (minecraft.player != null) {
            minecraft.gui.hud.getChat().openScreen(ChatMethod.COMMAND, (initial, draft) -> new ChatScreen(command, false));
        }
    }

    private void purchaseHeading(JsonObject offer) {
        purchaseIcon = item(offer);
        purchaseTooltip = string(offer, "item") + itemDetails(purchaseIcon);
        label(left + 22, top + 24, string(offer, "name") + " · " + price(numberLong(offer, "price")) + " за шт.", INK);
    }

    private void closePurchase() {
        var offer = detail;
        label(left, top + 5, "Закрыть предложение №" + number(offer, "id") + "?", INK);
        label(left, top + 24, "Ожидающие поставки будут отменены.", MUTED);
        button(left, bottom - 21, 76, "Назад", false, null, () -> showPurchase(offer)).active = !busy;
        button(right - 120, bottom - 21, 120, "Закрыть", true, null, () -> purchaseAction("close", null)).active = !busy;
    }

    private void purchaseAction(String action, JsonObject delivery) {
        var offer = detail;
        var payload = new JsonObject();
        payload.addProperty("id", number(offer, "id"));
        payload.addProperty("action", action);
        if (delivery != null) {
            payload.addProperty("delivery", number(delivery, "id"));
        }
        send("purchases/action", payload, ignored -> showPurchase(offer));
    }

    private void backToPurchaseBoard() {
        data = null;
        switchSection(Section.CONTAINERS);
        reload();
    }

    private static String purchaseProgress(JsonObject offer) {
        long received = numberLong(offer, "received");
        long target = numberLong(offer, "target");
        long pending = numberLong(offer, "pending");
        String count = target == 0 ? "Постоянная · получено " + received + " шт." : "Получено " + received + " / " + target + " шт.";
        return pending > 0 ? count + " · ожидается " + pending : count;
    }

    private static String purchaseStatus(String status) {
        return switch (status) {
            case "filled" -> "Выполнено";
            case "closed" -> "Закрыто";
            default -> "Открыто";
        };
    }

    private static String deliveryStatus(String status) {
        return switch (status) {
            case "received" -> "Получено";
            case "declined" -> "Отклонено";
            case "cancelled" -> "Отменено";
            default -> "Ожидает передачи";
        };
    }

    private void warehouse() {
        if (section == Section.CONTAINER_STOCK && detail != null) {
            containerStock();
            return;
        }
        int modeWidth = Math.min(148, (right - left) / 2);
        int tab = (right - left - modeWidth - 10) / 2;
        button(left, top, tab, "Контейнеры", section == Section.CONTAINERS, null,
                () -> switchTab(Section.CONTAINERS));
        button(left + tab + 4, top, tab, "Остатки", section == Section.BALANCE, null,
                () -> switchTab(Section.BALANCE));
        button(right - modeWidth, top, modeWidth, office.warehouseMode() ? "Режим учёта включён" : "Режим учёта",
                office.warehouseMode(), "Разрешить регистрацию контейнеров в игре", () -> {
                    office.toggleWarehouse();
                    feedback(office.warehouseMode() ? "Наведите прицел на контейнер и нажмите " + office.warehouseKey() + "."
                            : "Режим регистрации выключен.", false);
                    layout();
                }, Cue.WAREHOUSE_MODE);
        if (section == Section.BALANCE) {
            field("stockSearch", "", left, top + 24, right - left, 80, false, search -> {
                scroll = 0;
                fillStock(null, search);
                refreshRowButtons();
            }).setHint(hint("Найти блок или предмет"));
            list(top + 48, bottom);
            fillStock(null, value("stockSearch", ""));
            return;
        }
        list(top + 25, bottom);
        for (var entry : array(data, "containers")) {
            var container = entry.getAsJsonObject();
            String coords = coordinateString(container);
            String name = string(container, "name");
            String summary = string(container, "warehouse_name") + "  •  " + coords;
            boolean scanned = !string(container, "scanned").isEmpty();
            String info = string(container, "server") + " / " + string(container, "dimension") + " / " + coords
                    + "\nВладелец склада: " + OfficeApi.text(container, "warehouse_owner_name", "не назначен")
                    + "\nОтветственный: " + string(container, "employee")
                    + "\nРегистрация: " + date(string(container, "created"))
                    + "\nИнвентаризация: " + date(string(container, "scanned"))
                    + "\n" + string(container, "id");
            rows.add(new Row(name, summary, item(containerIcon(string(container, "kind"))), info,
                    new Action("Содержимое", "Открыть последнее подтверждённое содержимое",
                            () -> openDetail(Section.CONTAINER_STOCK, container), Cue.CONTENTS),
                    new Action("Координаты", "Копировать адрес и координаты", () -> {
                        minecraft.keyboardHandler.setClipboard(string(container, "server") + " "
                                + string(container, "dimension") + " " + coords);
                        feedback("Координаты скопированы.", false);
                    }), new Badge(scanned ? "Учтён" : "Ждёт учёта", scanned ? Tone.POSITIVE : Tone.WAITING)));
        }
    }

    private void containerStock() {
        String id = string(detail, "id");
        var selected = detail;
        for (var entry : array(data, "containers")) {
            var container = entry.getAsJsonObject();
            if (id.equals(string(container, "id"))) {
                selected = container;
                break;
            }
        }
        button(left, top, 60, "Назад", false, null, () -> switchSection(Section.CONTAINERS));
        label(left, top + 23, string(selected, "name") + " · " + string(selected, "warehouse_name"), INK);
        list(top + 50, bottom);
        fillStock(id, "");
        label(left, top + 36, rows.size() + " поз. · Учёт " + date(string(selected, "scanned")), MUTED);
    }

    private void fillStock(String containerId, String search) {
        rows.clear();
        String filter = normalizedSearch(search.strip());
        boolean owner = office.session() != null && office.session().owner();
        for (var entry : array(data, "inventory")) {
            var stock = entry.getAsJsonObject();
            if (containerId != null && !containerId.equals(string(stock, "container"))) {
                continue;
            }
            String id = string(stock, "item");
            var icon = item(stock);
            String variant = variantName(stock, icon);
            String name = OfficeApi.text(stock, "product_name", variant);
            if (!normalizedSearch(name).contains(filter) && !normalizedSearch(variant).contains(filter)) {
                continue;
            }
            String summary = number(stock, "quantity") + " шт.";
            if (containerId == null) {
                summary += " · " + string(stock, "warehouse_name") + " / " + string(stock, "container_name");
            }
            boolean unlisted = stock.get("product").isJsonNull();
            Action add = owner && unlisted ? new Action("В ассортимент", "Создать карточку этого варианта", () -> {
                var editor = new OfficeScreen(office, Page.ADMIN);
                minecraft.gui.setScreen(editor);
                editor.editProduct(stock);
            }) : null;
            rows.add(new Row(name, summary, icon, id + " · Стак " + number(stock, "max_stack")
                    + (unlisted ? " · Вне ассортимента" : "") + itemDetails(icon), add, null));
        }
    }

    private void register() {
        var warehouses = array(data, "warehouses");
        if (section == Section.REGISTER_WAREHOUSE) {
            button(left, top, 82, "‹ Контейнер", false, null, () -> switchSection(Section.CONTAINERS));
            label(left + 91, top + 5, "Выберите склад", INK);
            list(top + 26, bottom);
            for (var entry : warehouses) {
                var warehouse = entry.getAsJsonObject();
                rows.add(new Row(string(warehouse, "name"), "Владелец · " + OfficeApi.text(warehouse, "owner_name", "не назначен"),
                        new ItemStack(Items.BARREL), null, new Action("Выбрать", null, () -> {
                            selectedWarehouse = number(warehouse, "id");
                            switchSection(Section.CONTAINERS);
                        }, Cue.PICK_WAREHOUSE), null));
            }
            return;
        }
        label(left, top + 4, target.label() + "  •  " + target.coordinates(), INK);
        label(left, top + 18, target.displayServer() + "  /  " + target.dimension(), MUTED);
        label(left, top + 35, "Название контейнера", INK);
        field("container", target.label(), left, top + 46, right - left, 80, false, null);
        label(left, top + 76, "Склад", INK);
        var warehouse = warehouseSelection(warehouses);
        if (warehouse == null) {
            label(left, top + 90, busy ? "Загрузка списка…" : "Владелец должен добавить склад.", MUTED);
        } else {
            button(left, top + 88, right - left, string(warehouse, "name") + "  ▾", false, "Выбрать склад",
                    () -> switchSection(Section.REGISTER_WAREHOUSE), Cue.CHOOSE_WAREHOUSE).active = !busy;
        }
        button(left, bottom - 21, 64, "Отмена", false, null, this::onClose).active = !busy;
        button(right - 132, bottom - 21, 132, "Зарегистрировать", true, null, () -> {
            if (!target.equals(WarehouseCapture.Target.from(minecraft, target.position()))) {
                feedback("Контейнер перемещён или больше не доступен.", true);
                return;
            }
            var payload = target.json();
            payload.addProperty("name", value("container", ""));
            payload.addProperty("warehouse", number(warehouse, "id"));
            var session = office.session();
            send("warehouse/register", payload, registered -> {
                OfficeClient.notice(minecraft, "Контейнер зарегистрирован.");
                if (office.session() == session && registrationSlots != null && WarehouseCapture.canScan(registered)) {
                    WarehouseCapture.scan(minecraft, session, target, registered, registrationSlots);
                }
                if (visible()) {
                    onClose();
                }
            });
        }, Cue.REGISTER).active = warehouse != null && !busy;
    }

    private JsonObject warehouseSelection(JsonArray warehouses) {
        for (var entry : warehouses) {
            if (number(entry.getAsJsonObject(), "id") == selectedWarehouse) {
                return entry.getAsJsonObject();
            }
        }
        return warehouses.isEmpty() ? null : warehouses.get(0).getAsJsonObject();
    }

    private void admin() {
        switch (section) {
            case PICK_ITEM -> chooseItem();
            case EDIT_PRODUCT -> productForm();
            case PRODUCT_CATEGORY -> productCategory();
            case EDIT_ACCOUNT -> accountForm();
            case EDIT_WAREHOUSE -> warehouseForm();
            case WAREHOUSE_OWNER -> warehouseOwnerPicker();
            case KEY -> keyForm();
            default -> adminRegister();
        }
    }

    private void adminRegister() {
        int actionWidth = Math.min(115, (right - left) / 3);
        int tab = (right - left - actionWidth - 10) / 3;
        button(left, top, tab - 2, "Ассортимент", section == Section.PRODUCTS, null,
                () -> switchTab(Section.PRODUCTS), Cue.ASSORTMENT);
        button(left + tab, top, tab - 2, "Склады", section == Section.WAREHOUSES, null,
                () -> switchTab(Section.WAREHOUSES), Cue.WAREHOUSES);
        button(left + 2 * tab, top, tab - 2, "Доступ", section == Section.ACCOUNTS, null,
                () -> switchTab(Section.ACCOUNTS), Cue.ACCESS);
        String action = switch (section) {
            case ACCOUNTS -> "Выдать доступ";
            case WAREHOUSES -> "Создать склад";
            default -> "Добавить товар";
        };
        button(right - actionWidth, top, actionWidth, action, true, action, () -> {
            switch (section) {
                case ACCOUNTS -> {
                    draft.clear();
                    switchSection(Section.EDIT_ACCOUNT);
                }
                case WAREHOUSES -> {
                    draft.clear();
                    switchSection(Section.EDIT_WAREHOUSE);
                }
                default -> switchSection(Section.PICK_ITEM);
            }
        }, section == Section.PRODUCTS ? Cue.ADD_PRODUCT : null).active = !busy;
        int analyticsWidth = 82;
        button(right - analyticsWidth, top + 23, analyticsWidth, "Аналитика", false, "Продажи и посещения конторы",
                () -> OfficeClient.show(minecraft, Page.ANALYTICS), Cue.ANALYTICS).active = !busy;
        if (section == Section.PRODUCTS) {
            field("productSearch", "", left, top + 23, right - left - analyticsWidth - 5, 80, false, search -> {
                scroll = 0;
                fillAdminProducts(search);
                refreshRowButtons();
            }).setHint(hint("Найти товар"));
            list(top + 46, bottom);
            fillAdminProducts(value("productSearch", ""));
            return;
        }
        list(top + 46, bottom);
        if (section == Section.ACCOUNTS) {
            for (var entry : array(data, "accounts")) {
                var account = entry.getAsJsonObject();
                String role = string(account, "role");
                boolean enabled = number(account, "enabled") != 0;
                String login = string(account, "login");
                var newKey = role.equals("owner") ? null : new Action("Новый ключ", "Сбросить пароль и выдать ключ",
                        () -> changeToken(account, false));
                var revoke = role.equals("owner") || !enabled ? null : new Action("Отозвать", "Отключить вход и завершить сеансы",
                        () -> changeToken(account, true));
                String summary = roleLabel(role) + (login.isEmpty() ? "" : " · " + login);
                rows.add(new Row(string(account, "name"), summary, ItemStack.EMPTY, null, newKey, revoke,
                        new Badge(enabled ? "Доступ открыт" : "Доступ закрыт", enabled ? Tone.POSITIVE : Tone.NEUTRAL)));
            }
        } else if (section == Section.WAREHOUSES) {
            for (var entry : array(data, "warehouses")) {
                var warehouse = entry.getAsJsonObject();
                rows.add(new Row(string(warehouse, "name"), "Владелец · " + OfficeApi.text(warehouse, "owner_name", "не назначен"),
                        new ItemStack(Items.BARREL), null,
                        new Action("Назначить", "Назначить владельца склада", () -> {
                            draft.clear();
                            openDetail(Section.EDIT_WAREHOUSE, warehouse);
                        }), null));
            }
        }
    }

    private void fillAdminProducts(String search) {
        rows.clear();
        for (var entry : array(data, "products")) {
            var product = entry.getAsJsonObject();
            if (!matchesProduct(product, search)) {
                continue;
            }
            boolean visible = number(product, "active") != 0;
            var icon = item(product);
            rows.add(new Row(string(product, "name"), CatalogPrice.from(product).display(),
                    icon, string(product, "item") + itemDetails(icon),
                    new Action("Править", null, () -> editProduct(product)), null,
                    new Badge(visible ? "В каталоге" : "Скрыт", visible ? Tone.POSITIVE : Tone.NEUTRAL)));
        }
    }

    private void chooseItem() {
        if (survivalChoices == null) {
            survivalChoices = SurvivalItems.choices(minecraft.level.registryAccess());
        }
        var held = practice == null ? minecraft.player.getMainHandItem().copy() : ItemStack.EMPTY;
        boolean purchase = page == Page.PURCHASES;
        button(left, top, 57, "Назад", false, null, () -> switchSection(purchase ? Section.CONTAINERS : Section.PRODUCTS));
        button(left + 64, top, 75, "Из руки", true,
                held.isEmpty() ? "Возьмите образец в основную руку перед открытием конторы"
                        : "Взять за образец: " + held.getHoverName().getString(),
                () -> chooseExample(held)).active = !held.isEmpty();
        if (!purchase) {
            button(right - 73, top, 73, "Ввести ID", false, "Указать идентификатор вручную", () -> editProduct(null));
        }
        field("itemSearch", "", left, top + 23, right - left, 96, false, search -> {
            scroll = 0;
            fillItemChoices(search);
            refreshRowButtons();
        }).setHint(hint("Поиск предметов по названию или ID"));
        list(top + 47, bottom);
        fillItemChoices(value("itemSearch", ""));
    }

    private void fillItemChoices(String search) {
        rows.clear();
        String filter = search.strip().toLowerCase(Locale.ROOT);
        for (var entry : survivalChoices) {
            String id = entry.id().toString();
            String name = entry.name();
            if (!id.contains(filter) && !name.toLowerCase(Locale.ROOT).contains(filter)) {
                continue;
            }
            var stack = entry.stack();
            String details = itemDetails(stack);
            String line = entry.needsExample() ? "Нужен образец из руки или со склада"
                    : details.isEmpty() ? id + " · Стак " + stack.getMaxStackSize() : details.strip().lines().findFirst().orElse(id);
            Action add = entry.needsExample() ? null : new Action("Выбрать", "Открыть карточку предмета", () -> chooseExample(stack),
                    Cue.PICK_ITEM);
            rows.add(new Row(name, line, stack, id + details, add, null));
        }
    }

    private void chooseExample(ItemStack stack) {
        var example = WarehouseCapture.describe(stack, minecraft.level.registryAccess()).getAsJsonObject();
        if (page == Page.PURCHASES) {
            openDetail(Section.NEW_PURCHASE, example);
            return;
        }
        for (var entry : array(data, "products")) {
            var product = entry.getAsJsonObject();
            if (string(product, "item").equals(string(example, "item"))
                    && Objects.equals(product.get("components"), example.get("components"))) {
                editProduct(product);
                return;
            }
        }
        editProduct(example);
    }

    private void editProduct(JsonObject product) {
        String search = value("productSearch", "");
        String selectionSearch = section == Section.PICK_ITEM ? value("itemSearch", "") : null;
        draft.clear();
        draft.put("productSearch", search);
        if (selectionSearch != null) {
            draft.put("itemSearch", selectionSearch);
        }
        if (product != null) {
            draft.put("item", string(product, "item"));
            String name = string(product, "name");
            if (name.isEmpty()) {
                name = variantName(product, item(product));
            }
            draft.put("name", WarehouseCapture.displayName(name));
            draft.put("price", string(product, "price"));
            draft.put("stack_price", string(product, "stack_price"));
            draft.put("shulker_price", string(product, "shulker_price"));
            draft.put("category", MaterialCategory.from(string(product, "category")).key);
            draft.put("unit_sale", product.has("unit_sale") && number(product, "unit_sale") == 0 ? "0" : "1");
            draft.put("description", string(product, "description"));
            draft.put("active", number(product, "active") == 0 && product.has("active") ? "0" : "1");
        }
        openDetail(Section.EDIT_PRODUCT, product);
    }

    private void productForm() {
        button(left, top, 57, "Назад", false, null,
                () -> switchSection(draft.containsKey("itemSearch") ? Section.PICK_ITEM : Section.PRODUCTS));
        var group = MaterialCategory.from(value("category", "special"));
        int categoryWidth = Math.min(169, right - left - 64);
        button(right - categoryWidth, top, categoryWidth, group.label + "  ▾", false, "Категория товара",
                () -> openDetail(Section.PRODUCT_CATEGORY, detail)).active = !busy;
        int half = (right - left - 8) / 2;
        int second = left + half + 8;
        int third = (right - left - 12) / 3;
        int priceSecond = left + third + 6;
        int priceThird = priceSecond + third + 6;
        label(left, top + 24, "Название", INK);
        field("name", "", left, top + 35, half, 80, false, null);
        label(second, top + 24, "Предмет Minecraft", INK);
        field("item", "minecraft:", second, top + 35, half, 160, false, null)
                .setEditable(detail == null);
        boolean unitSale = !value("unit_sale", "1").equals("0");
        label(left, top + 57, "За штуку (АР)", INK);
        field("price", "", left, top + 68, third, 8, false, null).setEditable(unitSale && !busy);
        label(priceSecond, top + 57, "За стак (АР)", INK);
        field("stack_price", "", priceSecond, top + 68, third, 8, false, null);
        label(priceThird, top + 57, "За шалкер (АР)", INK);
        field("shulker_price", "", priceThird, top + 68, right - priceThird, 8, false, null);
        label(left, top + 90, "Описание", INK);
        field("description", "", left, top + 101, half, 240, false, null);
        if (detail == null) {
            label(second, top + 90, "Свойства (JSON)", INK);
            field("components", "{}", second, top + 101, right - second, 16_384, false, null);
        } else {
            label(second, top + 90, "Размер стака: " + stackSize(detail, item(detail)), INK);
            if (detail.getAsJsonObject("components").size() > 0) {
                label(second, top + 105, "Свойства образца сохранены", MUTED);
            }
        }
        boolean active = !value("active", "1").equals("0");
        button(left, bottom - 21, 83, active ? "В каталоге" : "Скрыто", active, "Переключить видимость товара", () -> {
            draft.put("active", active ? "0" : "1");
            layout();
        }).active = !busy;
        int controlWidth = Math.min(93, (right - left - 14) / 3);
        button(left + 87, bottom - 21, controlWidth, unitSale ? "Поштучно: да" : "Поштучно: нет",
                unitSale, "Разрешить продажу поштучно", () -> {
                    draft.put("unit_sale", unitSale ? "0" : "1");
                    layout();
                }).active = !busy;
        button(right - controlWidth, bottom - 21, controlWidth, "Сохранить", true, null, () -> {
            var product = new JsonObject();
            product.addProperty("name", value("name", ""));
            String itemId = value("item", "").strip();
            product.addProperty("item", itemId);
            product.addProperty("description", value("description", ""));
            product.addProperty("active", active);
            product.addProperty("category", group.key);
            product.addProperty("unit_sale", unitSale);
            try {
                String piece = value("price", "").strip();
                product.addProperty("price", unitSale || !piece.isEmpty() ? Integer.parseInt(piece) : 0);
                writePrice(product, "stack_price");
                writePrice(product, "shulker_price");
                product.add("components", detail == null ? JsonParser.parseString(value("components", "{}")).getAsJsonObject()
                        : detail.getAsJsonObject("components"));
            } catch (RuntimeException exception) {
                feedback("Укажите цены целыми числами и проверьте свойства предмета.", true);
                return;
            }
            var icon = item(product);
            if (icon.isEmpty()) {
                feedback("Выберите существующий предмет Minecraft.", true);
                return;
            }
            product.addProperty("stack_size", stackSize(detail, icon));
            send("admin/product", product, ignored -> {
                switchSection(Section.PRODUCTS);
                reload();
            });
        }, Cue.SAVE_PRODUCT).active = !busy;
    }

    private void productCategory() {
        button(left, top, 75, "‹ Товар", false, null, () -> openDetail(Section.EDIT_PRODUCT, detail));
        label(left, top + 30, "Категория товара", INK);
        var groups = java.util.EnumSet.complementOf(java.util.EnumSet.of(MaterialCategory.ALL));
        categoryChoices(groups, MaterialCategory.from(value("category", "special")), group -> {
            draft.put("category", group.key);
            openDetail(Section.EDIT_PRODUCT, detail);
        });
    }

    private void writePrice(JsonObject product, String name) {
        String proposed = value(name, "").strip();
        if (proposed.isEmpty()) {
            product.addProperty(name, "");
        } else {
            product.addProperty(name, Integer.parseInt(proposed));
        }
    }

    private void accountForm() {
        button(left, top, 64, "‹ Доступ", false, null, () -> switchSection(Section.ACCOUNTS));
        label(left, top + 25, "Имя в конторе", INK);
        field("name", "", left, top + 37, right - left, 48, false, null);
        boolean warehouse = value("role", "customer").equals("warehouse");
        int width = Math.min(120, (right - left - 6) / 2);
        label(left, top + 64, "Роль", INK);
        button(left, top + 76, width, "Покупатель", !warehouse, null, () -> accountRole("customer")).active = !busy;
        button(left + width + 6, top + 76, width, "Сотрудник склада", warehouse, null,
                () -> accountRole("warehouse")).active = !busy;
        button(right - 104, bottom - 21, 104, "Выдать ключ", true, null, () -> {
            var account = new JsonObject();
            account.addProperty("name", value("name", ""));
            account.addProperty("role", warehouse ? "warehouse" : "customer");
            send("admin/account", account, response -> openDetail(Section.KEY, response));
        }).active = !busy;
    }

    private void accountRole(String role) {
        draft.put("role", role);
        layout();
    }

    private void warehouseForm() {
        button(left, top, 66, "‹ Склады", false, null, () -> switchSection(Section.WAREHOUSES));
        label(left, top + 26, "Наименование склада", INK);
        var warehouse = detail;
        field("name", warehouse == null ? "" : string(warehouse, "name"), left, top + 39, right - left, 80, false, null)
                .setEditable(warehouse == null && !busy);
        var owner = selectedWarehouseOwner(warehouse);
        label(left, top + 65, "Владелец склада", INK);
        if (owner != null) {
            button(left, top + 77, right - left, string(owner, "name") + "  ▾", false,
                    "Выбрать сотрудника, который ведёт инвентаризацию", () -> openDetail(Section.WAREHOUSE_OWNER, warehouse))
                    .active = !busy;
        } else {
            label(left, top + 81, "Выдайте сотруднику доступ к конторе", MUTED);
        }
        button(right - 105, bottom - 21, 105, warehouse == null ? "Создать склад" : "Сохранить", true, null, () -> {
            var payload = new JsonObject();
            if (warehouse == null) {
                payload.addProperty("name", value("name", ""));
            } else {
                payload.addProperty("id", number(warehouse, "id"));
            }
            payload.addProperty("owner", number(owner, "id"));
            send(warehouse == null ? "admin/warehouse" : "admin/warehouse/owner", payload, ignored -> {
                switchSection(Section.WAREHOUSES);
                reload();
            });
        }).active = owner != null && !busy;
    }

    private List<JsonObject> warehouseStaff() {
        var staff = new ArrayList<JsonObject>();
        for (var entry : array(data, "accounts")) {
            var account = entry.getAsJsonObject();
            if (!string(account, "role").equals("customer") && number(account, "enabled") != 0) {
                staff.add(account);
            }
        }
        return staff;
    }

    private JsonObject selectedWarehouseOwner(JsonObject warehouse) {
        var staff = warehouseStaff();
        String defaultOwner = warehouse == null ? "" : string(warehouse, "owner");
        String selected = value("warehouseOwner", defaultOwner);
        for (var account : staff) {
            if (string(account, "id").equals(selected)
                    || (selected.isEmpty() && string(account, "name").equals(office.session().name()))) {
                return account;
            }
        }
        return staff.isEmpty() ? null : staff.getFirst();
    }

    private void warehouseOwnerPicker() {
        button(left, top, 64, "‹ Склад", false, null, () -> openDetail(Section.EDIT_WAREHOUSE, detail));
        label(left + 74, top + 5, "Кто ведёт инвентаризацию?", INK);
        list(top + 26, bottom);
        for (var account : warehouseStaff()) {
            rows.add(new Row(string(account, "name"), roleLabel(string(account, "role")), ItemStack.EMPTY, null,
                    new Action("Выбрать", null, () -> {
                        draft.put("warehouseOwner", string(account, "id"));
                        openDetail(Section.EDIT_WAREHOUSE, detail);
                    }), null));
        }
    }

    private void changeToken(JsonObject account, boolean revoke) {
        var payload = new JsonObject();
        payload.addProperty("id", number(account, "id"));
        payload.addProperty("revoke", revoke);
        send("admin/token", payload, response -> {
            if (revoke) {
                reload();
            } else {
                openDetail(Section.KEY, response);
            }
        });
    }

    private void keyForm() {
        label(left, top + 10, "Ключ доступа готов", INK);
        label(left, top + 27, "Передайте ключ сотруднику или покупателю лично.", MUTED);
        label(left, top + 41, "После закрытия окна можно будет выдать новый ключ.", MUTED);
        button(left, top + 58, 135, "Скопировать ключ", true, "Скопировать в буфер обмена", () -> {
            minecraft.keyboardHandler.setClipboard(string(detail, "token"));
            feedback("Ключ скопирован.", false);
        });
        button(right - 79, bottom - 21, 79, "Готово", false, null, () -> {
            switchSection(Section.ACCOUNTS);
            reload();
        });
    }

    private void switchSection(Section next) {
        openDetail(next, null);
    }

    private void switchTab(Section next) {
        boolean changed = section != next;
        switchSection(next);
        if (changed) {
            beginTabTransition();
        }
    }

    private void openDetail(Section next, JsonObject item) {
        section = next;
        detail = item;
        scroll = 0;
        layout();
    }

    private void reload() {
        if (practice == null && !busy) {
            refresh(reloadPath(), false);
        }
    }

    private String reloadPath() {
        return switch (page) {
            case CATALOG -> office.catalogOrganizationId() == 0 ? "catalog"
                    : "catalog?organization=" + office.catalogOrganizationId();
            case ORGANIZATIONS -> "organizations";
            case REVIEWS -> "reviews?organization=" + reviewCompany.id();
            case ORDERS -> "orders";
            case STATISTICS -> "statistics";
            case PURCHASES -> section == Section.PURCHASE && detail != null
                    ? "purchases?id=" + number(detail, "id") : ownPurchases ? "purchases?mine=1" : "purchases";
            case WAREHOUSE, REGISTER -> "warehouse";
            case ADMIN -> "admin";
            case ANALYTICS -> "admin/analytics?days=" + analyticsDays;
            default -> null;
        };
    }

    private boolean syncVisibleSection() {
        return switch (page) {
            case CATALOG, ORGANIZATIONS, REVIEWS, ORDERS, STATISTICS, WAREHOUSE, ANALYTICS -> true;
            case PURCHASES -> section == Section.CONTAINERS || section == Section.PURCHASE;
            case ADMIN -> section == Section.PRODUCTS || section == Section.ACCOUNTS || section == Section.WAREHOUSES;
            default -> false;
        };
    }

    private void refresh(String path, boolean automatic) {
        var session = office.session();
        if (path == null || session == null) {
            return;
        }
        nextSyncAt = System.nanoTime() + SYNC_INTERVAL;
        if (automatic) {
            syncing = true;
        } else {
            requestGeneration++;
            busy = true;
            feedback("Связь с конторой…", false);
            layout();
        }
        long generation = requestGeneration;
        var requestedSection = section;
        String etag = automatic && path.equals(snapshotPath) ? snapshotTag : null;
        OfficeClient.onClient(minecraft, session.api().snapshot(path, etag), (snapshot, failure) -> {
            if (automatic) {
                syncing = false;
            } else {
                busy = false;
            }
            if (session != office.session() || !visible() || generation != requestGeneration
                    || (automatic && (!path.equals(reloadPath()) || requestedSection != section))) {
                return;
            }
            if (failure != null) {
                office.validateSession(session, failure);
                if (!visible()) {
                    return;
                }
                if (page == Page.PURCHASES && section == Section.PURCHASE
                        && OfficeApi.cause(failure) instanceof OfficeApi.Failure response && response.status == 404) {
                    backToPurchaseBoard();
                } else if (!automatic) {
                    feedback(OfficeApi.message(failure), true);
                    layout();
                }
                return;
            }
            snapshotPath = path;
            snapshotTag = snapshot.etag();
            if (snapshot.data() != null) {
                applySnapshot(snapshot.data(), automatic);
            }
        });
    }

    private void applySnapshot(JsonObject response, boolean automatic) {
        boolean purchaseDetail = page == Page.PURCHASES && section == Section.PURCHASE;
        if (automatic && response.equals(purchaseDetail ? detail : data)) {
            return;
        }
        if (purchaseDetail) {
            detail = response;
        } else {
            data = response;
        }
        if (tabTransitionPending) {
            tabTransitionPending = false;
            tabTransitionStart = System.nanoTime();
        }
        if (page == Page.CATALOG && response.get("organization") instanceof JsonObject organization) {
            var company = OfficeClient.Organization.from(organization);
            office.selectOrganization(company);
            if (catalogVisitPending) {
                catalogVisitPending = false;
                office.recordCatalogVisit(company.id());
            }
        }
        if (page == Page.CATALOG && section == Section.CATALOG_PRODUCT && detail != null) {
            int product = number(detail, "id");
            detail = null;
            for (var entry : array(data, "products")) {
                if (number(entry.getAsJsonObject(), "id") == product) {
                    detail = entry.getAsJsonObject();
                    break;
                }
            }
            if (detail == null) {
                returnToProducts();
                return;
            }
        }
        if (page == Page.ORDERS && section == Section.ORDER && detail != null) {
            int order = number(detail, "id");
            detail = null;
            for (var entry : array(data, "orders")) {
                if (number(entry.getAsJsonObject(), "id") == order) {
                    detail = entry.getAsJsonObject();
                    break;
                }
            }
            if (detail == null) {
                section = Section.CONTAINERS;
            }
        }
        if (!automatic) {
            feedback("", false);
            layout();
            return;
        }
        int focus = fields.indexOf(getFocused());
        int cursor = focus < 0 ? 0 : fields.get(focus).getCursorPosition();
        layout();
        if (focus >= 0 && focus < fields.size()) {
            var field = fields.get(focus);
            setFocused(field);
            field.setCursorPosition(cursor);
            field.setHighlightPos(cursor);
        }
    }

    private void send(String path, JsonObject payload, Consumer<JsonObject> success) {
        var session = office.session();
        if (practice != null || busy || session == null) {
            return;
        }
        requestGeneration++;
        var api = session.api();
        busy = true;
        feedback("Связь с конторой…", false);
        layout();
        OfficeClient.onClient(minecraft, api.post(path, payload), (response, failure) -> {
            busy = false;
            if (session != office.session()) {
                return;
            }
            if (failure != null) {
                office.validateSession(session, failure);
                String message = path.equals("account/role") && OfficeApi.cause(failure) instanceof OfficeApi.Failure responseError
                        && responseError.status == 404 ? "Обновите службу АТС для смены роли." : OfficeApi.message(failure);
                feedback(message, true);
                if (visible()) {
                    layout();
                } else {
                    OfficeClient.notice(minecraft, status);
                }
            } else {
                feedback("Запись обновлена.", false);
                if (visible() || page == Page.CART || page == Page.REGISTER || page == Page.CREATE_ORGANIZATION
                        || path.equals("account/role")) {
                    success.accept(response);
                } else {
                    OfficeClient.notice(minecraft, "Запись обновлена.");
                }
            }
        });
    }

    private boolean visible() {
        return minecraft.gui.screen() == this;
    }

    private void feedback(String message, boolean failed) {
        status = message;
        error = failed;
    }

    private void list(int start, int end) {
        listTop = start;
        listBottom = Math.max(start + ROW_HEIGHT, end);
    }

    private int pageRows() {
        return companyGrid == null ? Math.max(1, (listBottom - listTop) / ROW_HEIGHT) : companyGrid.visibleRows();
    }

    private int maxScroll() {
        return Math.max(0, contentRows() - pageRows());
    }

    private int contentRows() {
        return companyGrid == null ? rows.size() : Math.ceilDiv(companies.size(), companyGrid.columns());
    }

    private void refreshRowButtons() {
        for (var widget : rowButtons) {
            removeWidget(widget);
        }
        rowButtons.clear();
        scroll = Math.clamp(scroll, 0, maxScroll());
        if (listTop == 0) {
            return;
        }
        if (companyGrid != null) {
            int columns = companyGrid.columns();
            for (int i = scroll * columns; i < Math.min(companies.size(), (scroll + pageRows()) * columns); i++) {
                var company = companies.get(i);
                var tile = guided(new CompanyTile(font, companyGrid.tileX(i), companyGrid.tileY(i, scroll), companyGrid.tileSize(),
                        company, controlAction(Cue.COMPANY, () -> openCatalog(company))), Cue.COMPANY);
                tile.active = !busy;
                rowButtons.add(addRenderableWidget(tile));
            }
            return;
        }
        for (int i = scroll; i < Math.min(rows.size(), scroll + pageRows()); i++) {
            var row = rows.get(i);
            int rowY = listTop + (i - scroll) * ROW_HEIGHT;
            int edge = right - 10;
            if (row.primary() != null) {
                edge = rowAction(row.primary(), edge, rowY, true);
            }
            if (row.secondary() != null) {
                rowAction(row.secondary(), edge - 4, rowY, false);
            }
        }
    }

    private int rowAction(Action action, int edge, int rowY, boolean primary) {
        int space = Math.max(22, font.width(action.label()) + 15);
        var widget = button(edge - space, rowY + 8, space, action.label(), primary, action.tooltip(), action.run(), action.cue());
        widget.active = action.run() != null && !busy;
        rowButtons.add(widget);
        return edge - space;
    }

    private int actionsWidth(Row row) {
        int a = row.primary() == null ? 0 : Math.max(22, font.width(row.primary().label()) + 15) + 4;
        int b = row.secondary() == null ? 0 : Math.max(22, font.width(row.secondary().label()) + 15) + 4;
        return a + b;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        if (practice != null) {
            return true;
        }
        if (listTop != 0 && mouseX >= left && mouseX < right && mouseY >= listTop && mouseY < listBottom
                && vertical != 0 && maxScroll() > 0) {
            scroll = Math.clamp(scroll - (int) Math.copySign(Math.max(1, Math.abs(vertical)), vertical),
                    0, maxScroll());
            refreshRowButtons();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical);
    }

    @Override
    public boolean keyPressed(KeyEvent key) {
        if (practice != null) {
            return super.keyPressed(key);
        }
        if (page == Page.LOGIN && key.key() == InputConstants.KEY_RETURN && getFocused() instanceof EditBox) {
            signIn();
            return true;
        }
        if (page == Page.CATALOG && section == Section.CATALOG_PRODUCT && key.key() == InputConstants.KEY_RETURN
                && getFocused() instanceof EditBox) {
            addCatalogQuantity();
            return true;
        }
        if (listTop != 0 && maxScroll() > 0 && (key.key() == InputConstants.KEY_PAGEUP
                || key.key() == InputConstants.KEY_PAGEDOWN)) {
            scroll = Math.clamp(scroll + (key.key() == InputConstants.KEY_PAGEUP ? -pageRows() : pageRows()), 0, maxScroll());
            refreshRowButtons();
            return true;
        }
        return super.keyPressed(key);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        drawFrame(g);
        if (page == Page.ANALYTICS && data != null) {
            drawAnalytics(g, mouseX, mouseY);
        }
        if (panel != null) {
            g.fill(panel.left(), panel.top(), panel.right(), panel.bottom(), color(CARD));
            g.outline(panel.left(), panel.top(), panel.right() - panel.left(), panel.bottom() - panel.top(), color(PANEL_BORDER));
        }
        for (var label : labels) {
            g.text(font, trim(label.text(), right - label.x()), label.x(), label.y(), color(label.color()), false);
        }
        for (var field : fields) {
            int fx = field.getX() - 3;
            int fy = field.getY();
            int fw = field.getWidth() + 6;
            g.fill(fx, fy, fx + fw, fy + 19, color(field.isFocused() ? FIELD_FOCUS : FIELD));
            g.outline(fx, fy, fw, 19, color(field.isFocused() ? FIELD_ACTIVE_BORDER : FIELD_BORDER));
        }
        drawRows(g, mouseX, mouseY);
        if (!purchaseIcon.isEmpty()) {
            g.item(purchaseIcon, left, top + 24);
            if (mouseX >= left && mouseX < left + 16 && mouseY >= top + 24 && mouseY < top + 40) {
                drawTooltip(g, purchaseTooltip, mouseX, mouseY);
            }
        }
        g.horizontalLine(left, right - 1, y + h - 22, color(RULE));
        String footer = practice == null ? status : "Практика " + practice.audience() + " · учебные данные";
        if (footer.isEmpty() && page == Page.WAREHOUSE && office.warehouseMode()) {
            footer = "Наведите прицел на контейнер и нажмите «" + office.warehouseKey() + "»";
        }
        int footerWidth = right - left - (practice != null ? 99 : hasRoleControl() ? ROLE_BUTTON_WIDTH + 6 : 2);
        g.text(font, trim(footer, footerWidth), left, y + h - 17,
                color(error ? ERROR : MUTED), false);
        if (busy) {
            int bar = Math.max(10, (right - left) / 6);
            int movement = (int) ((System.nanoTime() - openedAt) / 9_000_000L % ((right - left - bar) * 2L));
            movement = Math.min(movement, (right - left - bar) * 2 - movement);
            g.fill(left + movement, y + h - 23, left + movement + bar, y + h - 21, BRASS);
        }
        super.extractRenderState(g, mouseX, mouseY, delta);
        drawTabTransition(g);
        if (practice != null && practiceTarget != null) {
            practice.draw(g, font, width, height, practiceTarget);
        }
    }

    private void drawTabTransition(GuiGraphicsExtractor graphics) {
        if (tabTransitionStart == 0) {
            return;
        }
        float progress = Math.clamp((float) (System.nanoTime() - tabTransitionStart) / TAB_TRANSITION_NANOS, 0, 1);
        if (progress >= 1) {
            tabTransitionStart = 0;
            return;
        }
        int start = frame.heading() ? y + 46 : top - 2;
        float opacity = 0.72f * (1 - smoothStep(progress));
        int upper = ARGB.srgbLerp((float) (start - y - 31) / (h - 35), color(PAPER_TOP), color(PAPER_BOTTOM));
        graphics.fillGradient(left - 2, start, right + 1, bottom,
                ARGB.multiplyAlpha(upper, opacity), ARGB.multiplyAlpha(color(PAPER_BOTTOM), opacity));
    }

    private static float smoothStep(float progress) {
        return progress * progress * (3 - 2 * progress);
    }

    private void drawFrame(GuiGraphicsExtractor g) {
        g.fill(0, 0, width, height, color(BACKDROP));
        g.fill(x + 4, y + 6, x + w + 4, y + h + 6, 0x870b0705);
        g.fill(x, y, x + w, y + h, WOOD);
        g.outline(x + 1, y + 1, w - 2, h - 2, 0xff937146);
        g.fillGradient(x + 4, y + 31, x + w - 4, y + h - 4, color(PAPER_TOP), color(PAPER_BOTTOM));
        if (frame.rail() > 0) {
            g.fillGradient(x + 4, y + 31, x + frame.rail(), y + h - 4, 0xff51382a, 0xff35251d);
            g.verticalLine(x + frame.rail(), y + 31, y + h - 5, 0xffb99867);
        }
        g.horizontalLine(x + 4, x + w - 5, y + 30, BRASS);
        g.blit(RenderPipelines.GUI_TEXTURED, LOGO, x + 12, y + 5, 0, 0, HEADER_LOGO_SIZE, HEADER_LOGO_SIZE,
                LOGO_IMAGE_SIZE, LOGO_IMAGE_SIZE, LOGO_IMAGE_SIZE, LOGO_IMAGE_SIZE);
        int titleStart = x + 44;
        String header = frame.heading() ? "Торговая контора" : screenTitle();
        int textEnd = practice == null ? themeButtonX() - 7 : right;
        if (hasOfficeNavigation()) {
            int nicknameEnd = practice == null ? textEnd : (syncVisibleSection() ? refreshButtonX() : helpButtonX()) - 7;
            int titleSpace = Math.min(90, font.width(header));
            int nameSpace = Math.min(115, nicknameEnd - titleStart - titleSpace - 8);
            String name = trim(office.session().name(), nameSpace);
            if (!name.isEmpty()) {
                g.text(font, name, nicknameEnd - font.width(name), y + 12, LIGHT, false);
            }
            textEnd = nicknameEnd - (name.isEmpty() ? 0 : font.width(name) + 8);
        }
        g.text(font, trim(header, textEnd - titleStart), titleStart, y + 12, LIGHT, false);
        if (frame.heading()) {
            var title = Component.literal(trim(screenTitle(), right - left)).withStyle(style -> style.withBold(true));
            g.text(font, title, left, y + 49, color(INK), false);
            g.horizontalLine(left, right - 1, y + 64, color(HEADING_RULE));
        }
    }

    private String screenTitle() {
        return switch (page) {
            case LOGIN -> switch (authForm) {
                case LOGIN -> "Вход в контору";
                case REGISTER -> "Регистрация";
                case LINK -> "Регистрация с ключом";
            };
            case CATALOG -> section == Section.CATALOG_PRODUCT ? "Покупка товара" : "Ассортимент";
            case ORDERS -> section == Section.ORDER ? "Сведения о заказе" : "Заказы";
            case PURCHASES -> switch (section) {
                case PICK_ITEM, NEW_PURCHASE -> "Заявка на закупку";
                case PURCHASE -> "Предложение о покупке";
                case SUPPLY -> "Поставка по заявке";
                case CLOSE_PURCHASE -> "Закрытие заявки";
                default -> "Закупки";
            };
            case WAREHOUSE -> section == Section.CONTAINER_STOCK ? "Содержимое контейнера" : "Склад";
            case ADMIN -> switch (section) {
                case PICK_ITEM, EDIT_PRODUCT, PRODUCT_CATEGORY -> "Карточка товара";
                case WAREHOUSES -> "Склады предприятия";
                case EDIT_WAREHOUSE, WAREHOUSE_OWNER -> "Настройка склада";
                case ACCOUNTS, EDIT_ACCOUNT, KEY -> "Доступ к конторе";
                default -> "Управление предприятием";
            };
            default -> page.label;
        };
    }

    private void drawRows(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        if (listTop == 0) {
            return;
        }
        if (contentRows() == 0) {
            if (!busy && !error) {
                String empty = switch (page) {
                    case CART -> "Корзина пуста";
                    case CATALOG -> value("search", "").isBlank() ? "Здесь пока нет товаров" : "По этому запросу ничего не найдено";
                    case ORGANIZATIONS -> value("companySearch", "").isBlank()
                            ? "Организации ещё не созданы" : "По этому запросу ничего не найдено";
                    case REVIEWS -> "У этой конторы ещё нет отзывов";
                    case ORDERS -> "Заказов пока нет";
                    case STATISTICS -> value("statisticSearch", "").isBlank()
                            ? "Завершённых сделок пока нет" : "Игрок не найден";
                    case PURCHASES -> switch (section) {
                        case PURCHASE -> "Поставок пока нет";
                        case PICK_ITEM -> "По этому запросу ничего не найдено";
                        default -> value("purchaseSearch", "").isBlank() ? "Предложений пока нет" : "По этому запросу ничего не найдено";
                    };
                    case WAREHOUSE -> switch (section) {
                        case CONTAINER_STOCK -> "В последнем снимке нет предметов";
                        case BALANCE -> value("stockSearch", "").isBlank()
                                ? "В ведомости пока нет записей" : "По этому запросу ничего не найдено";
                        default -> "В ведомости пока нет записей";
                    };
                    default -> section == Section.PICK_ITEM ? "По этому запросу ничего не найдено" : "В ведомости пока нет записей";
                };
                g.text(font, empty, (left + right - font.width(empty)) / 2, listTop + 12, color(MUTED), false);
            }
            return;
        }
        if (companyGrid != null) {
            drawScrollBar(g);
            return;
        }
        int end = Math.min(rows.size(), scroll + pageRows());
        for (int i = scroll; i < end; i++) {
            var row = rows.get(i);
            int rowY = listTop + (i - scroll) * ROW_HEIGHT;
            boolean hover = mouseX >= left && mouseX < right - 6 && mouseY >= rowY && mouseY < rowY + 32;
            g.fill(left, rowY, right - 6, rowY + 32, color(hover ? CARD_HOVER : CARD));
            g.outline(left, rowY, right - left - 6, 32, color(hover ? ROW_FOCUS : ROW_BORDER));
            int textX = left + 8;
            if (!row.icon().isEmpty()) {
                g.fill(left + 5, rowY + 5, left + 28, rowY + 27, color(SLOT));
                g.outline(left + 5, rowY + 5, 23, 22, color(SLOT_BORDER));
                g.item(row.icon(), left + 8, rowY + 8);
                textX = left + 34;
            }
            int textWidth = right - 18 - actionsWidth(row) - textX;
            int titleWidth = textWidth;
            String subtitle = row.subtitle();
            var badge = row.badge();
            if (badge != null) {
                int badgeWidth = font.width(badge.label()) + 10;
                if (textWidth >= badgeWidth + 57) {
                    int bx = textX + textWidth - badgeWidth;
                    g.fill(bx, rowY + 4, bx + badgeWidth, rowY + 16, color(badge.tone().paper));
                    g.text(font, badge.label(), bx + 5, rowY + 6, color(badge.tone().ink), false);
                    titleWidth -= badgeWidth + 6;
                } else {
                    subtitle = badge.label() + " · " + subtitle;
                }
            }
            g.text(font, trim(row.title(), titleWidth), textX, rowY + 6, color(INK), false);
            g.text(font, trim(subtitle, textWidth), textX, rowY + 19, color(MUTED), false);
            if (hover && mouseX < right - 10 - actionsWidth(row) && row.tooltip() != null) {
                drawTooltip(g, row.tooltip(), mouseX, mouseY);
            }
        }
        drawScrollBar(g);
    }

    private void drawScrollBar(GuiGraphicsExtractor g) {
        if (maxScroll() > 0) {
            g.fill(right - 3, listTop, right, listBottom - 2, color(SCROLL_TRACK));
            int track = listBottom - listTop - 2;
            int thumb = Math.min(track, Math.max(9, track * pageRows() / contentRows()));
            int offset = (track - thumb) * scroll / maxScroll();
            g.fill(right - 3, listTop + offset, right, listTop + offset + thumb, color(SCROLL_THUMB));
        }
    }

    private void drawTooltip(GuiGraphicsExtractor graphics, String text, int mouseX, int mouseY) {
        int maxWidth = Math.min(280, Math.max(50, width - 32));
        var tooltip = text.lines()
                .flatMap(line -> font.split(Component.literal(line).withStyle(Style::withoutShadow), maxWidth).stream())
                .toList();
        graphics.setTooltipForNextFrame(font, tooltip, mouseX, mouseY);
    }

    private String trim(String value, int space) {
        if (space <= 5) {
            return "";
        }
        if (font.width(value) <= space) {
            return value;
        }
        return font.plainSubstrByWidth(value, space - font.width("…")) + "…";
    }

    private void label(int labelX, int labelY, String text, OfficeColor color) {
        labels.add(new Label(labelX, labelY, text, color));
    }

    private Component hint(String text) {
        var style = EditBox.DEFAULT_HINT_STYLE.withoutShadow();
        if (office.darkTheme()) {
            style = style.withColor(color(MUTED));
        }
        return Component.literal(text).withStyle(style);
    }

    private EditBox field(String key, String initial, int fx, int fy, int width, int length, boolean password,
                          Consumer<String> edited) {
        var box = new EditBox(font, fx + 3, fy, width - 6, 19, Component.literal(fieldLabel(key)));
        box.setMaxLength(length);
        box.setBordered(false);
        box.setTextColor(color(INK));
        box.setTextColorUneditable(color(MUTED));
        box.setTextShadow(false);
        if (password) {
            box.addFormatter((value, offset) -> FormattedCharSequence.forward("•".repeat(value.length()), Style.EMPTY));
        }
        box.setValue(value(key, initial));
        box.setResponder(changed -> {
            draft.put(key, changed);
            if (edited != null) {
                edited.accept(changed);
            }
        });
        fields.add(box);
        return addRenderableWidget(box);
    }

    private LedgerButton button(int bx, int by, int width, String label, boolean primary, String tooltip, Runnable click) {
        return button(bx, by, width, label, primary, tooltip, click, null);
    }

    private LedgerButton button(int bx, int by, int width, String label, boolean primary, String tooltip, Runnable click, Cue cue) {
        var button = new LedgerButton(font, bx, by, width, trim(label, width - 7), primary,
                controlAction(cue, Objects.requireNonNullElse(click, () -> {})));
        if (tooltip != null) {
            button.setTooltip(Tooltip.create(Component.literal(tooltip).withStyle(Style::withoutShadow)));
            button.setTooltipDelay(Duration.ofMillis(230));
        }
        return addRenderableWidget(guided(button, cue));
    }

    private String value(String key, String fallback) {
        return draft.getOrDefault(key, fallback);
    }

    private static JsonArray array(JsonObject data, String key) {
        return data == null || !data.has(key) ? new JsonArray() : data.getAsJsonArray(key);
    }

    private static String string(JsonObject data, String key) {
        return OfficeApi.text(data, key, "");
    }

    private static int number(JsonObject data, String key) {
        return (int) numberLong(data, key);
    }

    private static long numberLong(JsonObject data, String key) {
        var value = data.get(key);
        return value == null || value.isJsonNull() ? 0 : value.getAsLong();
    }

    private static boolean flag(JsonObject data, String key) {
        var value = data.get(key);
        return value != null && !value.isJsonNull() && value.getAsBoolean();
    }

    private static String date(String value) {
        return value.isEmpty() ? "ещё не проводилась" : DATE.format(OffsetDateTime.parse(value));
    }

    private static String price(long amount) {
        return CatalogPrice.money(amount);
    }

    private static String coordinateString(JsonObject container) {
        return number(container, "x") + " / " + number(container, "y") + " / " + number(container, "z");
    }

    private static String orderStatus(String state) {
        return switch (state) {
            case "new" -> "Ожидает принятия";
            case "processing" -> "В работе";
            case "completed" -> "Выдан";
            case "cancelled" -> "Отменён";
            default -> state;
        };
    }

    private static Tone statusTone(String state) {
        return switch (state) {
            case "filled", "completed", "received" -> Tone.POSITIVE;
            case "pending", "new", "processing" -> Tone.WAITING;
            default -> Tone.NEUTRAL;
        };
    }

    private static String roleLabel(String role) {
        return switch (role) {
            case "owner" -> "Директор";
            case "warehouse" -> "Сотрудник склада";
            default -> "Покупатель";
        };
    }

    private static String fieldLabel(String key) {
        return switch (key) {
            case "address" -> "Адрес службы HTTPS";
            case "nickname" -> "Ник Minecraft";
            case "organizationName" -> "Название организации";
            case "companySearch" -> "Поиск организации";
            case "password" -> "Пароль";
            case "token" -> "Ключ доступа";
            case "search" -> "Поиск";
            case "statisticSearch" -> "Поиск игрока";
            case "stockSearch" -> "Поиск по названию блока или предмета";
            case "components" -> "Компоненты Minecraft";
            case "item" -> "Игровой идентификатор";
            case "price" -> "Цена";
            case "stack_price" -> "Цена за стак";
            case "shulker_price" -> "Цена за шалкер";
            case "description" -> "Описание";
            case "reviewComment" -> "Комментарий к отзыву";
            default -> "Название";
        };
    }

    private static String containerIcon(String kind) {
        return "minecraft:" + switch (kind) {
            case "double_chest" -> "chest";
            case "double_trapped_chest" -> "trapped_chest";
            default -> kind;
        };
    }

    private ItemStack item(JsonObject row) {
        return practice == null ? SurvivalItems.stack(row, minecraft.level.registryAccess()) : item(string(row, "item"));
    }

    private static ItemStack item(String id) {
        return SurvivalItems.base(id);
    }

    private static int stackSize(JsonObject row, ItemStack stack) {
        if (row != null) {
            for (String key : List.of("stack_size", "max_stack", "maxStack")) {
                if (row.has(key)) {
                    return number(row, key);
                }
            }
        }
        return stack.getMaxStackSize();
    }

    private static String variantName(JsonObject row, ItemStack stack) {
        for (String key : List.of("display_name", "displayName")) {
            String recorded = string(row, key);
            if (!recorded.isEmpty()) {
                return recorded;
            }
        }
        return stack.isEmpty() ? string(row, "item") : stack.getHoverName().getString();
    }

    private String itemDetails(ItemStack stack) {
        if (stack.isEmpty() || stack.getComponentsPatch().isEmpty()) {
            return "";
        }
        var tooltip = stack.getTooltipLines(Item.TooltipContext.of(minecraft.level), minecraft.player, TooltipFlag.NORMAL);
        var details = new StringBuilder();
        for (int i = 1; i < tooltip.size() && i <= 5; i++) {
            String line = tooltip.get(i).getString().strip();
            if (!line.isEmpty()) {
                details.append('\n').append(WarehouseCapture.displayName(line));
            }
        }
        return details.toString();
    }

    private enum Tone {
        NEUTRAL(BADGE_NEUTRAL, BADGE_NEUTRAL_INK), POSITIVE(BADGE_POSITIVE, BADGE_POSITIVE_INK),
        WAITING(BADGE_WAITING, BADGE_WAITING_INK);

        final OfficeColor paper;
        final OfficeColor ink;

        Tone(OfficeColor paper, OfficeColor ink) {
            this.paper = paper;
            this.ink = ink;
        }
    }

    private record Badge(String label, Tone tone) {}

    private record Row(String title, String subtitle, ItemStack icon, String tooltip, Action primary, Action secondary,
                       Badge badge) {
        Row(String title, String subtitle, ItemStack icon, String tooltip, Action primary, Action secondary) {
            this(title, subtitle, icon, tooltip, primary, secondary, null);
        }
    }
    private record Action(String label, String tooltip, Runnable run, Cue cue) {
        Action(String label, String tooltip, Runnable run) {
            this(label, tooltip, run, null);
        }
    }
    private record Label(int x, int y, String text, OfficeColor color) {}
    private record ReviewSource(String kind, int id, String company) {}
    private record Panel(int left, int top, int right, int bottom) {}

    private record Frame(int x, int y, int width, int height, int left, int right, int top, int bottom, int rail,
                         boolean heading) {
        static Frame fit(int screenWidth, int screenHeight, boolean navigation) {
            int width = Math.min(700, screenWidth - 12);
            int height = Math.min(456, screenHeight - 12);
            int x = (screenWidth - width) / 2;
            int y = (screenHeight - height) / 2;
            int rail = navigation && width >= 536 && height >= 250 ? 118 : 0;
            boolean heading = rail > 0 && height >= 300;
            int left = x + (rail == 0 ? 13 : rail + 15);
            int contentTop = !navigation ? 38 : rail == 0 ? 59 : heading ? 76 : 43;
            return new Frame(x, y, width, height, left, x + width - 14, y + contentTop, y + height - 26,
                    rail, heading);
        }
    }

    private record CompanyGrid(int left, int top, int tileSize, int columns, int visibleRows) {
        private static final int GAP = 9;

        static CompanyGrid fit(int left, int top, int right, int bottom) {
            int width = Math.max(1, right - left - 7);
            int height = Math.max(1, bottom - top);
            int columns = Math.max(1, (width + GAP) / (104 + GAP));
            int size = Math.min(Math.min(119, height), (width - (columns - 1) * GAP) / columns);
            int gridWidth = size * columns + GAP * (columns - 1);
            return new CompanyGrid(left + (width - gridWidth) / 2, top, size, columns,
                    Math.max(1, (height + GAP) / (size + GAP)));
        }

        int tileX(int index) {
            return left + index % columns * (tileSize + GAP);
        }

        int tileY(int index, int scroll) {
            return top + (index / columns - scroll) * (tileSize + GAP);
        }
    }

    private final class CompanyTile extends Button {
        private final Font font;
        private final OfficeClient.Organization company;
        private final ItemStack icon = new ItemStack(Items.LECTERN);
        private final Hover hover = new Hover();

        CompanyTile(Font font, int x, int y, int size, OfficeClient.Organization company, Runnable open) {
            super(x, y, size, size, Component.literal(company.name() + " · " + company.ownerLabel() + " · " + company.ratingLabel()),
                    ignored -> open.run(), DEFAULT_NARRATION);
            this.font = font;
            this.company = company;
            setTooltip(Tooltip.create(getMessage().copy().withStyle(Style::withoutShadow)));
            setTooltipDelay(Duration.ofMillis(380));
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            int x = getX();
            int y = getY();
            int size = getWidth();
            float highlight = hover.update(active && isHoveredOrFocused(), System.nanoTime());
            g.fill(x + 2, y + 2, x + size + 2, y + size + 2, ARGB.srgbLerp(highlight, 0x38734b29, 0x58734b29));
            g.fillGradient(x, y, x + size, y + size, ARGB.srgbLerp(highlight, color(CARD), color(TILE_TOP_HOVER)),
                    ARGB.srgbLerp(highlight, color(TILE_BOTTOM), color(TILE_BOTTOM_HOVER)));
            g.outline(x, y, size, size, ARGB.srgbLerp(highlight, color(TILE_BORDER), color(TILE_FOCUS)));
            g.outline(x + 4, y + 4, size - 8, size - 8, ARGB.srgbLerp(highlight, color(TILE_INSET), color(TILE_INSET_HOVER)));
            int iconSize = size >= 90 ? 28 : 18;
            int iconX = x + (size - iconSize) / 2;
            int iconY = y + Math.max(8, (size - 62) / 2 - 2);
            g.fill(iconX - 5, iconY - 5, iconX + iconSize + 5, iconY + iconSize + 5, color(TILE_ICON));
            g.outline(iconX - 5, iconY - 5, iconSize + 10, iconSize + 10, color(TILE_ICON_BORDER));
            var pose = g.pose();
            pose.pushMatrix();
            pose.translate(iconX, iconY).scale(iconSize / 16f);
            g.item(icon, 0, 0);
            pose.popMatrix();
            g.text(font, "›", x + size - 15, y + 10, ARGB.srgbLerp(highlight, color(MUTED), color(INK)), false);
            centered(g, company.name(), y + size - 43, color(INK));
            centered(g, company.owner().isEmpty() ? "Ник не указан" : company.owner(), y + size - 30, color(MUTED));
            centered(g, company.ratingLabel(), y + size - 17, color(MUTED));
        }

        private void centered(GuiGraphicsExtractor g, String value, int y, int color) {
            int space = getWidth() - 18;
            if (font.width(value) > space) {
                value = font.plainSubstrByWidth(value, space - font.width("…")) + "…";
            }
            g.text(font, value, getX() + (getWidth() - font.width(value)) / 2, y, color, false);
        }
    }

    private final class NavigationButton extends Button {
        private final Font font;
        private final boolean rail;
        private final String label;
        private final ItemStack icon;
        private final boolean selected;
        private final Hover hover = new Hover();

        NavigationButton(Font font, int x, int y, int width, boolean rail, String label, Item icon, boolean selected,
                         Runnable click) {
            super(x, y, width, rail ? 23 : 19, Component.literal(label), ignored -> click.run(), DEFAULT_NARRATION);
            this.font = font;
            this.rail = rail;
            this.label = label;
            this.icon = rail ? new ItemStack(icon) : ItemStack.EMPTY;
            this.selected = selected;
            setTooltip(Tooltip.create(getMessage().copy().withStyle(Style::withoutShadow)));
            setTooltipDelay(Duration.ofMillis(380));
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            int px = getX();
            int py = getY();
            int width = getWidth();
            int height = getHeight();
            float highlight = hover.update(active && isHoveredOrFocused(), System.nanoTime());
            if (rail) {
                if (selected) {
                    g.fill(px, py, px + width, py + height, ARGB.srgbLerp(highlight, 0xff715031, 0xff805a36));
                    g.outline(px, py, width, height, 0xffa77e4c);
                    g.fill(px, py, px + 2, py + height, 0xffd9b17a);
                } else if (highlight > 0) {
                    g.fill(px, py, px + width, py + height, ARGB.multiplyAlpha(0xff5d422f, highlight));
                    g.outline(px, py, width, height, ARGB.multiplyAlpha(0xff876748, highlight));
                }
                g.item(icon, px + 7, py + 4);
            } else {
                int fill = selected ? ARGB.srgbLerp(highlight, 0xff67472e, 0xff755337)
                        : ARGB.srgbLerp(highlight, color(TAB), color(TAB_HOVER));
                g.fill(px, py, px + width, py + height, fill);
                g.outline(px, py, width, height, selected ? 0xff9d7747 : color(TAB_BORDER));
            }
            int room = width - (rail ? 31 : 7);
            String title = font.width(label) <= room ? label : font.plainSubstrByWidth(label, Math.max(0, room - font.width("…"))) + "…";
            int textX = rail ? px + 28 : px + (width - font.width(title)) / 2;
            g.text(font, title, textX, py + (height - font.lineHeight) / 2, rail || selected ? LIGHT : color(INK), false);
        }
    }

    private static final class LogoutButton extends Button {
        private final Font font;
        private final Hover hover = new Hover();

        LogoutButton(Font font, int x, int y, Runnable click) {
            super(x, y, 42, 18, Component.literal("Выход"), ignored -> click.run(), DEFAULT_NARRATION);
            this.font = font;
            setTooltip(Tooltip.create(Component.literal("Выйти из учётной записи АТС").withStyle(Style::withoutShadow)));
            setTooltipDelay(Duration.ofMillis(230));
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            float highlight = hover.update(active && isHoveredOrFocused(), System.nanoTime());
            g.outline(getX(), getY(), getWidth(), getHeight(), ARGB.srgbLerp(highlight, 0xff90653b, LIGHT));
            g.text(font, getMessage(), getX() + (getWidth() - font.width(getMessage())) / 2,
                    getY() + 5, ARGB.srgbLerp(highlight, BRASS, LIGHT), false);
        }
    }

    private static final class HelpButton extends Button {
        private final Font font;
        private final Hover hover = new Hover();

        HelpButton(Font font, int x, int y, String audience, Runnable click) {
            super(x, y, 19, 19, Component.literal("Повторить обучение " + audience), ignored -> click.run(), DEFAULT_NARRATION);
            this.font = font;
            setTooltip(Tooltip.create(getMessage().copy().withStyle(Style::withoutShadow)));
            setTooltipDelay(Duration.ofMillis(230));
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            int cx = getX() + 9;
            int cy = getY() + 9;
            float highlight = hover.update(active && isHoveredOrFocused(), System.nanoTime());
            circle(g, cx, cy, 9, ARGB.srgbLerp(highlight, BRASS, LIGHT));
            circle(g, cx, cy, 8, ARGB.srgbLerp(highlight, 0xff593822, 0xff805333));
            g.text(font, "?", cx - font.width("?") / 2, cy - 4, active ? LIGHT : BRASS, false);
        }

        private static void circle(GuiGraphicsExtractor graphics, int x, int y, int radius, int color) {
            for (int dy = -radius; dy <= radius; dy++) {
                int dx = (int) Math.sqrt(radius * radius - dy * dy);
                graphics.fill(x - dx, y + dy, x + dx + 1, y + dy + 1, color);
            }
        }
    }

    private static final class RefreshButton extends Button {
        private final Font font;
        private final Hover hover = new Hover();

        RefreshButton(Font font, int x, int y, Runnable click) {
            super(x, y, REFRESH_WIDTH, 19, Component.literal("Обновить"), ignored -> click.run(), DEFAULT_NARRATION);
            this.font = font;
            setTooltip(Tooltip.create(Component.literal("Обновить текущий раздел").withStyle(Style::withoutShadow)));
            setTooltipDelay(Duration.ofMillis(230));
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            float highlight = hover.update(active && isHoveredOrFocused(), System.nanoTime());
            int x = getX();
            int y = getY();
            int fill = active ? ARGB.srgbLerp(highlight, BRASS, 0xffe6bc81) : 0xff4c3627;
            graphics.fill(x, y, x + getWidth(), y + getHeight(), fill);
            graphics.outline(x, y, getWidth(), getHeight(), ARGB.srgbLerp(highlight, 0xffac8250, LIGHT));
            graphics.text(font, getMessage(), x + (getWidth() - font.width(getMessage())) / 2,
                    y + (getHeight() - font.lineHeight) / 2, active ? WOOD : LIGHT, false);
        }
    }

    private static final class ThemeButton extends Button {
        private final boolean dark;
        private final Hover hover = new Hover();

        ThemeButton(int x, int y, boolean dark, Runnable click) {
            super(x, y, THEME_WIDTH, 18, Component.literal(dark ? "Включить светлую тему" : "Включить тёмную тему"),
                    ignored -> click.run(), DEFAULT_NARRATION);
            this.dark = dark;
            setTooltip(Tooltip.create(getMessage().copy().withStyle(Style::withoutShadow)));
            setTooltipDelay(Duration.ofMillis(230));
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            float highlight = hover.update(active && isHoveredOrFocused(), System.nanoTime());
            int color = ARGB.srgbLerp(highlight, BRASS, LIGHT);
            if (highlight > 0) {
                g.outline(getX(), getY(), getWidth(), getHeight(), ARGB.multiplyAlpha(BRASS, highlight));
            }
            int x = getX() + 9;
            int y = getY() + 9;
            if (dark) {
                HelpButton.circle(g, x, y, 3, color);
                g.fill(x - 1, y - 6, x + 1, y - 4, color);
                g.fill(x - 1, y + 5, x + 1, y + 7, color);
                g.fill(x - 6, y, x - 4, y + 1, color);
                g.fill(x + 5, y, x + 7, y + 1, color);
                g.fill(x - 5, y - 5, x - 4, y - 4, color);
                g.fill(x + 4, y - 5, x + 5, y - 4, color);
                g.fill(x - 5, y + 4, x - 4, y + 5, color);
                g.fill(x + 4, y + 4, x + 5, y + 5, color);
            } else {
                HelpButton.circle(g, x, y, 5, color);
                HelpButton.circle(g, x + 3, y - 2, 4, WOOD);
            }
        }
    }

    private final class LedgerButton extends Button {
        private final Font font;
        private final boolean primary;
        private final Hover hover = new Hover();

        LedgerButton(Font font, int x, int y, int width, String title, boolean primary, Runnable click) {
            super(x, y, width, 19, Component.literal(title), ignored -> click.run(), DEFAULT_NARRATION);
            this.font = font;
            this.primary = primary;
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            float highlight = hover.update(active && isHoveredOrFocused(), System.nanoTime());
            int normal = primary ? 0xff65442c : color(BUTTON);
            int highlighted = primary ? 0xff8a5e38 : color(BUTTON_HOVER);
            int fill = active ? ARGB.srgbLerp(highlight, normal, highlighted) : color(BUTTON_OFF);
            int bx = getX();
            int by = getY();
            g.fill(bx, by, bx + getWidth(), by + getHeight(), fill);
            g.outline(bx, by, getWidth(), getHeight(), primary && active ? 0xffaa8150 : color(BUTTON_BORDER));
            int text = !active ? color(MUTED) : primary ? LIGHT : color(INK);
            g.text(font, getMessage(), bx + (getWidth() - font.width(getMessage())) / 2, by + 6, text, false);
        }
    }

    private static final class Hover {
        private static final float DURATION_NANOS = 125_000_000f;
        private long lastFrame;
        private float amount;

        float update(boolean highlighted, long now) {
            float step = lastFrame == 0 ? 0 : Math.min(1, (now - lastFrame) / DURATION_NANOS);
            lastFrame = now;
            amount = Math.clamp(amount + (highlighted ? step : -step), 0, 1);
            return smoothStep(amount);
        }
    }

    private static final class RoleWelcome extends Screen {
        private static final long DISPLAY_NANOS = Duration.ofMillis(1800).toNanos();
        private static final long FADE_IN_NANOS = Duration.ofMillis(320).toNanos();
        private static final long FADE_OUT_NANOS = Duration.ofMillis(170).toNanos();
        private static final int[][] SPINNER = {{0, -6}, {4, -4}, {6, 0}, {4, 4}, {0, 6}, {-4, 4}, {-6, 0}, {-4, -4}};
        private static final String STATUS = "Синхронизация с сервером…";
        private final long started = System.nanoTime();
        private final boolean darkTheme;
        private final Supplier<OfficeScreen> destination;

        RoleWelcome(boolean director, boolean darkTheme, Supplier<OfficeScreen> destination) {
            super(Component.literal(director ? "Приветствуем вас, директор!" : "Приветствуем вас, покупатель!"));
            this.darkTheme = darkTheme;
            this.destination = destination;
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        public void tick() {
            if (System.nanoTime() - started >= DISPLAY_NANOS) {
                onClose();
            }
        }

        @Override
        public void onClose() {
            if (minecraft.gui.screen() == this) {
                minecraft.gui.setScreen(destination.get());
            }
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            long elapsed = System.nanoTime() - started;
            float opacity = welcomeOpacity(elapsed);
            int panelWidth = Math.min(364, width - 24);
            int x = (width - panelWidth) / 2;
            int y = (height - 126) / 2;
            int center = width / 2;
            graphics.fill(0, 0, width, height, BACKDROP.forTheme(darkTheme));
            graphics.fill(x + 3, y + 4, x + panelWidth + 3, y + 130, 0x870b0705);
            graphics.fillGradient(x, y, x + panelWidth, y + 126, PAPER_TOP.forTheme(darkTheme), PAPER_BOTTOM.forTheme(darkTheme));
            graphics.outline(x, y, panelWidth, 126, BRASS);
            graphics.outline(x + 4, y + 4, panelWidth - 8, 118, PANEL_BORDER.forTheme(darkTheme));
            graphics.blit(RenderPipelines.GUI_TEXTURED, LOGO, center - 16, y + 13, 0, 0, 32, 32,
                    LOGO_IMAGE_SIZE, LOGO_IMAGE_SIZE, LOGO_IMAGE_SIZE, LOGO_IMAGE_SIZE);

            var greeting = font.split(getTitle().copy().withStyle(style -> style.withBold(true)), panelWidth - 24);
            int greetingY = y + 63 - greeting.size() * font.lineHeight / 2 + Math.round(3 * (1 - opacity));
            int greetingColor = ARGB.multiplyAlpha(INK.forTheme(darkTheme), opacity);
            for (var line : greeting) {
                graphics.text(font, line, center - font.width(line) / 2, greetingY, greetingColor, false);
                greetingY += font.lineHeight;
            }

            graphics.horizontalLine(x + 13, x + panelWidth - 14, y + 87, RULE.forTheme(darkTheme));
            int statusX = center - (font.width(STATUS) + 18) / 2 + 18;
            int statusY = y + 102;
            int phase = (int) (elapsed / 85_000_000L) % SPINNER.length;
            for (int i = 0; i < SPINNER.length; i++) {
                int distance = (phase - i + SPINNER.length) % SPINNER.length;
                float brightness = 1 - 0.1f * distance;
                int pixelX = statusX - 11 + SPINNER[i][0];
                int pixelY = statusY + 4 + SPINNER[i][1];
                int dot = ARGB.multiplyAlpha(CHART_DEALS.forTheme(darkTheme), opacity * brightness);
                graphics.fill(pixelX, pixelY, pixelX + 2, pixelY + 2, dot);
            }
            graphics.text(font, STATUS, statusX, statusY, ARGB.multiplyAlpha(MUTED.forTheme(darkTheme), opacity), false);
        }

        private static float welcomeOpacity(long elapsed) {
            float fadeIn = Math.clamp((float) elapsed / FADE_IN_NANOS, 0, 1);
            float fadeOut = Math.clamp((float) (DISPLAY_NANOS - elapsed) / FADE_OUT_NANOS, 0, 1);
            return smoothStep(Math.min(fadeIn, fadeOut));
        }
    }
}
