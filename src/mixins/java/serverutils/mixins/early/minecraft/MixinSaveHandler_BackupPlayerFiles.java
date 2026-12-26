package serverutils.mixins.early.minecraft;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.storage.SaveHandler;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import serverutils.task.backup.PlayerFileGuard;

@Mixin(SaveHandler.class)
public abstract class MixinSaveHandler_BackupPlayerFiles {

    // Writes playerdata/<uuid>.dat, then the mods' files through PlayerEvent.SaveToFile. Bukkit's Player.saveData()
    // calls this directly.
    @Inject(method = "writePlayerData", at = @At("HEAD"), require = 1)
    private void serverutilities$copyForBackup(EntityPlayer player, CallbackInfo ci) {
        PlayerFileGuard.onPlayerSave(player.getUniqueID(), player.getCommandSenderName());
    }
}
