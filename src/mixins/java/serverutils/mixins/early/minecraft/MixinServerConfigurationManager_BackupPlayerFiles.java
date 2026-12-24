package serverutils.mixins.early.minecraft;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.management.ServerConfigurationManager;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import serverutils.task.backup.PlayerFileGuard;

@Mixin(ServerConfigurationManager.class)
public abstract class MixinServerConfigurationManager_BackupPlayerFiles {

    // Also writes stats/<uuid>.json, which the SaveHandler hook doesn't cover
    @Inject(method = "writePlayerData", at = @At("HEAD"), require = 1)
    private void serverutilities$copyForBackup(EntityPlayerMP player, CallbackInfo ci) {
        PlayerFileGuard.onPlayerSave(player.getUniqueID(), player.getCommandSenderName());
    }
}
