package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.hyfuse.bridge.HyFuseClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.FurnaceRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.entity.player.StackedItemContents;
import net.minecraft.client.ClientRecipeBook;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.core.Holder;
import net.minecraft.util.context.ContextMap;
import java.util.Optional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.ContainerTools.*;
import static com.hyfuse.bridge.dispatch.InventoryTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.QueueLegs.*;

/** Crafting and smelting handlers plus the recipe-display bridge. Can-craft inspects the recipe book displays against the player's stacked contents; queue-craft/queue-smelt run the multi-leg queued versions (fetch ingredients, open table/furnace, place, take result). Extracted from ToolDispatcher with bodies kept byte-identical. */
final class CraftTools {

    /**
     * craft-with-deps: READ-only recursive recipe resolution (see
     * {@link CraftResolver}). Returns the deepest-first subCrafts
     * trail (craft/smelt/gather per step, with ingredients) plus the
     * gather-leaf shortfall after subtracting current inventory. Craft and
     * smelt recipes come from the client recipe book; the smelting table
     * below adds ore→ingot + common smelts the display entries may miss.
     * Depth-capped (default 4, max 8); cycles detected and reported, not
     * expanded. The resolution core is CraftResolver (framework-free).
     */
    static JsonObject craftWithDeps(Minecraft client, JsonObject args) {
        String item = simpleName(requiredString(args, "item"));
        int count = optionalInt(args, "count", 1);
        if (count < 1) count = 1;
        int maxDepth = optionalInt(args, "maxDepth", CraftResolver.DEFAULT_CRAFT_DEPTH);
        if (maxDepth < 1) maxDepth = 1;
        if (maxDepth > 8) maxDepth = 8;

        Map<String, List<CraftResolver.ResolvedRecipe>> recipeCache = new HashMap<>();
        java.util.function.Function<String, List<CraftResolver.ResolvedRecipe>> recipeLookup = name -> {
            synchronized (recipeCache) {
                if (recipeCache.containsKey(name)) return recipeCache.get(name);
            }
            List<CraftResolver.ResolvedRecipe> resolved = resolveRecipesFor(client, name);
            synchronized (recipeCache) {
                recipeCache.put(name, resolved);
            }
            return resolved;
        };

        CraftResolver.CraftNode tree = CraftResolver.resolveCraftTree(item, count, recipeLookup::apply, maxDepth);
        List<CraftResolver.TrailEntry> trail = CraftResolver.flattenTrail(tree);
        Map<String, Integer> inventory = new HashMap<>();
        Inventory inv = client.player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                inventory.merge(simpleName(itemRegistryName(stack)), stack.getCount(), Integer::sum);
            }
        }
        Map<String, Integer> shortfall = CraftResolver.computeShortfall(tree, inventory);

        JsonArray serialTrail = new JsonArray();
        for (CraftResolver.TrailEntry t : trail) {
            JsonObject step = new JsonObject();
            step.addProperty("item", t.item);
            step.addProperty("count", t.count);
            step.addProperty("kind", t.kind);
            JsonArray ings = new JsonArray();
            for (CraftResolver.Ingredient ing : t.ingredients) {
                JsonObject g = new JsonObject();
                g.addProperty("name", ing.name);
                g.addProperty("count", ing.count);
                ings.add(g);
            }
            step.add("ingredients", ings);
            step.addProperty("depth", t.depth);
            serialTrail.add(step);
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("target", item);
        result.addProperty("count", count);
        result.addProperty("craftable", tree.recipe != null);
        JsonObject rootRecipe = null;
        if (tree.recipe != null) {
            rootRecipe = new JsonObject();
            rootRecipe.addProperty("kind", tree.recipe.smelt ? "smelt": "craft");
            rootRecipe.addProperty("resultCount", tree.recipe.resultCount);
            JsonArray ings = new JsonArray();
            for (CraftResolver.Ingredient ing : tree.recipe.ingredients) {
                JsonObject g = new JsonObject();
                g.addProperty("name", ing.name);
                g.addProperty("count", ing.count);
                ings.add(g);
            }
            rootRecipe.add("ingredients", ings);
        }
        result.add("rootRecipe", rootRecipe == null ? JsonNull.INSTANCE: rootRecipe);
        result.add("subCrafts", serialTrail);
        JsonObject sf = new JsonObject();
        for (Map.Entry<String, Integer> e : shortfall.entrySet()) sf.addProperty(e.getKey(), e.getValue());
        result.add("shortfall", sf);
        result.addProperty("cycle", CraftResolver.hasCycle(tree));
        return result;
    }

    /**
     * Resolve recipes for an output item from the client recipe book (craft
     * display entries) plus the smelting table below (the legacy SMELTING_TABLE
     * parity — minecraft-data-style ore→ingot + common smelts). Filters
     * storage-block decompression recipes (single ingredient yielding 9/4 of
     * a base material from its "_block" form) so the resolver treats raw
     * materials as gather/smelt leaves rather than recursing into the block
     * form (the iron ← iron_block ← iron cycle source).
     */
    static List<CraftResolver.ResolvedRecipe> resolveRecipesFor(Minecraft client, String itemName) {
        List<CraftResolver.ResolvedRecipe> out = new ArrayList<>();
        int scanned = 0;
        for (RecipeDisplayEntry entry : collectAllDisplayEntries(client.player)) {
            RecipeDisplay display = entry.display();
            if (!(display instanceof ShapedCraftingRecipeDisplay)
                    && !(display instanceof ShapelessCraftingRecipeDisplay)) {
                continue;
            }
            scanned++;
            // SlotDisplayToItemName returns NAMESPACED names
            // ("minecraft:iron_pickaxe") while itemName arrives simple-named
            // from craftWithDeps ("iron_pickaxe") — the old equals() never
            // matched, so every craft item resolved to zero recipes. Normalize
            // to simple names on BOTH sides (result + ingredients) so the
            // CraftResolver world (SMELTING_TABLE keys, inventory shortfall
            // keys, isStorageBlockDecompression suffix checks — all simple)
            // stays consistent.
            String resultName = simpleName(slotDisplayToItemName(display.result()));
            if (resultName == null || resultName.isEmpty() || !resultName.equals(itemName)) continue;
            List<String> ingredientNames = getDisplayIngredientNames(display, client.player);
            if (ingredientNames.isEmpty()) continue;
            List<String> simpleIngredientNames = new ArrayList<>(ingredientNames.size());
            for (String n : ingredientNames) {
                String s = simpleName(n);
                if (s != null && !s.isEmpty()) simpleIngredientNames.add(s);
            }
            if (simpleIngredientNames.isEmpty()) continue;
            Map<String, Integer> counts = countIngredients(simpleIngredientNames);
            List<CraftResolver.Ingredient> ingredients = new ArrayList<>();
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                ingredients.add(new CraftResolver.Ingredient(e.getKey(), e.getValue()));
            }
            int resultCount = getResultCountFor(display);
            CraftResolver.ResolvedRecipe r = new CraftResolver.ResolvedRecipe(
                    resultName, resultCount, ingredients, false);
            if (!isStorageBlockDecompression(r)) out.add(r);
        }
        // Instrumentation: surface empty lookups for live diagnosis.
        if (out.isEmpty()) {
            com.hyfuse.bridge.HyFuseClient.LOGGER.debug(
                    " ResolveRecipesFor: no crafting recipes for {} ({} display entries scanned)",
                    itemName, scanned);
        }
        out.addAll(smeltingRecipesFor(itemName));
        return out;
    }

    /**
     * Storage-block decompression filter (the legacy isStorageBlockDecompression
     * parity): single-ingredient craft yielding 9 or 4 of the result from a
     * "_block"/"s_block" ingredient form. Not a crafting path a player uses
     * to MAKE the base material — filtering keeps the resolver treating
     * raw_iron/iron_ingot etc. as gather-or-smelt leaves.
     */
    static boolean isStorageBlockDecompression(CraftResolver.ResolvedRecipe r) {
        if (r.smelt) return false;
        if (r.ingredients.size() != 1) return false;
        if (r.resultCount != 9 && r.resultCount != 4) return false;
        String ing = r.ingredients.get(0).name;
        return ing.endsWith("_block") || ing.endsWith("s_block");
    }

    /** vanilla smelting baseline (the ore→ingot + common smelts). */
    static final Map<String, String> SMELTING_TABLE = Map.ofEntries(
            Map.entry("raw_iron", "iron_ingot"),
            Map.entry("raw_copper", "copper_ingot"),
            Map.entry("raw_gold", "gold_ingot"),
            Map.entry("iron_ore", "iron_ingot"),
            Map.entry("copper_ore", "copper_ingot"),
            Map.entry("gold_ore", "gold_ingot"),
            Map.entry("deepslate_iron_ore", "iron_ingot"),
            Map.entry("deepslate_gold_ore", "gold_ingot"),
            Map.entry("deepslate_copper_ore", "copper_ingot"),
            Map.entry("nether_gold_ore", "gold_ingot"),
            Map.entry("sand", "glass"),
            Map.entry("red_sand", "glass"),
            Map.entry("cobblestone", "stone"),
            Map.entry("clay_ball", "brick"),
            Map.entry("netherrack", "nether_brick"),
            Map.entry("wet_sponge", "sponge"),
            Map.entry("kelp", "dried_kelp"),
            Map.entry("cactus", "green_dye"),
            Map.entry("stone", "smooth_stone")
    );

    /**
     * Result count for a recipe display: the number of items one craft batch
     * produces. Reads the result SlotDisplay's stack count when it carries
     * one (ItemStackSlotDisplay); defaults to 1 otherwise (most displays are
     * count-1). See the unit test note: this cannot be exercised without a
     * live recipe book, so it's compile-verified only for now.
     */
    static int getResultCountFor(RecipeDisplay display) {
        SlotDisplay result = display.result();
        if (result instanceof SlotDisplay.ItemStackSlotDisplay stackDisplay) {
            ItemStackTemplate template = stackDisplay.stack();
            ItemStack stack = template.create();
            if (!stack.isEmpty() && template.count() > 0) {
                return template.count();
            }
        }
        return 1;
    }

    /** Reverse-lookup smelting recipes for an output. */
    static List<CraftResolver.ResolvedRecipe> smeltingRecipesFor(String output) {
        List<CraftResolver.ResolvedRecipe> out = new ArrayList<>();
        for (Map.Entry<String, String> e : SMELTING_TABLE.entrySet()) {
            if (e.getValue().equals(output)) {
                out.add(new CraftResolver.ResolvedRecipe(output, 1,
                        List.of(new CraftResolver.Ingredient(e.getKey(), 1)), true));
            }
        }
        return out;
    }

    /**
     * Resolve a SlotDisplay to an item registry name string.
     * Returns null if the display is not an item display (e.g. AnyFuel, Empty, Tag, etc.).
     */
    static String slotDisplayToItemName(SlotDisplay display) {
        return slotDisplayToItemName(display, null);
    }

    /**
     * Overload with player context so tag ingredient slots
     * (#planks, #logs,...) project to a concrete member item, preferring
     * one the player actually holds. Result displays keep the 1-arg form
     * (vanilla results are not tags).
     */
    static String slotDisplayToItemName(SlotDisplay display, LocalPlayer player) {
        if (display instanceof SlotDisplay.ItemSlotDisplay itemDisplay) {
            Holder<Item> holder = itemDisplay.item();
            Item item = holder.value();
            Identifier key = BuiltInRegistries.ITEM.getKey(item);
            return key != null ? key.toString() : null;
        } else if (display instanceof net.minecraft.world.item.crafting.display.SlotDisplay.TagSlotDisplay tagDisplay) {
            // Tag slot (#planks/#logs/...) - the vanilla norm for
            // wood-family recipes. Project to a concrete member: prefer one
            // the player holds, else the first member. Null only if empty.
            net.minecraft.tags.TagKey<net.minecraft.world.item.Item> tagKey = tagDisplay.tag();
            String firstMember = null;
            for (net.minecraft.core.Holder<net.minecraft.world.item.Item> holder
                    : BuiltInRegistries.ITEM.getTagOrEmpty(tagKey)) {
                Identifier key = BuiltInRegistries.ITEM.getKey(holder.value());
                if (key == null) continue;
                if (firstMember == null) firstMember = key.toString();
                if (player != null) {
                    Inventory inv = player.getInventory();
                    for (int si = 0; si < inv.getContainerSize(); si++) {
                        ItemStack st = inv.getItem(si);
                        if (!st.isEmpty() && itemRegistryName(st).equals(key.toString())) {
                            return key.toString();
                        }
                    }
                }
            }
            return firstMember;
        } else if (display instanceof SlotDisplay.ItemStackSlotDisplay stackDisplay) {
            ItemStack stack = stackDisplay.stack().create();
            if (!stack.isEmpty()) {
                return itemRegistryName(stack);
            }
        } else if (display instanceof SlotDisplay.Composite composite) {
            // Composite: return the first resolvable item
            for (SlotDisplay sub : composite.contents()) {
                String name = slotDisplayToItemName(sub, player);
                if (name != null) return name;
            }
        } else if (display instanceof SlotDisplay.WithRemainder withRemainder) {
            return slotDisplayToItemName(withRemainder.input(), player);
        }
        return null;
    }

    /**
     * Build a StackedItemContents from the player's inventory for recipe craftability checks.
     */
    /** String form of a recipe entry for diagnostics. */
    static String safeEntryDesc(RecipeDisplayEntry entry) {
        try {
            return entry.id() != null ? String.valueOf(entry.id()): "no-display-id";
        } catch (Exception e) {
            return "entry-desc-error";
        }
    }

    static StackedItemContents buildStackedContents(LocalPlayer player) {
        StackedItemContents contents = new StackedItemContents();
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                contents.accountSimpleStack(stack);
            }
        }
        return contents;
    }

    /**
     * Collect all RecipeDisplayEntry objects from the client recipe book.
     * The client recipe book stores entries organized into RecipeCollections.
     */
    static List<RecipeDisplayEntry> collectAllDisplayEntries(LocalPlayer player) {
        List<RecipeDisplayEntry> entries = new ArrayList<>();
        ClientRecipeBook recipeBook = player.getRecipeBook();
        for (RecipeCollection collection : recipeBook.getCollections()) {
            entries.addAll(collection.getRecipes());
        }
        return entries;
    }

    /**
     * Get the context map for resolving slot displays (needed for result items).
     */
    static ContextMap getDisplayContext(Minecraft client) {
        return SlotDisplayContext.fromLevel(client.level);
    }

    /**
     * Get the result item name from a RecipeDisplayEntry.
     */
    static String getEntryResultName(RecipeDisplayEntry entry, ContextMap ctx) {
        SlotDisplay resultDisplay = entry.display().result();
        return slotDisplayToItemName(resultDisplay);
    }

    /**
     * Get ingredient item names from a RecipeDisplay (for shaped/shapeless crafting).
     */
    /**
     * H4b (T5.3-LIVE#2): manual ingredient placement fallback for craft-item.
     * The server's handlePlaceRecipe only fills the grid when the player's
     * SERVER-side recipe book contains the recipe; otherwise it ghost-fills
     * (ClientboundPlaceGhostRecipePacket) and the result slot never fills.
     * This helper places each ingredient into its grid cell with plain
     * container clicks — PICKUP the source stack, right-click the grid cell
     * (deposits exactly ONE item), PICKUP the source again to return the
     * remainder — the same moves a human player makes, so the server
     * assembles the recipe regardless of recipe-book unlock state.
     * MUST run inside a single callOnClient hop (no sleeps; sequential
     * client-thread clicks with client-side prediction, server confirms
     * async and the caller polls the result slot afterwards).
     * Grid layout: table menu slots 1-9 (3x3 row-major), inventory menu
     * slots 1-4 (2x2 row-major); shaped patterns place at top-left.
     * Returns true when every non-empty pattern cell was placed.
     */
    static boolean placeRecipeIngredientsManually(Minecraft client, int cid,
            RecipeDisplay display, boolean needsTable) {
        LocalPlayer player = client.player;
        List<SlotDisplay> cells = new ArrayList<>();
        int patternWidth;
        if (display instanceof ShapedCraftingRecipeDisplay shaped) {
            cells.addAll(shaped.ingredients());
            patternWidth = shaped.width();
        } else if (display instanceof ShapelessCraftingRecipeDisplay shapeless) {
            cells.addAll(shapeless.ingredients());
            patternWidth = 0; // shapeless: place sequentially
        } else {
            return false;
        }
        int invStart = needsTable ? 10 : 9;
        int gridStride = needsTable ? 3 : 2;
        int totalSlots = player.containerMenu.slots.size();
        int nextSeq = 0;
        for (int i = 0; i < cells.size(); i++) {
            String name = slotDisplayToItemName(cells.get(i), player);
            if (name == null) continue; // empty cell in the shaped pattern
            int gridSlot;
            if (patternWidth > 0) {
                int r = i / patternWidth;
                int c = i % patternWidth;
                gridSlot = 1 + r * gridStride + c;
            } else {
                gridSlot = 1 + nextSeq;
                nextSeq++;
            }
            if (gridSlot >= invStart) return false; // pattern larger than the open grid
            // Defensive: the grid cell must be empty or already hold the
            // correct item (a prior attempt may have placed it).
            ItemStack inGrid = player.containerMenu.getSlot(gridSlot).getItem();
            if (!inGrid.isEmpty()) {
                if (itemRegistryName(inGrid).equals(name)) continue;
                return false;
            }
            int src = -1;
            for (int s = invStart; s < totalSlots; s++) {
                ItemStack st = player.containerMenu.getSlot(s).getItem();
                if (!st.isEmpty() && itemRegistryName(st).equals(name)) { src = s; break; }
            }
            if (src < 0) return false;
            client.gameMode.handleContainerInput(cid, src, 0, ContainerInput.PICKUP, player);
            client.gameMode.handleContainerInput(cid, gridSlot, 1, ContainerInput.PICKUP, player);
            client.gameMode.handleContainerInput(cid, src, 0, ContainerInput.PICKUP, player);
        }
        return true;
    }

    static List<String> getDisplayIngredientNames(RecipeDisplay display) {
        return getDisplayIngredientNames(display, null);
    }

    /** Player-aware variant (tag slots project to held members). */
    static List<String> getDisplayIngredientNames(RecipeDisplay display, LocalPlayer player) {
        List<String> names = new ArrayList<>();
        if (display instanceof ShapedCraftingRecipeDisplay shaped) {
            for (SlotDisplay slot : shaped.ingredients()) {
                String name = slotDisplayToItemName(slot, player);
                if (name != null) names.add(name);
            }
        } else if (display instanceof ShapelessCraftingRecipeDisplay shapeless) {
            for (SlotDisplay slot : shapeless.ingredients()) {
                String name = slotDisplayToItemName(slot, player);
                if (name != null) names.add(name);
            }
        } else if (display instanceof FurnaceRecipeDisplay furnace) {
            String name = slotDisplayToItemName(furnace.ingredient(), player);
            if (name != null) names.add(name);
        }
        return names;
    }

    /**
     * Count ingredient occurrences, returning a map of item name → count.
     */
    static Map<String, Integer> countIngredients(List<String> ingredientNames) {
        Map<String, Integer> counts = new HashMap<>();
        for (String name : ingredientNames) {
            counts.merge(name, 1, Integer::sum);
        }
        return counts;
    }

    /**
     * Check if the player has enough of each ingredient in their inventory.
     */
    static JsonObject checkIngredients(LocalPlayer player, Map<String, Integer> required) {
        Map<String, Integer> available = new HashMap<>();
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                String name = itemRegistryName(stack);
                available.merge(name, stack.getCount(), Integer::sum);
            }
        }
        JsonArray missing = new JsonArray();
        int missingTotal = 0;
        for (Map.Entry<String, Integer> req : required.entrySet()) {
            int have = available.getOrDefault(req.getKey(), 0);
            if (have < req.getValue()) {
                int deficit = req.getValue() - have;
                missingTotal += deficit;
                JsonObject m = new JsonObject();
                m.addProperty("name", req.getKey());
                m.addProperty("count", deficit);
                missing.add(m);
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("canCraft", missingTotal == 0);
        result.addProperty("missingTotal", missingTotal);
        result.add("missing", missing);
        return result;
    }

    /**
     * Find recipe display entries matching an output item name.
     * Returns exact matches first, then partial matches.
     */
    static List<RecipeDisplayEntry> findEntriesForItem(LocalPlayer player, String query, ContextMap ctx) {
        String normalized = query.trim().toLowerCase();
        if (!normalized.contains(":")) {
            normalized = "minecraft:" + normalized;
        }
        String partial = normalized.replace("minecraft:", "");

        List<RecipeDisplayEntry> exact = new ArrayList<>();
        List<RecipeDisplayEntry> partialMatches = new ArrayList<>();

        for (RecipeDisplayEntry entry : collectAllDisplayEntries(player)) {
            String resultName = getEntryResultName(entry, ctx);
            if (resultName == null) continue;
            String resultNorm = resultName.toLowerCase();
            if (resultNorm.equals(normalized)) {
                exact.add(entry);
            } else if (resultNorm.contains(partial) || resultNorm.contains(normalized)) {
                partialMatches.add(entry);
            }
        }
        return exact.isEmpty() ? partialMatches : exact;
    }

    /**
     * can-craft: Check if the bot can craft a specific item with current inventory.
     */
    static JsonObject canCraft(Minecraft client, JsonObject args) {
        String itemName = requiredString(args, "itemName");
        LocalPlayer player = client.player;
        ContextMap ctx = getDisplayContext(client);
        StackedItemContents stacked = buildStackedContents(player);

        List<RecipeDisplayEntry> entries = findEntriesForItem(player, itemName, ctx);
        if (entries.isEmpty()) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("canCraft", false);
            result.addProperty("message", "No recipe found for " + itemName);
            return result;
        }

        // Find the first craftable entry, or the one with fewest missing ingredients
        JsonObject bestCannotCraft = null;
        int bestMissingTotal = Integer.MAX_VALUE;
        String bestResultName = null;

        for (RecipeDisplayEntry entry : entries) {
            String resultName = getEntryResultName(entry, ctx);
            if (resultName == null) continue;

            boolean canCraft = entry.canCraft(stacked);
            if (canCraft) {
                JsonObject result = new JsonObject();
                result.addProperty("ok", true);
                result.addProperty("canCraft", true);
                result.addProperty("message", "Yes, can craft " + resultName + ". Have all required ingredients.");
                return result;
            }

            List<String> ingredientNames = getDisplayIngredientNames(entry.display());
            Map<String, Integer> ingredientCounts = countIngredients(ingredientNames);
            JsonObject check = checkIngredients(player, ingredientCounts);
            int missingTotal = check.get("missingTotal").getAsInt();
            if (missingTotal < bestMissingTotal) {
                bestMissingTotal = missingTotal;
                bestCannotCraft = check;
                bestResultName = resultName;
            }
        }

        if (bestCannotCraft != null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("canCraft", false);
            result.addProperty("missingTotal", bestMissingTotal);
            result.add("missing", bestCannotCraft.get("missing"));
            result.addProperty("message", "Cannot craft " + bestResultName + ". Missing: " + bestMissingTotal + " items.");
            return result;
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("canCraft", false);
        result.addProperty("message", "No recipe found for " + itemName);
        return result;
    }

    /**
     * craft-item: Craft an item using a crafting recipe.
     * Uses the client recipe book to find the recipe display ID, then
     * handlePlaceRecipe to fill the crafting grid, and picks up the result.
     */
    /** Standalone delegate — routes through the queue worker so the long
     * recipe-place/transfer waits never run on the render/client thread.
     * Mirrors mineBlocksStandalone -> queueMineBlocks. */
    static JsonObject craftItemStandalone(Minecraft client, JsonObject args) {
        return queueCraftItem(client, args);
    }

    /**
     * queueCraftItem: Craft `amount` of an output item using the player's
     * 2x2 inventory grid or an open crafting table. Async-safe: runs on the
     * queue worker thread; every Minecraft state read/mutate is marshalled
     * through callOnClient so ticks, rendering, Baritone and Meteor keep
     * running. The short Thread.sleep waits between hops happen on the
     * worker thread, never on the client thread.
     */
    static JsonObject queueCraftItem(Minecraft client, JsonObject args) {
        String outputItem = requiredString(args, "outputItem");
        int amount = optionalInt(args, "amount", 1);
        // Optional crafting-table coords for 3x3 recipes. When the recipe needs a
        // table and none is open, queueCraftItem auto-opens the table here so the
        // whole craft stays one queue task (no separate open-container step).
        int tableX = optionalInt(args, "tableX", Integer.MIN_VALUE);
        int tableY = optionalInt(args, "tableY", Integer.MIN_VALUE);
        int tableZ = optionalInt(args, "tableZ", Integer.MIN_VALUE);
        boolean hasTableCoords = tableX != Integer.MIN_VALUE && tableY != Integer.MIN_VALUE && tableZ != Integer.MIN_VALUE;

        // ── Recipe resolution (pure reads, one callOnClient hop) ──
        // Resolution result: either a ready-to-craft pick or an early-out error JSON.
        record CraftResolve(RecipeDisplayEntry entry, String resultName, RecipeDisplayId displayId,
                            boolean needsTable, JsonObject errorResult) {
            boolean isError() { return errorResult != null; }
        }
        CraftResolve resolved = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            ContextMap ctx = getDisplayContext(client);
            StackedItemContents stacked = buildStackedContents(player);

            List<RecipeDisplayEntry> entries = findEntriesForItem(player, outputItem, ctx);
            if (entries.isEmpty()) {
                JsonObject err = new JsonObject();
                err.addProperty("ok", false);
                err.addProperty("error", "Recipe not found for " + outputItem);
                return new CraftResolve(null, null, null, false, err);
            }

            // Find a craftable entry, tracking the closest-to-craftable fallback
            RecipeDisplayEntry craftableEntry = null;
            JsonObject bestMissingInfo = null;
            int bestMissingTotal = Integer.MAX_VALUE;

            for (RecipeDisplayEntry entry : entries) {
                if (entry.canCraft(stacked)) {
                    craftableEntry = entry;
                    break;
                }
                String resultName = getEntryResultName(entry, ctx);
                List<String> ingredientNames = getDisplayIngredientNames(entry.display());
                Map<String, Integer> ingredientCounts = countIngredients(ingredientNames);
                JsonObject check = checkIngredients(player, ingredientCounts);
                int missingTotal = check.get("missingTotal").getAsInt();
                if (missingTotal < bestMissingTotal) {
                    bestMissingTotal = missingTotal;
                    bestMissingInfo = check;
                }
            }

            if (craftableEntry == null) {
                JsonObject err = new JsonObject();
                err.addProperty("ok", false);
                err.addProperty("error", "Missing ingredients");
                err.addProperty("missingTotal", bestMissingTotal);
                if (bestMissingInfo != null) {
                    err.add("missing", bestMissingInfo.get("missing"));
                }
                return new CraftResolve(null, null, null, false, err);
            }

            String resultName = getEntryResultName(craftableEntry, ctx);
            RecipeDisplayId displayId = craftableEntry.id();

            // Determine if we need a crafting table (3x3) or if 2x2 inventory grid suffices.
            boolean needsTable = false;
            if (craftableEntry.display() instanceof ShapedCraftingRecipeDisplay shaped) {
                if (shaped.width() > 2 || shaped.height() > 2) {
                    needsTable = true;
                }
            }
            if (craftableEntry.display() instanceof ShapelessCraftingRecipeDisplay shapeless) {
                if (shapeless.ingredients().size() > 4) {
                    needsTable = true;
                }
            }
            return new CraftResolve(craftableEntry, resultName, displayId, needsTable, null);
        });

        if (resolved.isError()) {
            return resolved.errorResult();
        }

        // ── If the recipe needs a crafting table, ensure one is open ──
        // Auto-open the table at the provided coords if none is open yet, so a
        // 3x3 craft (e.g. furnace = 8 cobblestone) works inside a queue without
        // a separate open-container task. We close it again after crafting.
        boolean openedTable = false;
        if (resolved.needsTable()) {
            boolean tableOpen = callOnClient(client, () -> client.player.containerMenu.containerId != 0);
            if (!tableOpen) {
                if (!hasTableCoords) {
                    JsonObject result = new JsonObject();
                    result.addProperty("ok", false);
                    result.addProperty("error", "This recipe requires a crafting table. Provide tableX/tableY/tableZ or open one first.");
                    result.addProperty("craftedCount", 0);
                    return result;
                }
                final BlockPos tablePos = new BlockPos(tableX, tableY, tableZ);
                // Verify it's a crafting table + in reach, then open it.
                String openErr = callOnClient(client, () -> {
                    LocalPlayer player = client.player;
                    String bn = blockRegistryName(client.level.getBlockState(tablePos));
                    if (!bn.equals("minecraft:crafting_table")) {
                        return "No crafting table at (" + tableX + ", " + tableY + ", " + tableZ + "): " + bn;
                    }
                    if (player.position().distanceTo(Vec3.atCenterOf(tablePos)) > CONTAINER_REACH) {
                        return "out_of_reach";
                    }
                    Direction face = computeFaceTowards(player, tablePos);
                    lookAtFacePoint(client, tablePos, face);
                    Vec3 hitVec = facePointHitVec(tablePos, face);
                    BlockHitResult hitResult = new BlockHitResult(hitVec, face, tablePos, false);
                    client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
                    player.swing(InteractionHand.MAIN_HAND);
                    return (String) null;
                });
                if (openErr != null) {
                    JsonObject result = new JsonObject();
                    result.addProperty("ok", false);
                    result.addProperty("error", openErr);
                    result.addProperty("craftedCount", 0);
                    return result;
                }
                // Wait for the table container to open (worker-thread sleep + callOnClient poll)
                int waitMs = 0;
                boolean opened = false;
                try {
                    while (waitMs < 2000) {
                        Thread.sleep(50);
                        waitMs += 50;
                        boolean isOpen = callOnClient(client, () -> client.player.containerMenu.containerId != 0);
                        if (isOpen) { opened = true; break; }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); checkCancelled();
                }
                if (!opened) {
                    JsonObject result = new JsonObject();
                    result.addProperty("ok", false);
                    result.addProperty("error", "timeout_opening_crafting_table");
                    result.addProperty("craftedCount", 0);
                    return result;
                }
                openedTable = true;
            }
        }

        // ── Crafting loop (worker thread; per-iteration Minecraft ops via callOnClient) ──
        int craftedCount = 0;
        // T5.3/H4: zero-count aborts are no longer blanket-reported as
        // "ran out of ingredients" — track the true reason so cursor races
        // and server-sync timeouts are reported as what they are.
        int strandedOutputs = 0;
        String abortReason = "ran_out_of_ingredients";
        try {
            for (int attempt = 0; attempt < amount; attempt++) {
                // Re-check craftability + container each iteration on the client thread.
                // Returns: 0 = stop (ran out of ingredients), -1 = needs table but none open,
                // >0 = containerId ready for crafting.
                final RecipeDisplayEntry entry = resolved.entry();
                final boolean needsTable = resolved.needsTable();
                final int attemptNum = attempt;
                // The re-check returns Object — a String is a
                // canCraft=false diagnostic (logged), an Integer is -1 (needs
                // table, none open) or the containerId (0 = the player's own
                // inventory menu, VALID for 2x2 no-table recipes — previously
                // conflated with "ran out of ingredients" and aborted every
                // 2x2 craft at attempt 0).
                Object checkRes = callOnClient(client, () -> {
                    LocalPlayer player = client.player;
                    StackedItemContents currentStacked = buildStackedContents(player);
                    if (!entry.canCraft(currentStacked)) {
                        return " CanCraft=false at attempt " + attemptNum
                                + " (resolution validated the same entry earlier) entry="
                                + safeEntryDesc(entry) + " inventory=" + inventorySnapshot(player);
                    }
                    int cid = player.containerMenu.containerId;
                    if (needsTable && cid == 0) {
                        return Integer.valueOf(-1);
                    }
                    return Integer.valueOf(cid);
                });
                int containerId;
                if (checkRes instanceof String diag) {
                    com.hyfuse.bridge.HyFuseClient.LOGGER.warn(diag);
                    if (attempt == 0) {
                        // Defensive path: resolution validated
                        // craftability on this same entry with the same inventory
                        // moments earlier — proceed with the attempt. The re-check
                        // stays authoritative for attempts > 0 (real depletion).
                        containerId = callOnClient(client, () -> {
                            int cid = client.player.containerMenu.containerId;
                            if (needsTable && cid == 0) return Integer.valueOf(-1);
                            return Integer.valueOf(cid);
                        });
                    } else {
                        abortReason = "ingredient_depleted_at_attempt_" + attempt;
                        break; // genuine depletion at attempt > 0
                    }
                } else {
                    containerId = (Integer) checkRes;
                }
                if (containerId == -1) {
                    // Should not happen: we opened a table above if coords were given.
                    // (-1 is now the ONLY abort signal here; a plain
                    // 0 is the valid inventory-menu containerId for 2x2 recipes.)
                    if (openedTable) {
                        callOnClient(client, () -> { closeContainer(client); return null; });
                    }
                    JsonObject result = new JsonObject();
                    result.addProperty("ok", false);
                    result.addProperty("error", "This recipe requires a crafting table. Provide tableX/tableY/tableZ or open one first.");
                    result.addProperty("craftedCount", craftedCount);
                    return result;
                }
                final int cid = containerId;
                final RecipeDisplayId displayId = resolved.displayId();

                // Shift=false places EXACTLY ONE batch per iteration.
                // (made the result pickup + cursor placement swap-safe — see the
                // The old shift=true filled the grid with the max batch, the
                // loop then picked a single result and lost the grid remainder
                // on container close (observed live: 64 planks -> 4 sticks,
                // 62 vanished; 8 acacia logs -> nothing). amount = batches.
                callOnClient(client, () -> {
                    client.gameMode.handlePlaceRecipe(cid, displayId, false);
                    return null;
                });
                // T5.3/H4: a fixed 100ms sleep raced the server's result-slot
                // sync on live servers — the result PICKUP then clicked an
                // empty result slot, the crafted output stranded in the grid,
                // and the tool reported "ran out of ingredients" while the
                // craft actually executed server-side (live T5.2: chest/furnace
                // crafted, hoe/torch vanished). Poll (bounded 2s) until the
                // result slot is actually non-empty before clicking it.
                boolean resultReady = false;
                long readyDeadline = System.currentTimeMillis() + 2000;
                while (System.currentTimeMillis() < readyDeadline) {
                    Boolean filled = callOnClient(client, () -> Boolean
                            .valueOf(!client.player.containerMenu.getSlot(0).getItem().isEmpty()));
                    if (filled != null && filled.booleanValue()) { resultReady = true; break; }
                    Thread.sleep(50);
                }
                boolean manualPlacementUsed = false;
                if (!resultReady) {
                    // H4b (T5.3-LIVE#2): the server's handlePlaceRecipe only
                    // fills the grid when the player's SERVER-side recipe book
                    // contains the recipe (ServerRecipeBook.contains, verified
                    // via javap on ServerGamePacketListenerImpl) — otherwise it
                    // only ghost-fills the grid (ClientboundPlaceGhostRecipePacket)
                    // and the result slot never fills. Live, every not-yet-
                    // unlocked recipe (torch, lever) failed here while unlocked
                    // ones (sticks from planks) worked. Fallback: place the
                    // ingredients manually with container clicks — the same
                    // moves a human player makes — then re-poll the result slot.
                    final RecipeDisplay fDisplay = resolved.entry().display();
                    final boolean fNeedsTable = needsTable;
                    Boolean manualPlaced = callOnClient(client, () -> Boolean
                            .valueOf(placeRecipeIngredientsManually(client, cid, fDisplay, fNeedsTable)));
                    if (manualPlaced != null && manualPlaced.booleanValue()) {
                        manualPlacementUsed = true;
                        long reReadyDeadline = System.currentTimeMillis() + 2000;
                        while (System.currentTimeMillis() < reReadyDeadline) {
                            Boolean filled = callOnClient(client, () -> Boolean
                                    .valueOf(!client.player.containerMenu.getSlot(0).getItem().isEmpty()));
                            if (filled != null && filled.booleanValue()) { resultReady = true; break; }
                            Thread.sleep(50);
                        }
                    }
                }
                if (!resultReady) {
                    com.hyfuse.bridge.HyFuseClient.LOGGER.warn(
                            " Result slot never filled at attempt " + attempt
                                    + " — server did not confirm the craft within 2s"
                                    + (manualPlacementUsed ? " (manual ingredient placement also tried)" : ""));
                    abortReason = manualPlacementUsed
                            ? "result_slot_timeout_after_manual_placement" : "result_slot_timeout";
                    break;
                }

                // Pick up the result from the result slot (slot 0 for crafting).
                // Only click when the cursor is EMPTY. A live
                // stack on the cursor here puts that stack INTO the result slot
                // (observed live: phantom ingredient consumption + vanished
                // crafted output). Guard + deposit-or-abort instead.
                final int resultSlot = 0;
                Boolean cursorWasEmpty = callOnClient(client, () -> Boolean
                        .valueOf(client.player.containerMenu.getCarried().isEmpty()));
                if (cursorWasEmpty != null && !cursorWasEmpty.booleanValue()) {
                    // Error state: deposit the orphan cursor stack into a truly
                    // empty slot so we do not click the result slot with it.
                    Object deposited = callOnClient(client, () -> {
                        LocalPlayer player = client.player;
                        int totalSlots = player.containerMenu.slots.size();
                        ItemStack cursor = player.containerMenu.getCarried();
                        for (int i = 9; i < totalSlots; i++) {
                            Slot slot = player.containerMenu.getSlot(i);
                            if (slot.getItem().isEmpty() && slot.mayPlace(cursor)) {
                                client.gameMode.handleContainerInput(cid, i, 0, ContainerInput.PICKUP, player);
                                return Boolean.valueOf(player.containerMenu.getCarried().isEmpty());
                            }
                        }
                        return Boolean.FALSE;
                    });
                    boolean clean = deposited instanceof Boolean b && b.booleanValue();
                    if (!clean) {
                        com.hyfuse.bridge.HyFuseClient.LOGGER.warn(
                                " Cursor non-empty before result pickup and no empty slot to deposit; aborting attempt " + attempt);
                        abortReason = "cursor_stuck_before_result_pickup";
                        break;
                    }
                }
                callOnClient(client, () -> {
                    client.gameMode.handleContainerInput(cid, resultSlot, 0, ContainerInput.PICKUP, client.player);
                    return null;
                });
                Thread.sleep(50);

                // The result is now on the cursor — click a TRULY EMPTY inventory slot
                // to place it. The old condition accepted any
                // mayPlace-true non-empty slot, which SWAPS with the occupant
                // instead of placing; the swapped occupant then rides the cursor
                // into the next iteration's result PICKUP and is phantom-consumed
                // (observed live: crafting_table vanished, 0 planks from 4 logs).
                // Only isEmpty() slots are ever clicked here.
                int playerInvStart = needsTable ? 10 : 9;
                Boolean placedOk = callOnClient(client, () -> {
                    LocalPlayer player = client.player;
                    int totalSlots = player.containerMenu.slots.size();
                    boolean placed = false;
                    ItemStack cursorStack = player.containerMenu.getCarried();
                    if (!cursorStack.isEmpty()) {
                        for (int i = playerInvStart; i < totalSlots && !placed; i++) {
                            Slot slot = player.containerMenu.getSlot(i);
                            if (slot.getItem().isEmpty() && slot.mayPlace(cursorStack)) {
                                client.gameMode.handleContainerInput(cid, i, 0, ContainerInput.PICKUP, player);
                                placed = player.containerMenu.getCarried().isEmpty();
                            }
                        }
                    }
                    return Boolean.valueOf(placed);
                });
                if (placedOk == null || !placedOk.booleanValue()) {
                    // No empty slot accepted the output (full
                    // inventory) or the click did not clear the cursor. Do NOT
                    // fall back to shift-clicking the result slot (that path
                    // ping-pongs between result and grid slots). Deposit the
                    // cursor into any truly-empty slot we can find (including
                    // grid-side search from 9), else abort the whole loop.
                    Object deposited = callOnClient(client, () -> {
                        LocalPlayer player = client.player;
                        int totalSlots = player.containerMenu.slots
                                .size();
                        ItemStack cursor = player.containerMenu.getCarried();
                        if (cursor.isEmpty()) return Boolean.TRUE;
                        for (int i = 9; i < totalSlots; i++) {
                            Slot slot = player.containerMenu.getSlot(i);
                            if (slot.getItem().isEmpty() && slot.mayPlace(cursor)) {
                                client.gameMode.handleContainerInput(cid, i, 0, ContainerInput.PICKUP, player);
                                if (player.containerMenu.getCarried().isEmpty()) return Boolean.TRUE;
                            }
                        }
                        return Boolean.FALSE;
                    });
                    boolean clean = deposited instanceof Boolean b && b.booleanValue();
                    if (!clean) {
                        com.hyfuse.bridge.HyFuseClient.LOGGER.warn(
                                " Output not placed and cursor not depositable at attempt " + attempt + "; aborting");
                        abortReason = "cursor_stuck_after_result_pickup";
                        break;
                    }
                    // Cursor clean but output is stranded on the result slot or
                    // was lost; do not count this iteration as crafted.
                    com.hyfuse.bridge.HyFuseClient.LOGGER.warn(
                            " Output stranded at attempt " + attempt + "; not counted");
                    strandedOutputs++;
                    continue;
                }
                Thread.sleep(50);

                craftedCount++;
                // Wait for inventory to sync before next attempt
                Thread.sleep(100);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        } finally {
            // Close the crafting table we auto-opened, so the queue's next task
            // (e.g. place-block) starts with the player's inventory screen closed.
            if (openedTable) {
                try { callOnClient(client, () -> { closeContainer(client); return null; }); }
                catch (Exception ignored) {}
            }
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", craftedCount > 0);
        result.addProperty("craftedCount", craftedCount);
        result.addProperty("item", resolved.resultName());
        if (craftedCount > 0) {
            result.addProperty("message", "Successfully crafted " + resolved.resultName() + " " + craftedCount + " time(s)");
        } else {
            if (strandedOutputs > 0 && "ran_out_of_ingredients".equals(abortReason)) {
                abortReason = "output_stranded_not_counted";
            }
            // T5.3/H4: honest abort reporting — cursor races and result-slot
            // sync timeouts were previously misreported as missing ingredients.
            result.addProperty("message", "Failed to craft " + outputItem + ": " + abortReason);
            result.addProperty("abortReason", abortReason);
            if (strandedOutputs > 0) {
                result.addProperty("strandedOutputs", strandedOutputs);
            }
        }
        return result;
    }

    /** Standalone delegate — routes through the queue worker so the long
     * furnace-open wait and the up-to-60s smelt-output poll loop never run
     * on the render/client thread. Mirrors smeltItemStandalone -> queueSmeltItem. */
    static JsonObject smeltItemStandalone(Minecraft client, JsonObject args) {
        return queueSmeltItem(client, args);
    }

    /**
     * queueSmeltItem: Smelt items using a furnace-like block. Opens the
     * furnace, shift-clicks input + fuel into the ingredient/fuel slots, then
     * polls the result slot until output is ready (or timeout). Async-safe:
     * runs on the queue worker thread; every Minecraft state read/mutate is
     * marshalled through callOnClient so ticks, rendering, Baritone and
     * Meteor keep running. All Thread.sleep waits happen on the worker thread.
     *
     * Furnace menu slots: 0=ingredient, 1=fuel, 2=result, 3-38=player inv
     * (AbstractFurnaceMenu: INGREDIENT_SLOT=0, FUEL_SLOT=1, RESULT_SLOT=2).
     */
    /** T5.3/H3-1 helper: current count of the furnace result slot (0 when empty).
     *  MUST be called via callOnClient — reads live menu state. */
    static int countOfResult(Minecraft client) {
        ItemStack s = client.player.containerMenu.getSlot(2).getItem();
        return s.isEmpty() ? 0 : s.getCount();
    }

    static JsonObject queueSmeltItem(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        String inputItemName = requiredString(args, "inputItem");
        int inputCount = optionalInt(args, "inputCount", 1);
        String fuelItemName = requiredString(args, "fuelItem");
        int fuelCount = optionalInt(args, "fuelCount", 1);
        boolean takeOutput = optionalBool(args, "takeOutput", true);
        int timeoutMs = optionalInt(args, "timeoutMs", 60000);
        final BlockPos pos = new BlockPos(x, y, z);
        final String inputNorm = inputItemName.toLowerCase();
        final String fuelNorm = fuelItemName.toLowerCase();

        // ── Verify furnace block + reach (one callOnClient hop) ──
        // Returns an error JSON string or null if OK.
        String precheckError = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            ClientLevel level = client.level;
            String blockName = blockRegistryName(level.getBlockState(pos));
            if (!blockName.equals("minecraft:furnace") && !blockName.equals("minecraft:blast_furnace")
                    && !blockName.equals("minecraft:smoker")) {
                return "No furnace block found at (" + x + ", " + y + ", " + z + ")";
            }
            double dist = player.position().distanceTo(Vec3.atCenterOf(pos));
            if (dist > CONTAINER_REACH) {
                return "out_of_reach";
            }
            return (String) null;
        });
        if (precheckError != null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", precheckError);
            return result;
        }

        // ── Find input and fuel items in inventory (one callOnClient hop) ──
        // Returns: [inputName, fuelName, resolvedInputCount, resolvedFuelCount]
        // or an error JSON string if input/fuel not found.
        record InventoryPick(String inputName, String fuelName, int resolvedInputCount, int resolvedFuelCount,
                             String error) {}
        InventoryPick pick = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            Inventory inv = player.getInventory();
            ItemStack inputStack = null;
            ItemStack fuelStack = null;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEmpty()) continue;
                String name = itemRegistryName(stack);
                if (name.contains(inputNorm) && inputStack == null) {
                    inputStack = stack;
                }
                if (name.contains(fuelNorm) && fuelStack == null) {
                    fuelStack = stack;
                }
            }
            if (inputStack == null) {
                return new InventoryPick(null, null, 0, 0,
                        "Couldn't find any item matching '" + inputItemName + "' in inventory");
            }
            if (fuelStack == null) {
                return new InventoryPick(null, null, 0, 0,
                        "Couldn't find any fuel item matching '" + fuelItemName + "' in inventory");
            }
            int resolvedInputCount = Math.min(inputCount, inputStack.getCount());
            int resolvedFuelCount = Math.min(fuelCount, fuelStack.getCount());
            return new InventoryPick(itemRegistryName(inputStack), itemRegistryName(fuelStack),
                    resolvedInputCount, resolvedFuelCount, null);
        });
        if (pick.error() != null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", pick.error());
            return result;
        }

        try {
            // ── Open the furnace (one callOnClient hop) ──
            final int originalContainerId = callOnClient(client, () -> {
                LocalPlayer player = client.player;
                int cid = player.containerMenu.containerId;
                lookAtBlockCenter(client, pos);
                Vec3 hitVec = Vec3.atCenterOf(pos);
                Direction face = computeFaceTowards(player, pos);
                BlockHitResult hitResult = new BlockHitResult(hitVec, face, pos, false);
                client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
                player.swing(InteractionHand.MAIN_HAND);
                return cid;
            });

            // ── Wait for container to open (worker-thread sleep + callOnClient poll) ──
            int furnaceContainerId = -1;
            int waitMs = 0;
            while (waitMs < 2000) {
                Thread.sleep(50);
                waitMs += 50;
                final int expectedOriginal = originalContainerId;
                int currentId = callOnClient(client, () -> client.player.containerMenu.containerId);
                if (currentId != expectedOriginal) {
                    furnaceContainerId = currentId;
                    break;
                }
            }
            if (furnaceContainerId == -1) {
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("error", "timeout_opening_furnace");
                return result;
            }
            final int furnaceCid = furnaceContainerId;

            // ── 
            // The old block QUICK_MOVE'd the first matching stack — the WHOLE
            // stack, ignoring inputCount/fuelCount (observed 4x live on 1.1.5:
            // 58 oak_planks + 3 cherry_log in one call). Now each placement is
            // a cursor PICKUP split: pick up the whole matching stack, place
            // exactly the resolved count into the target furnace slot (left
            // click = whole stack when wanted; right click = ONE item per
            // click otherwise), return any cursor remainder to the source
            // slot. One callOnClient hop = atomic on the client thread.
            // Returns: [inputPlaced, fuelPlaced]
            boolean[] placed = callOnClient(client, () -> {
                LocalPlayer player = client.player;
                boolean inputPlaced = false;
                boolean fuelPlaced = false;
                for (int side = 0; side < 2; side++) {
                    String matchNorm = (side == 0) ? inputNorm : fuelNorm;
                    int furnaceSlot = (side == 0) ? 0 : 1;
                    int toPlace = (side == 0) ? pick.resolvedInputCount() : pick.resolvedFuelCount();
                    if (toPlace <= 0) continue;
                    // Find the first matching player-inv slot (menu slots 3+).
                    int source = -1;
                    for (int i = 3; i < player.containerMenu.slots.size(); i++) {
                        ItemStack stack = player.containerMenu.getSlot(i).getItem();
                        if (stack.isEmpty()) continue;
                        if (itemRegistryName(stack).contains(matchNorm)) { source = i; break; }
                    }
                    if (source < 0) continue;
                    // Pick up the whole matching stack onto the cursor.
                    client.gameMode.handleContainerInput(furnaceCid, source, 0, ContainerInput.PICKUP, player);
                    int cursorCount = player.containerMenu.getCarried().getCount();
                    if (toPlace >= cursorCount) {
                        // Whole stack wanted: one left-click places everything.
                        client.gameMode.handleContainerInput(furnaceCid, furnaceSlot, 0, ContainerInput.PICKUP, player);
                    } else {
                        // Right-click places ONE item per click — count-exact.
                        for (int n = 0; n < toPlace; n++) {
                            client.gameMode.handleContainerInput(furnaceCid, furnaceSlot, 1, ContainerInput.PICKUP, player);
                        }
                        // Return any cursor remainder to the source slot.
                        if (!player.containerMenu.getCarried().isEmpty()) {
                            client.gameMode.handleContainerInput(furnaceCid, source, 0, ContainerInput.PICKUP, player);
                        }
                    }
                    if (side == 0) inputPlaced = true; else fuelPlaced = true;
                }
                return new boolean[]{inputPlaced, fuelPlaced};
            });
            // Give the server a moment to process the shift-click transfers
            Thread.sleep(100);

            if (!placed[0]) {
                callOnClient(client, () -> { closeContainer(client); return null; });
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("error", "Failed to place input item in furnace");
                return result;
            }
            if (!placed[1]) {
                callOnClient(client, () -> { closeContainer(client); return null; });
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("error", "Failed to place fuel in furnace");
                return result;
            }

            if (!takeOutput) {
                callOnClient(client, () -> { closeContainer(client); return null; });
                JsonObject result = new JsonObject();
                result.addProperty("ok", true);
                result.addProperty("message", "Started smelting " + pick.resolvedInputCount() + " " +
                        pick.inputName() + " with " + pick.resolvedFuelCount() + " " +
                        pick.fuelName());
                return result;
            }

            // ── Poll the result slot for output (worker-thread sleep + callOnClient read) ──
            // Slot 2 = result. Smelting takes ~10s/item; this loop runs entirely off the client thread.
            long deadline = System.currentTimeMillis() + timeoutMs;
            boolean outputReady = false;
            while (System.currentTimeMillis() < deadline) {
                boolean ready = callOnClient(client, () -> {
                    ItemStack outputStack = client.player.containerMenu.getSlot(2).getItem();
                    return !outputStack.isEmpty();
                });
                if (ready) { outputReady = true; break; }
                Thread.sleep(500);
            }

            if (!outputReady) {
                callOnClient(client, () -> { closeContainer(client); return null; });
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("error", "No output after " + timeoutMs + "ms");
                return result;
            }

            // ── Take the output (shift-click result slot 2) + read output identity ──
            record OutputInfo(String outputName, int outputCount, String resultSlotAfter) {}
            OutputInfo out = callOnClient(client, () -> {
                ItemStack outputStack = client.player.containerMenu.getSlot(2).getItem();
                String outputName = itemRegistryName(outputStack);
                // T5.3/H3-1: read the count BEFORE the take-click. The
                // client-side menu-click prediction shrinks the same live
                // stack object in place, so the previous post-click read
                // returned 0 on live servers while the take actually
                // succeeded (live T5.2: "Smelted 0" with 1 iron_ingot taken).
                // Within this single client-thread hop no tick elapses between
                // the read and the click, so no server merge can interleave.
                int outputCount = outputStack.getCount();
                client.gameMode.handleContainerInput(furnaceCid, 2, 0, ContainerInput.QUICK_MOVE, client.player);
                String slotAfter = itemRegistryName(client.player.containerMenu.getSlot(2).getItem());
                return new OutputInfo(outputName, outputCount, slotAfter);
            });
            Thread.sleep(100);
            // Bounded verification that the take landed server-side: the
            // result slot empties (or refills with the NEXT smelt output).
            long takeDeadline = System.currentTimeMillis() + 2000;
            boolean takeConfirmed = false;
            {
                String before = out.resultSlotAfter();
                while (System.currentTimeMillis() < takeDeadline) {
                    String now = callOnClient(client, () -> itemRegistryName(
                            client.player.containerMenu.getSlot(2).getItem()));
                    int nowCount = callOnClient(client, () -> countOfResult(client));
                    if (now.isEmpty() || !now.equals(before) || nowCount != out.outputCount()) {
                        takeConfirmed = true;
                        break;
                    }
                    Thread.sleep(100);
                }
            }

            callOnClient(client, () -> { closeContainer(client); return null; });

            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("message", "Smelted " + out.outputCount() + " " + out.outputName());
            result.addProperty("output", out.outputName());
            result.addProperty("outputCount", out.outputCount());
            result.addProperty("takeConfirmed", takeConfirmed);
            return result;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
            // Best-effort close on interrupt
            try { callOnClient(client, () -> { closeContainer(client); return null; }); } catch (Exception ignored) {}
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "interrupted");
            return result;
        }
    }
}
