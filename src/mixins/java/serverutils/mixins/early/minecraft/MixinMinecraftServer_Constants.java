package serverutils.mixins.early.minecraft;

import net.minecraft.server.MinecraftServer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

import serverutils.ServerUtilitiesConfig;

@Mixin(MinecraftServer.class)
public abstract class MixinMinecraftServer_Constants {

    @ModifyConstant(method = "run", remap = false, constant = @Constant(longValue = 2000L, ordinal = 0))
    private long serverutilities$modifyOverloadThreshold(long original) {
        return ServerUtilitiesConfig.improved_tick_loop.overload_threshold;
    }

    @ModifyConstant(method = "run", remap = false, constant = @Constant(longValue = 2000L, ordinal = 1))
    private long serverutilities$modifyMaxCatchUpTime(long original) {
        return Math.max(
                ServerUtilitiesConfig.improved_tick_loop.max_catch_up_time,
                ServerUtilitiesConfig.improved_tick_loop.overload_threshold);
    }

    @ModifyConstant(method = "run", remap = false, constant = @Constant(longValue = 15000L))
    private long serverutilities$modifyOverloadWarningInterval(long original) {
        return ServerUtilitiesConfig.improved_tick_loop.overload_warning_interval;
    }
}
