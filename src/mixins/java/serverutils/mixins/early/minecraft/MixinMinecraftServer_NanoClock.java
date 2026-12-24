package serverutils.mixins.early.minecraft;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import net.minecraft.command.ICommandSender;
import net.minecraft.crash.CrashReport;
import net.minecraft.network.ServerStatusResponse;
import net.minecraft.profiler.IPlayerUsage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ReportedException;
import net.minecraft.world.WorldServer;

import org.apache.logging.log4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.StartupQuery;

/*
 * Lower priority is to let @Inject / @WrapOperation mixins targeting startServer(), tick(), stopServer(), etc. apply
 * cleanly on top
 */
@Mixin(value = MinecraftServer.class, priority = 900)
public abstract class MixinMinecraftServer_NanoClock implements ICommandSender, Runnable, IPlayerUsage {

    @Unique
    private static final long NANOS_PER_TICK = 50_000_000L; // 50 ms (20 TPS)
    @Unique
    private static final long NANOS_PER_MILLI = 1_000_000L;

    @Unique
    private long serverutilities$catchupTicks = 0L;

    /**
     * @author nimuck
     * @reason Replace ms Thread.sleep loop with ns park/spin tick loop and remove vanilla's unconditional 1ms sleep
     *         (MC-121196)
     */
    @Overwrite(remap = false)
    @Override
    public void run() {
        try {
            if (this.startServer()) {
                FMLCommonHandler.instance().handleServerStarted();

                // Keep getSystemTimeMillis() for MixinMinecraftServer_MaxTickTime's @Redirect
                getSystemTimeMillis();

                this.field_147147_p.func_151315_a(new ChatComponentText(this.motd));
                this.field_147147_p
                        .func_151321_a(new ServerStatusResponse.MinecraftProtocolVersionIdentifier("1.7.10", 5));
                this.func_147138_a(this.field_147147_p);

                // See ServerUtilitiesConfig.ImprovedTickLoop for info
                // TimeUnit.MILLISECONDS.toNanos is to prevent javac constant folding
                final long overloadThreshold = TimeUnit.MILLISECONDS.toNanos(2000L);
                final long maxCatchUpTime = TimeUnit.MILLISECONDS.toNanos(2000L);
                final long warningInterval = TimeUnit.MILLISECONDS.toNanos(15000L);
                final long spinTimeNanos = 1_000_000L; // 1 ms spin window

                long nextTickStart = System.nanoTime();
                // Suppresses false overload warnings immediately after world startup
                long lastOverloadWarning = nextTickStart + overloadThreshold + warningInterval;

                while (this.serverRunning) {
                    long now = System.nanoTime();
                    long nanosBehind = now - nextTickStart;

                    if (nanosBehind > overloadThreshold) {
                        if (nanosBehind > maxCatchUpTime) {
                            nextTickStart = now - maxCatchUpTime;
                            nanosBehind = maxCatchUpTime;
                        }

                        this.serverutilities$catchupTicks = nanosBehind / NANOS_PER_TICK;

                        if (now - lastOverloadWarning >= warningInterval) {
                            logger.warn(
                                    "Can't keep up! Attempting to catch up by {} ticks ({} ms)",
                                    this.serverutilities$catchupTicks,
                                    nanosBehind / NANOS_PER_MILLI);
                            lastOverloadWarning = now;
                        }
                    }

                    nextTickStart += NANOS_PER_TICK;

                    if (this.worldServers[0].areAllPlayersAsleep()) {
                        this.tick();
                        this.serverutilities$catchupTicks = 0L;
                        nextTickStart = System.nanoTime() + NANOS_PER_TICK;
                    } else {
                        this.tick();
                    }

                    // Keep watchdog currentTime updated every tick
                    getSystemTimeMillis();

                    if (this.serverutilities$catchupTicks > 0L) {
                        this.serverutilities$catchupTicks -= 1L;
                    }

                    if (this.serverutilities$catchupTicks == 0L) {
                        while ((now = System.nanoTime()) < nextTickStart) {
                            long remaining = nextTickStart - now;
                            if (remaining > spinTimeNanos) {
                                LockSupport.parkNanos(remaining); // Park nanos tends to unpark about 70-90 micros early
                            }
                        }
                    }

                    this.serverIsRunning = true;
                }

                FMLCommonHandler.instance().handleServerStopping();
                FMLCommonHandler.instance().expectServerStopped();
            } else {
                FMLCommonHandler.instance().expectServerStopped();
                this.finalTick(null);
            }
        } catch (StartupQuery.AbortedException abort) {
            FMLCommonHandler.instance().expectServerStopped();
        } catch (Throwable throwable) {
            logger.error("Encountered an unexpected exception", throwable);
            CrashReport crashreport;
            if (throwable instanceof ReportedException) {
                crashreport = this.addServerInfoToCrashReport(((ReportedException) throwable).getCrashReport());
            } else {
                crashreport = this
                        .addServerInfoToCrashReport(new CrashReport("Exception in server tick loop", throwable));
            }

            File crashReportFile = new File(
                    new File(this.getDataDirectory(), "crash-reports"),
                    "crash-" + new SimpleDateFormat("yyyy-MM-dd_HH.mm.ss").format(new Date()) + "-server.txt");
            if (crashreport.saveToFile(crashReportFile)) {
                logger.error("This crash report has been saved to: " + crashReportFile.getAbsolutePath());
            } else {
                logger.error("We were unable to save this crash report to disk.");
            }

            FMLCommonHandler.instance().expectServerStopped();
            this.finalTick(crashreport);
        } finally {
            try {
                this.stopServer();
                this.serverStopped = true;
            } catch (Throwable throwable) {
                logger.error("Exception stopping the server", throwable);
            } finally {
                FMLCommonHandler.instance().handleServerStopped();
                this.systemExitNow();
            }
        }
    }

    @Shadow
    @Final
    private static Logger logger;

    @Shadow
    @Final
    private ServerStatusResponse field_147147_p; // statusResponse

    @Shadow
    public WorldServer[] worldServers;

    @Shadow
    private boolean serverRunning;

    @Shadow
    private boolean serverStopped;

    @Shadow
    private String motd;

    @Shadow
    private boolean serverIsRunning;

    @Shadow
    public static long getSystemTimeMillis() {
        throw new AbstractMethodError();
    }

    @Shadow
    protected abstract boolean startServer();

    @Shadow
    protected abstract void func_147138_a(ServerStatusResponse response); // addFaviconToStatusResponse

    @Shadow
    public abstract void tick();

    @Shadow
    protected abstract void finalTick(CrashReport report);

    @Shadow
    public abstract CrashReport addServerInfoToCrashReport(CrashReport report);

    @Shadow
    protected abstract File getDataDirectory();

    @Shadow
    public abstract void stopServer();

    @Shadow
    protected abstract void systemExitNow();
}
