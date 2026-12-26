package com.calcite.dumper.worker;

import com.calcite.dumper.MenuRuntime;
import com.mojang.authlib.GameProfile;
import java.util.OptionalInt;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import net.neoforged.neoforge.common.util.FakePlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** FakePlayer normally discards openMenu. Use NeoForge's actual open and init sequence. */
@Mixin(FakePlayer.class)
abstract class MenuPlayerMixin extends ServerPlayer {
    private MenuPlayerMixin(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation info) {
        super(server, level, profile, info);
    }

    @Inject(method = "openMenu", at = @At("HEAD"), cancellable = true)
    private void calxforge$open(MenuProvider provider, CallbackInfoReturnable<OptionalInt> ci) {
        if (MenuRuntime.canOpen(this)) ci.setReturnValue(super.openMenu(provider));
    }
}
