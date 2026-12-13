package serverutils.client.gui;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.util.ResourceLocation;

public class SidebarButtonGroup implements Comparable<SidebarButtonGroup> {

    private final ResourceLocation id;
    private final int y;
    private final List<SidebarButton> buttons;
    private boolean keepWhenEmpty;

    public SidebarButtonGroup(ResourceLocation _id, int _y) {
        id = _id;
        y = _y;
        buttons = new ArrayList<>();
    }

    public ResourceLocation getId() {
        return id;
    }

    public int getY() {
        return y;
    }

    public List<SidebarButton> getButtons() {
        return buttons;
    }

    /** True when the player moved buttons out of this group, so its column stays as an empty drop target. */
    public boolean isKeepWhenEmpty() {
        return keepWhenEmpty;
    }

    public void setKeepWhenEmpty(boolean value) {
        keepWhenEmpty = value;
    }

    @Override
    public int compareTo(SidebarButtonGroup group) {
        return getY() - group.getY();
    }
}
