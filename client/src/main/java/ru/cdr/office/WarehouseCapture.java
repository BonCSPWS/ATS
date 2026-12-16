package ru.cdr.office;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class WarehouseCapture {
    private static final long OPEN_TIMEOUT = Duration.ofSeconds(3).toNanos();
    private static final long SETTLE_TIME = Duration.ofMillis(250).toNanos();
    private static final int COMPONENT_BYTES = 8192;
    private static final Map<Target, Pending> latest = new HashMap<>();
    private static Pending pending;
    private static OpenContainer current;

    private WarehouseCapture() {}

    static void initialize(KeyMapping register) {
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (current != null && current.screen == screen && OfficeClient.INSTANCE.warehouseMode()) {
                installButton(client, current);
            }
            if (screen instanceof AbstractContainerScreen<?> container) {
                ScreenKeyboardEvents.allowKeyPress(screen).register((ignored, event) -> {
                    if (register.matches(event) && current != null && current.screen == container
                            && OfficeClient.INSTANCE.warehouseMode()) {
                        registerOpen(client, current);
                        return false;
                    }
                    return true;
                });
            }
        });
    }

    static void clear() {
        pending = null;
        latest.clear();
        if (current != null && current.button != null) {
            current.button.active = false;
        }
        current = null;
    }

    public static void discardPending() {
        pending = null;
    }

    public static void clicked(BlockHitResult hit) {
        pending = null;
        var client = Minecraft.getInstance();
        var session = OfficeClient.INSTANCE.session();
        if (session == null || !session.employee() || client.player == null || client.player.isSpectator()
                || client.gui.screen() != null) {
            return;
        }
        var target = Target.from(client, hit.getBlockPos());
        if (target != null) {
            pending = new Pending(target, client.getConnection(), System.nanoTime(), session);
        }
    }

    public static void opened(ClientPacketListener connection, ClientboundOpenScreenPacket packet) {
        var client = Minecraft.getInstance();
        var attempt = pending;
        pending = null;
        if (current != null) {
            close(client, current);
        }
        if (attempt == null || attempt.connection() != connection || connection != client.getConnection()
                || attempt.session() != OfficeClient.INSTANCE.session()
                || System.nanoTime() - attempt.started() > OPEN_TIMEOUT
                || packet.getType() != attempt.target().menu()
                || !attempt.target().equals(Target.from(client, attempt.target().position()))
                || !(client.gui.screen() instanceof AbstractContainerScreen<?> screen)
                || screen.getMenu().containerId != packet.getContainerId()) {
            return;
        }
        var title = packet.getTitle();
        String name = title.getContents() instanceof TranslatableContents ? attempt.target().label() : title.getString();
        var opened = new OpenContainer(attempt, screen, name);
        current = opened;
        latest.put(attempt.target(), attempt);
        ScreenEvents.remove(screen).register(ignored -> close(client, opened));
        if (OfficeClient.INSTANCE.warehouseMode()) {
            installButton(client, opened);
        }
        OfficeClient.onClient(client, attempt.session().api().get("warehouse/registry"), (data, error) -> {
            if (error != null) {
                opened.failed = true;
                OfficeClient.INSTANCE.validateSession(attempt.session(), error);
                if (current == opened) {
                    OfficeClient.notice(client, OfficeApi.message(error));
                }
                return;
            }
            if (attempt.session() != OfficeClient.INSTANCE.session() || attempt.connection() != client.getConnection()) {
                return;
            }
            for (var entry : data.getAsJsonArray("containers")) {
                var registered = entry.getAsJsonObject();
                if (attempt.target().matches(registered)) {
                    opened.registered = registered;
                    opened.revision = registered.get("revision").getAsLong();
                    if (opened.button != null) {
                        opened.button.visible = false;
                    }
                    break;
                }
            }
            sendIfReady(client, opened);
        });
    }

    public static void contents(ClientPacketListener connection, ClientboundContainerSetContentPacket packet) {
        var client = Minecraft.getInstance();
        var opened = active(client, connection, packet.containerId());
        if (opened == null) {
            return;
        }
        int count = opened.target().slotCount();
        var menu = opened.screen.getMenu();
        if (packet.items().size() != count + 36 || menu.slots.size() != count + 36) {
            return;
        }
        for (int i = 0; i < menu.slots.size(); i++) {
            if ((menu.getSlot(i).container == client.player.getInventory()) != (i >= count)) {
                return;
            }
        }
        var slots = new JsonArray(count);
        for (int i = 0; i < count; i++) {
            slots.add(describe(packet.items().get(i), client.level.registryAccess()));
        }
        if (!slots.equals(opened.slots)) {
            opened.slots = slots;
            opened.changedAt = System.nanoTime();
        }
        if (opened.button != null) {
            opened.button.active = true;
        }
    }

    public static void slot(ClientPacketListener connection, ClientboundContainerSetSlotPacket packet) {
        var client = Minecraft.getInstance();
        var opened = active(client, connection, packet.getContainerId());
        int index = packet.getSlot();
        if (opened == null || opened.slots == null || index < 0 || index >= opened.target().slotCount()) {
            return;
        }
        var next = describe(packet.getItem(), client.level.registryAccess());
        if (!next.equals(opened.slots.get(index))) {
            opened.slots.set(index, next);
            opened.changedAt = System.nanoTime();
        }
    }

    private static OpenContainer active(Minecraft client, ClientPacketListener connection, int menuId) {
        var opened = current;
        if (opened == null || client.level == null || client.player == null || opened.closed
                || connection != opened.attempt.connection() || client.gui.screen() != opened.screen
                || menuId != opened.screen.getMenu().containerId || client.player.containerMenu != opened.screen.getMenu()
                || (opened.registered != null && !canScan(opened.registered))) {
            return null;
        }
        return opened;
    }

    static JsonElement describe(ItemStack stack, RegistryAccess registries) {
        if (stack.isEmpty()) {
            return JsonNull.INSTANCE;
        }
        var patch = stack.getComponentsPatch().forget(DataComponentType::isTransient);
        JsonObject components;
        try {
            components = DataComponentPatch.CODEC.encodeStart(RegistryOps.create(JsonOps.INSTANCE, registries), patch)
                    .result().filter(JsonElement::isJsonObject).map(JsonElement::getAsJsonObject).orElse(null);
        } catch (RuntimeException exception) {
            components = null;
        }
        if (components == null || components.toString().getBytes(StandardCharsets.UTF_8).length > COMPONENT_BYTES) {
            components = digestComponents(registries, patch);
        }
        var item = new JsonObject();
        item.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        item.addProperty("quantity", stack.getCount());
        item.addProperty("maxStack", stack.getMaxStackSize());
        item.addProperty("displayName", displayName(stack.getHoverName().getString()));
        item.add("components", components);
        return item;
    }

    static String displayName(String name) {
        String cleaned = name.replaceAll("\\p{Cntrl}", " ").strip();
        return cleaned.substring(0, cleaned.offsetByCodePoints(0, Math.min(80, cleaned.codePointCount(0, cleaned.length()))));
    }

    private static JsonObject digestComponents(RegistryAccess registries, DataComponentPatch patch) {
        var result = new JsonObject();
        var buffer = Unpooled.buffer();
        try {
            DataComponentPatch.STREAM_CODEC.encode(new RegistryFriendlyByteBuf(buffer, registries), patch);
            byte[] fingerprint = MessageDigest.getInstance("SHA-256").digest(ByteBufUtil.getBytes(buffer));
            result.addProperty("$cdr_component_digest", HexFormat.of().formatHex(fingerprint));
        } catch (RuntimeException exception) {
            result.addProperty("$cdr_components_unavailable", true);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        } finally {
            buffer.release();
        }
        return result;
    }

    static void tick(Minecraft client) {
        if (current != null) {
            if (client.gui.screen() != current.screen) {
                close(client, current);
            } else {
                sendIfReady(client, current);
            }
        }
    }

    private static void close(Minecraft client, OpenContainer opened) {
        if (current == opened) {
            current = null;
        }
        if (!opened.closed) {
            opened.closed = true;
            sendIfReady(client, opened);
        }
    }

    private static void sendIfReady(Minecraft client, OpenContainer opened) {
        var attempt = opened.attempt;
        if (opened.inFlight || opened.failed || !canScan(opened.registered) || opened.slots == null
                || latest.get(opened.target()) != attempt || attempt.connection() != client.getConnection()
                || attempt.session() != OfficeClient.INSTANCE.session()
                || (!opened.closed && (opened.saved != null || System.nanoTime() - opened.changedAt < SETTLE_TIME))
                || opened.slots.equals(opened.saved)) {
            return;
        }
        opened.inFlight = true;
        var snapshot = opened.slots.deepCopy();
        var request = scanRequest(attempt.session(), opened.target(), opened.registered, opened.revision, snapshot);
        OfficeClient.onClient(client, request, (result, error) -> {
            opened.inFlight = false;
            if (error != null) {
                opened.failed = true;
            } else {
                opened.saved = snapshot;
                opened.revision = result.get("revision").getAsLong();
            }
            if (latest.get(opened.target()) == attempt) {
                notifyResult(client, attempt.session(), error);
            }
            sendIfReady(client, opened);
        });
    }

    static boolean canScan(JsonObject registration) {
        return registration != null && registration.has("can_scan") && registration.get("can_scan").getAsBoolean();
    }

    static void scan(Minecraft client, OfficeClient.Session session, Target target, JsonObject registered, JsonArray slots) {
        if (!canScan(registered)) {
            return;
        }
        var request = scanRequest(session, target, registered, registered.get("revision").getAsLong(), slots);
        OfficeClient.onClient(client, request, (result, error) -> notifyResult(client, session, error));
    }

    private static CompletableFuture<JsonObject> scanRequest(OfficeClient.Session session, Target target,
                                                             JsonObject registered, long revision, JsonArray slots) {
        var payload = target.json();
        payload.addProperty("id", registered.get("id").getAsString());
        payload.addProperty("revision", revision);
        payload.add("slots", slots);
        return session.api().post("warehouse/scan", payload);
    }

    private static void notifyResult(Minecraft client, OfficeClient.Session session, Throwable error) {
        if (session == OfficeClient.INSTANCE.session()) {
            OfficeClient.notice(client, error == null ? "Остатки сундука обновлены" : OfficeApi.message(error));
            if (error != null) {
                OfficeClient.INSTANCE.validateSession(session, error);
            }
        }
    }

    static void registerTarget(Minecraft client) {
        var session = OfficeClient.INSTANCE.session();
        if (session == null || !session.employee()) {
            OfficeClient.notice(client, "Регистрация доступна сотрудникам склада после входа.");
            return;
        }
        if (!OfficeClient.INSTANCE.warehouseMode()) {
            OfficeClient.notice(client, "Включите режим регистрации на вкладке «Склад».");
            return;
        }
        if (client.hitResult instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK) {
            var target = Target.from(client, block.getBlockPos());
            if (target != null) {
                client.gui.setScreen(OfficeScreen.registration(OfficeClient.INSTANCE, target, target.label(), null));
                return;
            }
        }
        OfficeClient.notice(client, "Наведите прицел на складской сундук, бочку или шалкеровый ящик.");
    }

    private static void installButton(Minecraft client, OpenContainer opened) {
        var screen = opened.screen;
        var button = Button.builder(Component.literal("Учёт АТС").withStyle(Style::withoutShadow),
                        ignored -> registerOpen(client, opened))
                .bounds(screen.width - 80, 4, 76, 17)
                .tooltip(Tooltip.create(Component.literal("Зарегистрировать открытый контейнер в АТС")
                        .withStyle(Style::withoutShadow)))
                .build();
        button.active = opened.slots != null;
        button.visible = opened.registered == null;
        Screens.getWidgets(screen).add(button);
        opened.button = button;
    }

    private static void registerOpen(Minecraft client, OpenContainer opened) {
        if (current != opened || opened.attempt.session() != OfficeClient.INSTANCE.session()
                || client.player == null || opened.screen != client.gui.screen()) {
            return;
        }
        if (opened.registered != null) {
            OfficeClient.notice(client, "Контейнер уже зарегистрирован.");
            return;
        }
        if (opened.slots == null) {
            OfficeClient.notice(client, "Ожидается полное содержимое контейнера.");
            return;
        }
        client.player.closeContainer();
        client.gui.setScreen(OfficeScreen.registration(OfficeClient.INSTANCE, opened.target(), opened.title, opened.slots));
    }

    private record Pending(Target target, ClientPacketListener connection, long started, OfficeClient.Session session) {}

    private static final class OpenContainer {
        final Pending attempt;
        final AbstractContainerScreen<?> screen;
        final String title;
        Button button;
        JsonObject registered;
        JsonArray slots;
        JsonArray saved;
        long changedAt;
        long revision;
        boolean inFlight;
        boolean closed;
        boolean failed;

        OpenContainer(Pending attempt, AbstractContainerScreen<?> screen, String title) {
            this.attempt = attempt;
            this.screen = screen;
            this.title = title;
        }

        Target target() {
            return attempt.target();
        }
    }

    record Target(String server, String dimension, BlockPos position, String kind) {
        static Target from(Minecraft client, BlockPos pos) {
            var level = client.level;
            if (level == null || client.player == null || client.player.isSpectator()
                    || !level.hasChunkAt(pos)) {
                return null;
            }
            var state = level.getBlockState(pos);
            String kind;
            if (state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST)) {
                kind = state.is(Blocks.CHEST) ? "chest" : "trapped_chest";
                ChestType side = state.getValue(ChestBlock.TYPE);
                if (side != ChestType.SINGLE) {
                    var other = pos.relative(ChestBlock.getConnectedDirection(state));
                    if (!level.hasChunkAt(other)) {
                        return null;
                    }
                    var second = level.getBlockState(other);
                    if (!second.is(state.getBlock()) || second.getValue(ChestBlock.TYPE) == ChestType.SINGLE
                            || second.getValue(ChestBlock.TYPE) == side
                            || !other.relative(ChestBlock.getConnectedDirection(second)).equals(pos)) {
                        return null;
                    }
                    pos = pos.compareTo(other) <= 0 ? pos : other;
                    kind = "double_" + kind;
                }
            } else if (state.is(Blocks.BARREL)) {
                kind = "barrel";
            } else if (state.getBlock() instanceof ShulkerBoxBlock) {
                kind = "shulker_box";
            } else {
                return null;
            }
            String server = gameAddress(client);
            return server == null ? null : new Target(server, level.dimension().identifier().toString(), pos.immutable(), kind);
        }

        private static String gameAddress(Minecraft client) {
            var integrated = client.getSingleplayerServer();
            if (integrated != null) {
                return localWorldAddress(integrated.getWorldPath(LevelResource.ROOT));
            }
            var data = client.getCurrentServer();
            return data == null ? null : multiplayerAddress(data.ip);
        }

        static String localWorldAddress(Path worldPath) {
            byte[] identifier = worldPath.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8);
            return "local-world:" + UUID.nameUUIDFromBytes(identifier);
        }

        static String multiplayerAddress(String endpoint) {
            var address = ServerAddress.parseString(endpoint);
            String host = address.getHost().toLowerCase(Locale.ROOT);
            return (host.contains(":") ? "[" + host + "]" : host) + ":" + address.getPort();
        }

        String displayServer() {
            return server.startsWith("local-world:") ? "Одиночный мир" : server;
        }

        int slotCount() {
            return kind.startsWith("double_") ? 54 : 27;
        }

        MenuType<?> menu() {
            return switch (kind) {
                case "shulker_box" -> MenuType.SHULKER_BOX;
                case "double_chest", "double_trapped_chest" -> MenuType.GENERIC_9x6;
                default -> MenuType.GENERIC_9x3;
            };
        }

        String label() {
            return switch (kind) {
                case "double_chest" -> "Двойной сундук";
                case "double_trapped_chest" -> "Двойной сундук-ловушка";
                case "trapped_chest" -> "Сундук-ловушка";
                case "barrel" -> "Бочка";
                case "shulker_box" -> "Шалкеровый ящик";
                default -> "Сундук";
            };
        }

        String coordinates() {
            return position.getX() + " / " + position.getY() + " / " + position.getZ();
        }

        JsonObject json() {
            var data = new JsonObject();
            data.addProperty("server", server);
            data.addProperty("dimension", dimension);
            data.addProperty("x", position.getX());
            data.addProperty("y", position.getY());
            data.addProperty("z", position.getZ());
            data.addProperty("kind", kind);
            return data;
        }

        boolean matches(JsonObject data) {
            return server.equals(data.get("server").getAsString())
                    && dimension.equals(data.get("dimension").getAsString())
                    && position.getX() == data.get("x").getAsInt()
                    && position.getY() == data.get("y").getAsInt()
                    && position.getZ() == data.get("z").getAsInt()
                    && kind.equals(data.get("kind").getAsString());
        }
    }
}
