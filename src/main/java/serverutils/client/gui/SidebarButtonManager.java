package serverutils.client.gui;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.IResourceManagerReloadListener;
import net.minecraft.util.ResourceLocation;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import serverutils.ServerUtilities;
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
                                    try {
                                        applyButtonConfig(button, buttonConfig);
                                        applyGroupOverride(button, buttonConfig, groupMap);
                                    } catch (RuntimeException ex) {
                                        ServerUtilities.LOGGER.warn(
                                                "Ignoring invalid sidebar button config for {}: {}",
                                                button.id,
                                                buttonConfig);
                                    }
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
            if (!group.getButtons().isEmpty()) {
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
        if (o.has("priority")) button.setPriority(Math.max(o.get("priority").getAsInt(), 0));
    }

    /** Moves a button into the group that the player dropped it on. */
    private static void applyGroupOverride(SidebarButton button, JsonElement e,
            Map<ResourceLocation, SidebarButtonGroup> groupMap) {
        if (!e.isJsonObject() || !e.getAsJsonObject().has(GROUP)) return;

        SidebarButtonGroup group = groupMap.get(new ResourceLocation(e.getAsJsonObject().get(GROUP).getAsString()));

        moveToGroup(button, group);
    }

    private static void moveToGroup(SidebarButton button, SidebarButtonGroup group) {
        if (group == null || group == button.getGroup()) return;

        button.getGroup().getButtons().remove(button);
        group.getButtons().add(button);
        button.setGroup(group);
    }

    /** One line of the sidebar: a group in GROUPED placement, or every group together (group is null) otherwise. */
    public static class Line {

        public final SidebarButtonGroup group;
        public final List<SidebarButton> buttons = new ArrayList<>();

        Line(SidebarButtonGroup group) {
            this.group = group;
        }

        boolean contains(SidebarButtonGroup g) {
            return group == null || group == g;
        }
    }

    /**
     * The visible buttons of every line, in display order. A button with a priority goes into that exact slot of its
     * line (1 = first), the rest fill the free slots in their default order, and a priority past the end goes last.
     */
    public List<Line> getLines(EnumPlacement placement) {
        List<Line> lines = new ArrayList<>();

        for (SidebarButtonGroup group : groups) {
            if (lines.isEmpty() || placement == EnumPlacement.GROUPED) {
                lines.add(new Line(placement == EnumPlacement.GROUPED ? group : null));
            }
            for (SidebarButton button : group.getButtons()) {
                if (button.isActuallyVisible()) lines.get(lines.size() - 1).buttons.add(button);
            }
        }

        for (Line line : lines) {
            sortByPriority(line.buttons);
        }

        return lines;
    }

    private static void sortByPriority(List<SidebarButton> line) {
        SidebarButton[] slots = new SidebarButton[line.size()];
        List<SidebarButton> pinned = new ArrayList<>();
        List<SidebarButton> free = new ArrayList<>();

        for (SidebarButton button : line) {
            (button.getPriority() > 0 ? pinned : free).add(button);
        }

        pinned.sort(Comparator.comparingInt(SidebarButton::getPriority));
        int slot = -1;

        for (int i = 0; i < pinned.size(); i++) {
            // The wanted slot, but never before the previous pinned button
            int wanted = Math.max(pinned.get(i).getPriority() - 1, slot + 1);
            slot = Math.min(wanted, slots.length - (pinned.size() - i));
            slots[slot] = pinned.get(i);
        }

        int next = 0;

        for (int i = 0; i < slots.length; i++) {
            if (slots[i] == null) slots[i] = free.get(next++);
        }

        line.clear();
        Collections.addAll(line, slots);
    }

    private Line getLine(SidebarButton button, EnumPlacement placement) {
        for (Line line : getLines(placement)) {
            if (line.buttons.contains(button)) return line;
        }

        return null;
    }

    /**
     * Pins the buttons of a line to the given visible order. Hidden buttons (turned off, op-only, missing on this
     * server) are numbered too and keep their spot, so their place isn't lost when they show up again.
     */
    private void applyOrder(Line line, List<SidebarButton> order) {
        List<SidebarButton> all = new ArrayList<>();

        for (SidebarButtonGroup group : groups) {
            if (line.contains(group)) all.addAll(group.getButtons());
        }

        sortByPriority(all);

        // Fit the new visible order into the visible spots, hidden buttons stay where they are
        int next = 0;

        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).isActuallyVisible()) all.set(i, order.get(next++));
        }

        for (int i = 0; i < all.size(); i++) {
            all.get(i).setPriority(i + 1);
        }
    }

    /** Moves a button one slot up (-1) or down (1) within its line. */
    public void moveButton(SidebarButton button, int offset) {
        Line line = getLine(button, ServerUtilitiesClientConfig.sidebar_placement);
        if (line == null) return;

        int index = line.buttons.indexOf(button);
        if (index + offset < 0 || index + offset >= line.buttons.size()) return;

        List<SidebarButton> order = new ArrayList<>(line.buttons);
        Collections.swap(order, index, index + offset);
        applyOrder(line, order);
    }

    /**
     * Drops a button before or after another one. In GROUPED placement a drop on another group's column also moves the
     * button into that group.
     */
    public void dropButton(SidebarButton moved, SidebarButton target, boolean after, EnumPlacement placement) {
        if (moved == target || !moved.isActuallyVisible() || !target.isActuallyVisible()) return;

        SidebarButtonGroup oldGroup = moved.getGroup();

        if (placement == EnumPlacement.GROUPED && oldGroup != target.getGroup()) {
            moveToGroup(moved, target.getGroup());
            Line oldLine = getLines(placement).stream().filter(l -> l.group == oldGroup).findFirst().orElse(null);
            if (oldLine != null) applyOrder(oldLine, oldLine.buttons);
        }

        Line line = getLine(moved, placement);
        List<SidebarButton> order = new ArrayList<>(line.buttons);
        order.remove(moved);
        order.add(order.indexOf(target) + (after ? 1 : 0), moved);
        applyOrder(line, order);
    }

    /** Clears the order and the group changes, so every button goes back to its mod's default place. */
    public void resetOrder() {
        List<SidebarButton> all = new ArrayList<>();

        for (SidebarButtonGroup group : groups) {
            all.addAll(group.getButtons());
        }

        for (SidebarButton button : all) {
            button.setPriority(0);
            if (!groups.contains(button.group)) groups.add(button.group);
            moveToGroup(button, button.group);
        }

        groups.removeIf(group -> group.getButtons().isEmpty());
        groups.sort(null);

        for (SidebarButtonGroup group : groups) {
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

                if (button.getPriority() > 0 || button.getGroup() != button.group) {
                    JsonObject o3 = new JsonObject();
                    o3.addProperty("enabled", button.getConfig());

                    if (button.getPriority() > 0) {
                        o3.addProperty("priority", button.getPriority());
                    }

                    if (button.getGroup() != button.group) {
                        o3.addProperty(GROUP, button.getGroup().getId().toString());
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
