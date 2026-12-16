package ru.cdr.office.mixin;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import ru.cdr.office.WarehouseCapture;

@Mixin(ClientPacketListener.class)
abstract class PacketListenerMixin {
    @Inject(method = "handleOpenScreen", at = @At("TAIL"))
    private void cdr$opened(ClientboundOpenScreenPacket packet, CallbackInfo callback) {
        WarehouseCapture.opened((ClientPacketListener) (Object) this, packet);
    }

    @Inject(method = "handleContainerContent", at = @At("TAIL"))
    private void cdr$receivedContents(ClientboundContainerSetContentPacket packet, CallbackInfo callback) {
        WarehouseCapture.contents((ClientPacketListener) (Object) this, packet);
    }

    @Inject(method = "handleContainerSetSlot", at = @At("TAIL"))
    private void cdr$updatedSlot(ClientboundContainerSetSlotPacket packet, CallbackInfo callback) {
        WarehouseCapture.slot((ClientPacketListener) (Object) this, packet);
    }
}
