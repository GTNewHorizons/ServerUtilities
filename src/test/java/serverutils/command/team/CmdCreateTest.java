package serverutils.command.team;

import static org.junit.Assert.*;

import org.junit.Test;

import serverutils.lib.data.ForgeTeam;

public class CmdCreateTest {

    @Test
    public void teamIdValidation() {
        for (char c = 0; c < Character.MAX_VALUE; c++) {
            String id = "a" + c;
            assertEquals(ForgeTeam.TEAM_ID_PATTERN.matcher(id).matches(), CmdCreate.isValidTeamID(id));
        }
    }
}
