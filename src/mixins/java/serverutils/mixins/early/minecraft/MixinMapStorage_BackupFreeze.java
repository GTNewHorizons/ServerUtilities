package serverutils.mixins.early.minecraft;

import net.minecraft.world.storage.MapStorage;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import serverutils.task.backup.BackupRoutine;

@Mixin(MapStorage.class)
public abstract class MixinMapStorage_BackupFreeze {

    // World saves skip this while a backup has saving suspended, but some mods call it directly (Thaumic Exploration's
    // bound jars). The data stays dirty in memory, and the first world save after the backup writes it.
    @Inject(method = "saveAllData", at = @At("HEAD"), cancellable = true, require = 1)
    private void serverutilities$holdDuringBackup(CallbackInfo ci) {
        if (BackupRoutine.holdDirectSave()) ci.cancel();
    }
}
