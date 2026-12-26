package serverutils.mixins.early.forge;

import java.util.ArrayList;
import java.util.Hashtable;

import net.minecraftforge.common.DimensionManager;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import serverutils.task.backup.BackupRoutine;

@Mixin(value = DimensionManager.class, remap = false)
public abstract class MixinDimensionManager_BackupDeferUnload {

    @Shadow
    private static ArrayList<Integer> unloadQueue;

    // Unloading saves the world first, which does nothing while a backup has saving suspended
    @Inject(method = "unloadWorlds", at = @At("HEAD"), require = 1)
    private static void serverutilities$deferDuringBackup(Hashtable<Integer, long[]> worldTickTimes, CallbackInfo ci) {
        BackupRoutine.deferUnloads(unloadQueue);
    }
}
