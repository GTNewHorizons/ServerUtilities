package serverutils.lib.icon;

import static org.junit.Assert.*;

import org.junit.Test;

import com.google.gson.JsonPrimitive;

public class IconTest {

    @Test
    public void idsOnlyNameGameResources() {
        for (String scheme : new String[] { "http", "https", "file" }) {
            String id = scheme + "://localhost/icon";
            assertSame(id, AtlasSpriteIcon.class, Icon.getIcon(id).getClass());
            assertSame(id, ImageIcon.class, Icon.getIcon(id + ".png").getClass());
            assertSame(id, ImageIcon.class, Icon.getIcon(new JsonPrimitive(id + ".png")).getClass());
            assertSame(id, ImageIcon.class, Icon.getIcon(id + ".png; padding=0").getClass());
            assertSame(id, ImageIcon.class, ((PartIcon) Icon.getIcon("part:" + id + ".png")).parent.getClass());
        }
    }

    @Test
    public void resourceIdsAreKept() {
        ImageIcon icon = (ImageIcon) Icon.getIcon("serverutilities:textures/gui/teams.png");
        assertEquals("serverutilities", icon.texture.getResourceDomain());
        assertEquals("textures/gui/teams.png", icon.texture.getResourcePath());
        assertTrue(Icon.getIcon("").isEmpty());
        assertTrue(Icon.getIcon("none").isEmpty());
    }
}
