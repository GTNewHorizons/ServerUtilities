package serverutils.mixins.late.nei;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import codechicken.nei.PlayerSave;
import serverutils.task.backup.PlayerFileGuard;

@Mixin(value = PlayerSave.class, remap = false)
public class MixinPlayerSave_BackupPlayerFiles {

    @Shadow
    public String username;

    @Shadow
    private boolean isDirty;

    // Called every player tick; NEI writes the file on the first tick after a setting changed
    @Inject(method = "save", at = @At("HEAD"), require = 1)
    private void serverutilities$copyForBackup(CallbackInfo ci) {
        if (isDirty) PlayerFileGuard.onPlayerSave(null, username);
    }
}
