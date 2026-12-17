package com.minecolonies.compat.tfc.mixin;

import com.minecolonies.api.colony.requestsystem.requestable.Stack;
import com.minecolonies.compat.tfc.TFCFoodHelper;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps the item a {@link Stack} request asks for from rotting.
 *
 * <p>The requested stack is only a description of what is wanted, but it is a real TFC food stack
 * with a creation date. A request that waits long enough rots, shows a rotten item in the request
 * UI, and, because {@code ItemStackUtilsMixin} keeps fresh and rotten food apart, would then accept
 * only rotten deliveries. Marking it non-decaying keeps it fresh for as long as the request lives.</p>
 *
 * <p>Every constructor, the NBT and network deserializers included, delegates to this one.</p>
 */
@Mixin(value = Stack.class, remap = false)
public class StackMixin
{
    @Shadow
    @Final
    private ItemStack theStack;

    @Inject(method = "<init>(Lnet/minecraft/world/item/ItemStack;ZZLnet/minecraft/world/item/ItemStack;IIZ)V", at = @At("TAIL"))
    private void markRequestedFoodNonDecaying(final CallbackInfo ci)
    {
        TFCFoodHelper.markNonDecaying(theStack);
    }
}
