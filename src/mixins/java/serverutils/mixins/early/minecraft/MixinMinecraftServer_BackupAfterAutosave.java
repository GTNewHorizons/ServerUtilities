package serverutils.mixins.early.minecraft;

import net.minecraft.server.MinecraftServer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import serverutils.task.backup.BackupTask;

@Mixin(MinecraftServer.class)
public abstract class MixinMinecraftServer_BackupAfterAutosave {

    @Shadow
    private boolean worldIsBeingDeleted;

    // A scheduled backup waiting for this save uses it instead of saving the worlds again
    @Inject(
            method = "tick",
            require = 1,
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;saveAllWorlds(Z)V",
                    shift = At.Shift.AFTER))
    private void serverutilities$backupAfterAutosave(CallbackInfo ci) {
        if (!worldIsBeingDeleted) BackupTask.onAutosave((MinecraftServer) (Object) this);
    }
}
