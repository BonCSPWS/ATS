package ru.cdr.office;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SpawnEggItem;
import net.minecraft.world.item.alchemy.Potions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

final class SurvivalItems {
    private static final Set<String> UNOBTAINABLE = Set.of(
            "air", "barrier", "bedrock", "budding_amethyst", "chain_command_block", "chorus_plant", "command_block",
            "command_block_minecart", "debug_stick", "dirt_path", "end_portal_frame", "farmland", "frogspawn", "jigsaw",
            "knowledge_book", "light", "petrified_oak_slab", "player_head", "reinforced_deepslate",
            "repeating_command_block", "spawner", "structure_block", "structure_void", "suspicious_gravel",
            "suspicious_sand", "test_block", "test_instance_block", "trial_spawner", "vault");
    private static final Set<String> WITH_PRESETS = Set.of(
            "enchanted_book", "firework_rocket", "goat_horn", "lingering_potion", "ominous_bottle", "potion",
            "splash_potion", "suspicious_stew", "tipped_arrow");
    private static final Set<String> NEEDS_EXAMPLE = Set.of("filled_map", "firework_star", "written_book");

    private SurvivalItems() {}

    private static boolean obtainable(Identifier id, Item item) {
        return id.getNamespace().equals("minecraft") && item.isEnabled(FeatureFlags.DEFAULT_FLAGS)
                && !(item instanceof SpawnEggItem) && !id.getPath().endsWith("_spawn_egg")
                && !id.getPath().startsWith("infested_") && !UNOBTAINABLE.contains(id.getPath());
    }

    static List<Entry> choices(RegistryAccess registries) {
        var choices = new ArrayList<Entry>();
        for (var entry : BuiltInRegistries.ITEM.entrySet()) {
            var id = entry.getKey().identifier();
            var item = entry.getValue();
            if (!obtainable(id, item) || WITH_PRESETS.contains(id.getPath())) {
                continue;
            }
            boolean needsExample = NEEDS_EXAMPLE.contains(id.getPath()) || id.getPath().endsWith("_map");
            choices.add(new Entry(id, item.getDefaultInstance(), needsExample));
        }
        CreativeModeTabs.tryRebuildTabContents(FeatureFlags.DEFAULT_FLAGS, false, registries);
        for (var tab : List.of("tools_and_utilities", "combat", "food_and_drinks", "ingredients")) {
            for (var stack : BuiltInRegistries.CREATIVE_MODE_TAB.getValue(Identifier.withDefaultNamespace(tab)).getDisplayItems()) {
                var id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                var potion = stack.get(DataComponents.POTION_CONTENTS);
                if (WITH_PRESETS.contains(id.getPath()) && obtainable(id, stack.getItem())
                        && (potion == null || (!potion.is(Potions.LUCK) && (stack.getItem() != Items.TIPPED_ARROW || potion.hasEffects())))
                        && choices.stream().noneMatch(entry -> ItemStack.isSameItemSameComponents(entry.stack(), stack))) {
                    choices.add(new Entry(id, stack.copyWithCount(1), false));
                }
            }
        }
        choices.sort(Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER).thenComparing(entry -> entry.id().toString()));
        return choices;
    }

    static ItemStack base(String id) {
        var key = Identifier.tryParse(id);
        return key == null ? ItemStack.EMPTY : new ItemStack(BuiltInRegistries.ITEM.getValue(key));
    }

    static ItemStack stack(JsonObject item, RegistryAccess registries) {
        var stack = base(OfficeApi.text(item, "item", ""));
        if (stack.isEmpty() || !(item.get("components") instanceof JsonObject components) || components.size() == 0
                || components.has("$cdr_component_digest") || components.has("$cdr_components_unavailable")) {
            return stack;
        }
        try {
            var patch = DataComponentPatch.CODEC.parse(RegistryOps.create(JsonOps.INSTANCE, registries), components).result();
            if (patch.isPresent()) {
                var variant = stack.copy();
                variant.applyComponentsAndValidate(patch.get());
                return variant;
            }
        } catch (RuntimeException ignored) {
            // A data pack used for the captured variant may be absent from this world.
        }
        return stack;
    }

    record Entry(Identifier id, ItemStack stack, boolean needsExample) {
        String name() {
            return stack.getHoverName().getString();
        }
    }
}
