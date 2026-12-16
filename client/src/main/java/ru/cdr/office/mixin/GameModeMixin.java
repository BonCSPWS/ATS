package ru.cdr.office.mixin;

import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import ru.cdr.office.WarehouseCapture;

@Mixin(MultiPlayerGameMode.class)
abstract class GameModeMixin {
    @Inject(method = "useItemOn", at = @At("RETURN"))
    private void cdr$interactedWithBlock(LocalPlayer player, InteractionHand hand, BlockHitResult hit,
                                         CallbackInfoReturnable<InteractionResult> callback) {
        if (callback.getReturnValue().consumesAction()) {
            WarehouseCapture.clicked(hit);
        } else {
            WarehouseCapture.discardPending();
        }
    }

    @Inject(method = "interact", at = @At("HEAD"))
    private void cdr$interactedWithEntity(Player player, Entity entity, EntityHitResult hit, InteractionHand hand,
                                          CallbackInfoReturnable<InteractionResult> callback) {
        WarehouseCapture.discardPending();
    }
}
