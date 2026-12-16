package ru.cdr.office;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

public final class OfficeClient implements ClientModInitializer {
    static final String BRAND = "АТС";
    public static final String TITLE = BRAND + " — Торговая контора";
    static final OfficeClient INSTANCE = new OfficeClient();
    private static final Path CONFIG = FabricLoader.getInstance().getConfigDir();
    private static final Path ADDRESS_FILE = CONFIG.resolve("cdr-office-address.txt");
    private static final Path TRUST_FILE = CONFIG.resolve("cdr-office-ca.pem");
    private static final Path THEME_FILE = CONFIG.resolve("cdr-office-theme.txt");
    private static final Path PRACTICE_FILE = CONFIG.resolve("cdr-office-role-practice.txt");

    private final Map<Integer, Cart> carts = new HashMap<>();
    private final Set<String> seenRolePractice = new HashSet<>();
    private Organization catalogOrganization;
    private Session session;
    private String address = "https://localhost:8765";
    private boolean darkTheme;
    private boolean warehouseMode;
    private KeyMapping open;
    private KeyMapping register;

    @Override
    public void onInitializeClient() {
        INSTANCE.initialize();
    }

    private void initialize() {
        var category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("cdr_office", "office"));
        open = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.cdr_office.office",
                InputConstants.KEY_O, category));
        register = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.cdr_office.register",
                InputConstants.KEY_K, category));
        WarehouseCapture.initialize(register);
        try {
            if (Files.exists(ADDRESS_FILE)) {
                address = Files.readString(ADDRESS_FILE).strip();
            }
        } catch (IOException ignored) {
            // Окно входа позволяет указать адрес заново.
        }
        darkTheme = readDarkTheme(THEME_FILE);
        try {
            seenRolePractice.addAll(Files.readAllLines(PRACTICE_FILE));
        } catch (IOException ignored) {
            // Список начинает заполняться после входа.
        }
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            WarehouseCapture.tick(client);
            while (open.consumeClick()) {
                if (client.player != null && client.gui.screen() == null) {
                    show(client, OfficeScreen.homePage(session));
                }
            }
            while (register.consumeClick()) {
                if (client.player != null && client.gui.screen() == null) {
                    WarehouseCapture.registerTarget(client);
                }
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> WarehouseCapture.clear());
    }

    static void show(Minecraft client, OfficeScreen.Page page) {
        client.gui.setScreen(new OfficeScreen(INSTANCE, page));
    }

    static void notice(Minecraft client, String message) {
        if (client.player != null) {
            client.player.sendOverlayMessage(Component.literal(BRAND + " · " + message).withStyle(Style::withoutShadow));
        }
    }

    static <T> void onClient(Minecraft client, CompletableFuture<T> task, BiConsumer<T, Throwable> callback) {
        task.whenComplete((data, error) -> client.execute(() -> callback.accept(data, error)));
    }

    String address() {
        return address;
    }

    Session session() {
        return session;
    }

    boolean darkTheme() {
        return darkTheme;
    }

    private static boolean readDarkTheme(Path path) {
        try {
            return Files.readString(path).strip().equals("dark");
        } catch (IOException ignored) {
            return false;
        }
    }

    boolean toggleTheme(Path path) {
        darkTheme = !darkTheme;
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, darkTheme ? "dark\n" : "light\n");
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    boolean toggleTheme() {
        return toggleTheme(THEME_FILE);
    }

    OfficeClient practiceCopy() {
        var copy = new OfficeClient();
        copy.open = open;
        copy.register = register;
        copy.darkTheme = darkTheme;
        copy.session = new Session(null, session.name(), session.role(), session.organization(), false);
        return copy;
    }

    CompletableFuture<Session> login(String address, String nickname, String password, boolean register,
                                     String key, boolean director) {
        if (!validNickname(nickname)) {
            throw new OfficeApi.Failure(0, "Подключитесь к игре с действительным ником Minecraft.");
        }
        if (password.isEmpty() || (register && (password.codePointCount(0, password.length()) < 6 || password.isBlank()))) {
            throw new OfficeApi.Failure(0, register ? "Придумайте пароль от 6 символов." : "Введите пароль.");
        }
        var api = new OfficeApi(address, TRUST_FILE);
        var form = new JsonObject();
        form.addProperty("login", nickname);
        form.addProperty("password", password);
        if (key != null) {
            if (!key.matches("[A-Za-z0-9_-]{43}")) {
                throw new OfficeApi.Failure(0, "Вставьте ключ, выданный владельцем.");
            }
            form.addProperty("key", key);
        } else if (register && director) {
            form.addProperty("registration_type", "director");
        }
        return api.post(register ? "auth/register" : "auth/login", form).thenApply(account -> {
            boolean newRegistration = register && (!account.has("first_registration")
                    || account.get("first_registration").getAsBoolean());
            return accountSession(api, account, newRegistration);
        });
    }

    private static Session accountSession(OfficeApi api, JsonObject account, boolean firstRegistration) {
        var membership = account.get("organization");
        return new Session(api.withSession(account.get("token").getAsString()), account.get("name").getAsString(),
                account.get("role").getAsString(), membership == null || membership.isJsonNull() ? 0 : membership.getAsInt(),
                firstRegistration);
    }

    void changedRole(JsonObject account) {
        session = accountSession(session.api(), account, false);
        warehouseMode = false;
        WarehouseCapture.clear();
    }

    void recordCatalogVisit(int organization) {
        if (session != null && organization != session.organization()) {
            var payload = new JsonObject();
            payload.addProperty("organization", organization);
            session.api().post("catalog/visit", payload).exceptionally(failure -> null);
        }
    }

    static boolean validNickname(String nickname) {
        return nickname.matches("[A-Za-z0-9_]{3,16}");
    }

    void signedIn(Session selected, String endpoint) {
        session = selected;
        address = endpoint.strip();
        try {
            Files.createDirectories(CONFIG);
            Files.writeString(ADDRESS_FILE, address);
        } catch (IOException ignored) {
            notice(Minecraft.getInstance(), "Адрес конторы не удалось сохранить.");
        }
    }

    boolean startPracticeOnLogin() {
        String identity = String.join("\t", session.role(), session.name().toLowerCase(Locale.ROOT), address);
        boolean firstForRole = seenRolePractice.add(identity);
        if (firstForRole) {
            try {
                Files.createDirectories(CONFIG);
                Files.write(PRACTICE_FILE, seenRolePractice);
            } catch (IOException ignored) {
                // Текущий запуск всё равно запоминает открытый урок.
            }
        }
        return firstForRole || session.firstRegistration();
    }

    void signOut() {
        session = null;
        warehouseMode = false;
        carts.clear();
        catalogOrganization = null;
        WarehouseCapture.clear();
    }

    void logout() {
        var selected = session;
        signOut();
        if (selected != null) {
            selected.api().post("auth/logout", new JsonObject());
        }
    }

    boolean warehouseMode() {
        return session != null && session.employee() && warehouseMode;
    }

    String warehouseKey() {
        return register.getTranslatedKeyMessage().getString();
    }

    String officeKey() {
        return open.getTranslatedKeyMessage().getString();
    }

    void toggleWarehouse() {
        if (session != null && session.employee()) {
            warehouseMode = !warehouseMode;
        }
    }

    void validateSession(Session selected, Throwable error) {
        if (selected == session && OfficeApi.cause(error) instanceof OfficeApi.Failure failure
                && failure.status == 401) {
            signOut();
            var client = Minecraft.getInstance();
            notice(client, failure.getMessage());
            if (client.gui.screen() instanceof OfficeScreen) {
                show(client, OfficeScreen.Page.LOGIN);
            }
        }
    }

    void createdOrganization(Organization organization) {
        session = new Session(session.api(), session.name(), session.role(), organization.id(), session.firstRegistration());
        catalogOrganization = organization;
    }

    Organization catalogOrganization() {
        return catalogOrganization;
    }

    void selectOrganization(Organization organization) {
        catalogOrganization = organization;
    }

    int catalogOrganizationId() {
        return catalogOrganization == null ? 0 : catalogOrganization.id();
    }

    Cart cart() {
        return carts.computeIfAbsent(catalogOrganizationId(), ignored -> new Cart());
    }

    int amount(int id) {
        var line = cart().lines.get(id);
        return line == null ? 0 : line.quantity();
    }

    void changeCart(JsonObject product, int quantity) {
        var cart = cart();
        int id = product.get("id").getAsInt();
        if (quantity <= 0) {
            cart.lines.remove(id);
        } else {
            cart.lines.put(id, new CartLine(product, Math.min(100_000, quantity)));
        }
        cart.requestId = UUID.randomUUID();
    }

    record Session(OfficeApi api, String name, String role, int organization, boolean firstRegistration) {
        boolean employee() {
            return organization > 0 && (role.equals("warehouse") || owner());
        }

        boolean owner() {
            return role.equals("owner");
        }

        boolean needsOrganization() {
            return owner() && organization == 0;
        }
    }

    record Organization(int id, String name, String owner, double rating, int reviewCount) {
        Organization(int id, String name, String owner) {
            this(id, name, owner, 0, 0);
        }

        static Organization from(JsonObject row) {
            var rating = row.get("rating");
            var count = row.get("review_count");
            return new Organization(row.get("id").getAsInt(), row.get("name").getAsString(), OfficeApi.text(row, "owner", ""),
                    rating == null || rating.isJsonNull() ? 0 : rating.getAsDouble(),
                    count == null || count.isJsonNull() ? 0 : count.getAsInt());
        }

        String ownerLabel() {
            return owner.isEmpty() ? "Ник владельца не указан" : "Владелец · " + owner;
        }

        String ratingLabel() {
            return reviewCount == 0 ? "Пока без оценок" : "★ " + String.format(Locale.forLanguageTag("ru"), "%.1f", rating);
        }
    }

    static final class Cart {
        final Map<Integer, CartLine> lines = new LinkedHashMap<>();
        UUID requestId = UUID.randomUUID();

        void placed(UUID sent) {
            if (sent.equals(requestId)) {
                lines.clear();
                requestId = UUID.randomUUID();
            }
        }
    }

    record CartLine(JsonObject product, int quantity) {}
}
