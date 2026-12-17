package com.minecolonies.compat.tfc.mixin;

import com.minecolonies.api.util.ItemStackUtils;
import com.minecolonies.compat.tfc.TFCFoodHelper;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Predicate;

/**
 * Wraps {@link ItemStackUtils#IS_ANY_FOOD} so that TFC food items — which carry a dummy
 * vanilla {@code FoodProperties(nutrition=0)} — are still recognized as food by MineColonies.
 *
 * <p>{@code IS_ANY_FOOD} is a {@code public static final} field set in the static initializer.
 * {@code @Mutable} removes the {@code final} qualifier in bytecode so the {@code <clinit>}
 * injection can overwrite it after vanilla sets it.</p>
 *
 * <p>Because {@code ISFOOD}, {@code ISCOOKABLE}, and {@code EDIBLE} are all derived from
 * {@code IS_ANY_FOOD}, this single patch propagates to the entire predicate chain:</p>
 * <pre>
 *   IS_ANY_FOOD  ← patched here
 *     ↓
 *   ISFOOD = IS_ANY_FOOD && !excludedFood
 *     ↓
 *   ISCOOKABLE = ISFOOD(smelting_result(item))   // true for raw TFC meat (compat smelting recipes)
 *     ↓
 *   EDIBLE = ISFOOD && !ISCOOKABLE               // true for TFC cooked food ✓
 * </pre>
 */
@Mixin(value = ItemStackUtils.class, remap = false)
public class ItemStackUtilsMixin
{
    @Shadow
    @Mutable
    public static Predicate<ItemStack> IS_ANY_FOOD;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void wrapISANYFOOD(final CallbackInfo ci)
    {
        final Predicate<ItemStack> vanilla = IS_ANY_FOOD;
        IS_ANY_FOOD = stack -> vanilla.test(stack) || TFCFoodHelper.isTFCEdibleFood(stack);
    }

    /**
     * Treats rotten and fresh TFC food as different items whenever components are compared.
     *
     * <p>MineColonies compares only the components listed for an item in its {@code compatibility}
     * data, and nothing lists TFC's food component, so a rotten stack matched a fresh one everywhere:
     * a request for wheat accepted rotten wheat, and a crafter counted and consumed rotten
     * ingredients. All of those go through this method with {@code matchNBT} set (the request's
     * {@code Stack.matches}, {@code AbstractEntityAICrafting.checkForItems},
     * {@code RecipeStorage.fullfillRecipeAndCopy}).</p>
     *
     * <p>Only a mismatch is rejected, so two rotten stacks still match each other. That is safe
     * because the reference side is never rotten: recipe inputs are marked non-decaying by
     * {@code RecipeStorageMixin} and requested stacks by {@code StackMixin}.</p>
     */
    @Inject(
        method = "compareItemStacksIgnoreStackSize(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemStack;ZZZZ)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void keepRottenFoodApart(
        final ItemStack itemStack1,
        final ItemStack itemStack2,
        final boolean matchDamage,
        final boolean matchNBT,
        final boolean min,
        final boolean matchNBTExactly,
        final CallbackInfoReturnable<Boolean> cir)
    {
        if (matchNBT
              && itemStack1 != null && itemStack2 != null
              && itemStack1.getItem() == itemStack2.getItem()
              && TFCFoodHelper.isRotten(itemStack1) != TFCFoodHelper.isRotten(itemStack2))
        {
            cir.setReturnValue(false);
        }
    }
}
