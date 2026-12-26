package serverutils.lib.data;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

import net.minecraft.server.MinecraftServer;

import org.junit.Test;

public class UniverseTeamLookupTest {

    @Test
    public void exactIdIsPreferredOverUid() {
        Universe universe = new Universe(mock(MinecraftServer.class));
        ForgeTeam named = new ForgeTeam(universe, (short) 3, "cafe", TeamType.SERVER);
        ForgeTeam other = new ForgeTeam(universe, (short) 0xCAFE, "other", TeamType.SERVER);
        ForgeTeam byUid = new ForgeTeam(universe, (short) 0xBEEF, "third", TeamType.SERVER);
        universe.addTeam(named);
        universe.addTeam(other);
        universe.addTeam(byUid);

        assertSame(named, universe.getTeam("cafe"));
        assertSame(other, universe.getTeam("other"));
        assertSame(other, universe.getTeam((short) 0xCAFE));
        assertSame(byUid, universe.getTeam("beef"));
    }
}
