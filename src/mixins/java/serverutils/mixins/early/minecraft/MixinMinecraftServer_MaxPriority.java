package serverutils.mixins.early.minecraft;

import net.minecraft.server.MinecraftServer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class MixinMinecraftServer_MaxPriority {

    @Inject(method = "run", remap = false, at = @At("HEAD"))
    private void setMaxPriority(CallbackInfo ci) {
        Thread.currentThread().setPriority(Thread.MAX_PRIORITY);
    }
}
