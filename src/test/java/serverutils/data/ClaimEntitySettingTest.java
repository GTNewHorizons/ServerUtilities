package serverutils.data;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import serverutils.lib.EnumTeamStatus;
import serverutils.lib.data.ForgeTeam;

public class ClaimEntitySettingTest {

    @Test
    public void teamsSavedBeforeTheSettingStayProtected() {
        ServerUtilitiesTeamData data = new ServerUtilitiesTeamData(mock(ForgeTeam.class));
        NBTTagCompound old = data.serializeNBT();
        old.removeTag("InteractWithEntities");
        data.deserializeNBT(old);
        assertEquals(EnumTeamStatus.ALLY, data.getInteractWithEntitiesStatus());
    }

    @Test
    public void settingIsSaved() {
        ServerUtilitiesTeamData data = new ServerUtilitiesTeamData(mock(ForgeTeam.class));
        NBTTagCompound nbt = data.serializeNBT();
        nbt.setString("InteractWithEntities", EnumTeamStatus.NONE.getName());
        data.deserializeNBT(nbt);
        assertEquals(EnumTeamStatus.NONE, data.getInteractWithEntitiesStatus());
        assertEquals(EnumTeamStatus.NONE.getName(), data.serializeNBT().getString("InteractWithEntities"));
    }
}
