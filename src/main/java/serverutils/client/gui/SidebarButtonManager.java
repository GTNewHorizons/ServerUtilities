package serverutils.client.gui;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.IResourceManagerReloadListener;
import net.minecraft.util.MathHelper;
import net.minecraft.util.ResourceLocation;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import serverutils.ServerUtilitiesConfig;
import serverutils.client.EnumPlacement;
import serverutils.client.ServerUtilitiesClient;
import serverutils.client.ServerUtilitiesClientConfig;
import serverutils.events.SidebarButtonCreatedEvent;
import serverutils.lib.io.DataReader;
import serverutils.lib.util.JsonUtils;

public enum SidebarButtonManager implements IResourceManagerReloadListener {

    INSTANCE;

    public final List<SidebarButtonGroup> groups = new ArrayList<>();
    private static final String SIDEBAR_BUTTONS_FILE = "sidebar_buttons.json";
    private static final String POSITION = "position";
    private static final String GROUP = "group";
    private static final int MAX_PRIORITY = 100;

    @Override
    public void onResourceManagerReload(IResourceManager manager) {
        groups.clear();

        JsonElement element = DataReader.get(
                new File(
                        Minecraft.getMinecraft().mcDataDir,
                        ServerUtilitiesClient.CLIENT_FOLDER + SIDEBAR_BUTTONS_FILE))
                .safeJson();
        JsonObject sidebarButtonConfig;

        if (element.isJsonObject()) {
            sidebarButtonConfig = element.getAsJsonObject();
            if (sidebarButtonConfig.has(POSITION)) {
                JsonObject o = sidebarButtonConfig.get(POSITION).getAsJsonObject();
                if (o.has("posX") && o.has("posY")) {
                    GuiSidebar.dragOffsetX = o.get("posX").getAsInt();
                    GuiSidebar.dragOffsetY = o.get("posY").getAsInt();
                }
            }
        } else {
            sidebarButtonConfig = new JsonObject();
        }

        Map<ResourceLocation, SidebarButtonGroup> groupMap = new HashMap<>();

        for (String domain : manager.getResourceDomains()) {
            try {
                for (IResource resource : manager
                        .getAllResources(new ResourceLocation(domain, "sidebar_button_groups.json"))) {
                    JsonElement json = DataReader.get(resource).json();

                    for (Map.Entry<String, JsonElement> entry : json.getAsJsonObject().entrySet()) {
                        if (entry.getValue().isJsonObject()) {
                            JsonObject groupJson = entry.getValue().getAsJsonObject();
                            int y = 0;

                            if (groupJson.has("y")) {
                                y = groupJson.get("y").getAsInt();
                            }

                            SidebarButtonGroup group = new SidebarButtonGroup(
                                    new ResourceLocation(domain, entry.getKey()),
                                    y);
                            groupMap.put(group.getId(), group);
                        }
                    }
                }
            } catch (Exception ex) {
                if (!(ex instanceof FileNotFoundException)) {
                    ex.printStackTrace();
                }
            }
        }

        for (String domain : manager.getResourceDomains()) {
            try {
                for (IResource resource : manager.getAllResources(new ResourceLocation(domain, SIDEBAR_BUTTONS_FILE))) {
                    JsonElement json = DataReader.get(resource).json();

                    if (json.isJsonObject()) {
                        for (Map.Entry<String, JsonElement> entry : json.getAsJsonObject().entrySet()) {
                            if (entry.getValue().isJsonObject()) {
                                JsonObject buttonJson = entry.getValue().getAsJsonObject();

                                if (!buttonJson.has("group")) {
                                    continue;
                                }

                                if (!ServerUtilitiesConfig.debugging.dev_sidebar_buttons && buttonJson.has("dev_only")
                                        && buttonJson.get("dev_only").getAsBoolean()) {
                                    continue;
                                }

                                SidebarButtonGroup group = groupMap
                                        .get(new ResourceLocation(buttonJson.get("group").getAsString()));

                                if (group == null) {
                                    continue;
                                }

                                SidebarButton button = new SidebarButton(
                                        new ResourceLocation(domain, entry.getKey()),
                                        group,
                                        buttonJson);

                                group.getButtons().add(button);

                                JsonElement buttonConfig = getButtonConfig(sidebarButtonConfig, button.id);

                                if (buttonConfig != null) {
                                    applyButtonConfig(button, buttonConfig);
                                    applyGroupOverride(button, buttonConfig, groupMap);
                                }
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                if (!(ex instanceof FileNotFoundException)) {
                    ex.printStackTrace();
                }
            }
        }

        for (SidebarButtonGroup group : groupMap.values()) {
            if (!group.getButtons().isEmpty() || group.isKeepWhenEmpty()) {
                group.getButtons().sort(null);
                groups.add(group);
            }
        }

        groups.sort(null);

        for (SidebarButtonGroup group : groups) {
            for (SidebarButton button : group.getButtons()) {
                new SidebarButtonCreatedEvent(button).post();
            }
        }

        saveConfig();
    }

    /** The saved config for one button, or null when the player never changed it. */
    private static JsonElement getButtonConfig(JsonObject config, ResourceLocation id) {
        if (config.has(id.getResourceDomain())) {
            JsonElement e = config.get(id.getResourceDomain());

            if (e.isJsonObject() && e.getAsJsonObject().has(id.getResourcePath())) {
                return e.getAsJsonObject().get(id.getResourcePath());
            }
        } else if (config.has(id.toString())) {
            return config.get(id.toString());
        }

        return null;
    }

    private static void applyButtonConfig(SidebarButton button, JsonElement e) {
        if (!e.isJsonObject()) {
            button.setConfig(e.getAsBoolean());
            return;
        }

        JsonObject o = e.getAsJsonObject();
        if (o.has("enabled")) button.setConfig(o.get("enabled").getAsBoolean());
        if (o.has("priority")) button.setPriority(MathHelper.clamp_int(o.get("priority").getAsInt(), 0, MAX_PRIORITY));
    }

    /** Moves a button into the group that the player dropped it on. */
    private static void applyGroupOverride(SidebarButton button, JsonElement e,
            Map<ResourceLocation, SidebarButtonGroup> groupMap) {
        if (!e.isJsonObject() || !e.getAsJsonObject().has(GROUP)) return;

        SidebarButtonGroup group = groupMap.get(new ResourceLocation(e.getAsJsonObject().get(GROUP).getAsString()));

        moveToGroup(button, group);
    }

    /** Moves a button into another group. The old group keeps its column as an empty drop target. */
    public static void moveToGroup(SidebarButton button, SidebarButtonGroup group) {
        if (group == null || group == button.group) return;

        button.group.setKeepWhenEmpty(true);
        button.group.getButtons().remove(button);
        group.getButtons().add(button);
        button.group = group;
    }

    /** One line of the sidebar: a group in GROUPED placement, or the single line otherwise. */
    public static class Line {

        public final SidebarButtonGroup group;
        public final List<SidebarButton> buttons;

        Line(SidebarButtonGroup group, List<SidebarButton> buttons) {
            this.group = group;
            this.buttons = buttons;
        }
    }

    /**
     * Buttons of every line in saved order, hidden ones included. In GROUPED placement a group that the player emptied
     * keeps its line, so the empty column stays a drop target.
     */
    public List<Line> getLines(EnumPlacement placement) {
        List<Line> lines = new ArrayList<>();

        if (placement == EnumPlacement.GROUPED) {
            for (SidebarButtonGroup group : groups) {
                if (group.getButtons().isEmpty() && !group.isKeepWhenEmpty()) continue;

                List<SidebarButton> line = new ArrayList<>(group.getButtons());
                sortByPriority(line);
                lines.add(new Line(group, line));
            }
        } else {
            List<SidebarButton> line = new ArrayList<>();

            for (SidebarButtonGroup group : groups) {
                line.addAll(group.getButtons());
            }

            sortByPriority(line);
            lines.add(new Line(null, line));
        }

        return lines;
    }

    /** The same lines, but only the buttons that are shown. */
    public List<List<SidebarButton>> getVisibleLines(EnumPlacement placement) {
        List<List<SidebarButton>> lines = new ArrayList<>();

        for (Line line : getLines(placement)) {
            lines.add(visibleOrderOf(line.buttons));
        }

        return lines;
    }

    /** Puts each button with a priority into its slot (1 = first). Buttons without a priority fill the free slots. */
    public static void sortByPriority(List<SidebarButton> line) {
        if (line.size() < 2) return;

        SidebarButton[] slots = new SidebarButton[line.size()];
        List<SidebarButton> free = new ArrayList<>();

        for (SidebarButton button : line) {
            int slot = button.getPriority() - 1;

            if (slot >= 0 && slot < slots.length && slots[slot] == null) {
                slots[slot] = button;
            } else {
                free.add(button);
            }
        }

        int next = 0;

        for (int i = 0; i < slots.length; i++) {
            if (slots[i] == null) {
                slots[i] = free.get(next++);
            }
        }

        line.clear();

        for (SidebarButton button : slots) {
            line.add(button);
        }
    }

    public static List<SidebarButton> visibleOrderOf(List<SidebarButton> line) {
        List<SidebarButton> order = new ArrayList<>(line.size());

        for (SidebarButton button : line) {
            if (button.isActuallyVisible()) {
                order.add(button);
            }
        }

        return order;
    }

    /** Writes the visible order as priorities. Hidden buttons keep their place in the line. */
    public static void applyOrder(List<SidebarButton> line, List<SidebarButton> order) {
        List<SidebarButton> result = new ArrayList<>(line.size());
        int next = 0;

        for (SidebarButton button : line) {
            result.add(button.isActuallyVisible() && next < order.size() ? order.get(next++) : button);
        }

        for (int i = 0; i < result.size(); i++) {
            result.get(i).setPriority(i + 1);
        }
    }

    /** Gives every button of the group a priority without gaps, so the order stays correct after a button leaves it. */
    public static void renumber(SidebarButtonGroup group) {
        List<SidebarButton> line = new ArrayList<>(group.getButtons());
        sortByPriority(line);
        applyOrder(line, visibleOrderOf(line));
    }

    /** Moves a button one slot up (-1) or down (1) within its line. */
    public void moveButton(SidebarButton button, int offset) {
        for (Line line : getLines(ServerUtilitiesClientConfig.sidebar_placement)) {
            List<SidebarButton> order = visibleOrderOf(line.buttons);
            int index = order.indexOf(button);

            if (index < 0) continue;

            int target = index + offset;

            if (target < 0 || target >= order.size()) return;

            Collections.swap(order, index, target);
            applyOrder(line.buttons, order);
            return;
        }
    }

    /** Clears the order and the column changes, so every button goes back to its mod's default place. */
    public void resetOrder() {
        List<SidebarButton> all = new ArrayList<>();

        for (SidebarButtonGroup group : groups) {
            all.addAll(group.getButtons());
        }

        for (SidebarButton button : all) {
            button.setPriority(0);

            if (button.group != button.getDefaultGroup()) {
                button.group.getButtons().remove(button);
                button.getDefaultGroup().getButtons().add(button);
                button.group = button.getDefaultGroup();
            }
        }

        for (SidebarButtonGroup group : groups) {
            group.setKeepWhenEmpty(false);
            group.getButtons().sort(null);
        }
    }

    public void saveConfig() {
        JsonObject o = new JsonObject();

        for (SidebarButtonGroup group : groups) {
            for (SidebarButton button : group.getButtons()) {
                JsonObject o1 = o.getAsJsonObject(button.id.getResourceDomain());

                if (o1 == null) {
                    o1 = new JsonObject();
                    o.add(button.id.getResourceDomain(), o1);
                }

                if (button.getPriority() > 0 || button.group != button.getDefaultGroup()) {
                    JsonObject o3 = new JsonObject();
                    o3.addProperty("enabled", button.getConfig());

                    if (button.getPriority() > 0) {
                        o3.addProperty("priority", button.getPriority());
                    }

                    if (button.group != button.getDefaultGroup()) {
                        o3.addProperty(GROUP, button.group.getId().toString());
                    }

                    o1.add(button.id.getResourcePath(), o3);
                } else {
                    o1.addProperty(button.id.getResourcePath(), button.getConfig());
                }
            }
        }
        JsonObject o2 = o.getAsJsonObject(POSITION);

        if (o2 == null) {
            o2 = new JsonObject();
            o.add(POSITION, o2);
        }

        o2.addProperty("posX", String.valueOf(GuiSidebar.dragOffsetX));
        o2.addProperty("posY", String.valueOf(GuiSidebar.dragOffsetY));

        JsonUtils.toJsonSafe(
                new File(
                        Minecraft.getMinecraft().mcDataDir,
                        ServerUtilitiesClient.CLIENT_FOLDER + SIDEBAR_BUTTONS_FILE),
                o);
    }
}
