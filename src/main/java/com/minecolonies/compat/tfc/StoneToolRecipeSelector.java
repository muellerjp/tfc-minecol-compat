package com.minecolonies.compat.tfc;

import com.minecolonies.api.colony.ICitizenData;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.crafting.IRecipeStorage;
import com.minecolonies.api.crafting.ItemStorage;
import com.minecolonies.api.util.InventoryUtils;
import net.dries007.tfc.common.blocks.rock.Rock;
import net.dries007.tfc.common.blocks.rock.RockCategory;
import net.dries007.tfc.common.items.TFCItems;
import net.dries007.tfc.world.chunkdata.ChunkData;
import net.dries007.tfc.world.settings.RockSettings;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Picks which stonemason recipe should answer a request for a TFC stone tool or stone tool head.
 *
 * <p>The datapack recipes in {@code crafterrecipes/stonemason} offer every stone tool once per rock
 * category, and every tool head once per loose rock. MineColonies' {@code getFirstRecipe} simply
 * takes the first match in list order, so a miner asking for a shovel would get, say, an
 * igneous-intrusive shovel and the stonemason would then ask for loose granite, even with a
 * warehouse full of basalt.</p>
 *
 * <p>This ranks the candidate recipes by how much matching material the colony already holds,
 * counting every warehouse, the crafter's own hut and its workers' inventories:</p>
 * <ul>
 *   <li><b>Tool</b> (head + stick): heads of that category weigh 1000, plus every loose rock of
 *       that category.</li>
 *   <li><b>Head</b> (one loose rock): the count of that exact rock.</li>
 * </ul>
 * <p>On a tie (most often: nothing in stock at all) the rock that naturally lies at the hut is
 * preferred, so the player gets asked for a rock they can pick up around the colony. After that
 * the original list order decides.</p>
 */
public final class StoneToolRecipeSelector
{
    /**
     * How much an already-knapped head is worth compared to a loose rock of the same category.
     */
    private static final int HEAD_WEIGHT = 1000;

    private record StonePart(RockCategory category, boolean head) {}

    private record NativeRockKey(ResourceKey<Level> dimension, BlockPos pos) {}

    private static final Map<Item, StonePart> STONE_PARTS = new HashMap<>();
    private static final Map<Item, Rock> ROCK_BY_LOOSE_ITEM = new HashMap<>();
    private static final Map<Block, Rock> ROCK_BY_BLOCK = new HashMap<>();
    private static final Map<NativeRockKey, Optional<Rock>> NATIVE_ROCK_CACHE = new ConcurrentHashMap<>();

    /**
     * Populate the lookups. Must run after item registration; {@code FMLCommonSetupEvent} is fine.
     */
    static void init()
    {
        STONE_PARTS.clear();
        ROCK_BY_LOOSE_ITEM.clear();
        ROCK_BY_BLOCK.clear();
        NATIVE_ROCK_CACHE.clear();

        for (final RockCategory category : RockCategory.values())
        {
            for (final Map.Entry<RockCategory.ItemType, TFCItems.ItemId> entry : TFCItems.ROCK_TOOLS.get(category).entrySet())
            {
                final boolean head = entry.getKey().name().endsWith("_HEAD");
                STONE_PARTS.put(entry.getValue().asItem(), new StonePart(category, head));
            }
        }

        for (final Rock rock : Rock.values())
        {
            for (final Rock.BlockType type : new Rock.BlockType[] {Rock.BlockType.LOOSE, Rock.BlockType.MOSSY_LOOSE})
            {
                final Block block = rock.getBlock(type).get();
                ROCK_BY_BLOCK.put(block, rock);
                ROCK_BY_LOOSE_ITEM.put(block.asItem(), rock);
            }
            ROCK_BY_BLOCK.put(rock.getBlock(Rock.BlockType.RAW).get(), rock);
        }
    }

    /**
     * @param stack a recipe output.
     * @return true if it is a TFC stone tool or stone tool head, the outputs this selector ranks.
     */
    public static boolean isStonePart(final ItemStack stack)
    {
        return !stack.isEmpty() && STONE_PARTS.containsKey(stack.getItem());
    }

    /**
     * Choose the best of several recipes that all produce a stone tool or stone tool head.
     *
     * @param building   the crafter's hut.
     * @param candidates the matching recipes, in the module's list order (first = MineColonies' default).
     * @return the recipe to use, or {@code null} to keep MineColonies' own choice.
     */
    @Nullable
    public static IRecipeStorage select(final IBuilding building, final List<IRecipeStorage> candidates)
    {
        final Level level = building.getColony().getWorld();
        if (level == null || level.isClientSide)
        {
            return null;
        }

        final Map<Object, Integer> countCache = new HashMap<>();
        final Map<IRecipeStorage, Integer> scores = new HashMap<>();
        for (final IRecipeStorage storage : candidates)
        {
            scores.put(storage, score(building, storage, countCache));
        }

        final Rock nativeRock = nativeRock(building);

        // Stable sort, so on a full tie the module's own first recipe still wins.
        return candidates.stream()
                 .sorted(Comparator
                           .comparingInt((IRecipeStorage storage) -> scores.get(storage))
                           .thenComparing(storage -> matchesNativeRock(storage, nativeRock))
                           .reversed())
                 .findFirst()
                 .orElse(null);
    }

    private static int score(final IBuilding building, final IRecipeStorage storage, final Map<Object, Integer> countCache)
    {
        final StonePart output = STONE_PARTS.get(storage.getPrimaryOutput().getItem());
        if (output == null)
        {
            return 0;
        }

        if (output.head())
        {
            // Head recipe: one specific loose rock in.
            int total = 0;
            for (final ItemStorage input : storage.getCleanedInput())
            {
                final Item item = input.getItem();
                if (ROCK_BY_LOOSE_ITEM.containsKey(item))
                {
                    total += countCache.computeIfAbsent(item, k -> available(building, stack -> stack.is(item)));
                }
            }
            return total;
        }

        // Tool recipe: a head of this category plus a stick.
        int total = 0;
        for (final ItemStorage input : storage.getCleanedInput())
        {
            final Item item = input.getItem();
            final StonePart part = STONE_PARTS.get(item);
            if (part != null && part.head())
            {
                total += HEAD_WEIGHT * countCache.computeIfAbsent(item, k -> available(building, stack -> stack.is(item)));
            }
        }
        final RockCategory category = output.category();
        total += countCache.computeIfAbsent(category, k -> available(building, stack -> {
            final Rock rock = ROCK_BY_LOOSE_ITEM.get(stack.getItem());
            return rock != null && rock.displayCategory().category() == category;
        }));
        return total;
    }

    private static boolean matchesNativeRock(final IRecipeStorage storage, @Nullable final Rock nativeRock)
    {
        if (nativeRock == null)
        {
            return false;
        }

        final StonePart output = STONE_PARTS.get(storage.getPrimaryOutput().getItem());
        if (output == null)
        {
            return false;
        }
        if (!output.head())
        {
            return output.category() == nativeRock.displayCategory().category();
        }
        for (final ItemStorage input : storage.getCleanedInput())
        {
            if (ROCK_BY_LOOSE_ITEM.get(input.getItem()) == nativeRock)
            {
                return true;
            }
        }
        return false;
    }

    /**
     * Count matching items across all warehouses, the crafter's own hut and its workers' inventories.
     */
    private static int available(final IBuilding building, final Predicate<ItemStack> predicate)
    {
        int total = InventoryUtils.getCountFromBuilding(building, predicate);
        for (final ICitizenData citizen : building.getAllAssignedCitizen())
        {
            total += InventoryUtils.getItemCountInItemHandler(citizen.getInventory(), predicate);
        }
        for (final IWareHouse wareHouse : building.getColony().getServerBuildingManager().getWareHouses())
        {
            if (wareHouse != building)
            {
                total += InventoryUtils.getCountFromBuilding(wareHouse, predicate);
            }
        }
        return total;
    }

    /**
     * The rock that forms the surface at the hut, from TFC's world generation data.
     *
     * @return the rock, or {@code null} if it cannot be determined (yet).
     */
    @Nullable
    private static Rock nativeRock(final IBuilding building)
    {
        final Level level = building.getColony().getWorld();
        final BlockPos pos = building.getID();
        final NativeRockKey key = new NativeRockKey(level.dimension(), pos);

        final Optional<Rock> cached = NATIVE_ROCK_CACHE.get(key);
        if (cached != null)
        {
            return cached.orElse(null);
        }

        // Never force a chunk load just to rank recipes; try again on a later call.
        if (!(level instanceof ServerLevel) || !level.isLoaded(pos))
        {
            return null;
        }

        Rock rock = null;
        try
        {
            final RockSettings settings = ChunkData.get(level, pos).getRockData().getSurfaceRock(pos.getX(), pos.getZ());
            rock = settings.loose().map(ROCK_BY_BLOCK::get).orElseGet(() -> ROCK_BY_BLOCK.get(settings.raw()));
        }
        catch (final RuntimeException | AssertionError e)
        {
            // Not a TFC world generator (e.g. a superflat test world): no native rock.
        }

        NATIVE_ROCK_CACHE.put(key, Optional.ofNullable(rock));
        return rock;
    }

    private StoneToolRecipeSelector()
    {
        throw new IllegalStateException("Utility class");
    }
}
