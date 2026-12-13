package serverutils.client.gui;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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
    private static final int MAX_PRIORITY = 20;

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

                                if (sidebarButtonConfig.has(button.id.getResourceDomain())) {
                                    JsonElement e = sidebarButtonConfig.get(button.id.getResourceDomain());

                                    if (e.isJsonObject() && e.getAsJsonObject().has(button.id.getResourcePath())) {
                                        applyButtonConfig(button, e.getAsJsonObject().get(button.id.getResourcePath()));
                                    }
                                } else if (sidebarButtonConfig.has(button.id.toString())) {
                                    applyButtonConfig(button, sidebarButtonConfig.get(button.id.toString()));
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

    private static void applyButtonConfig(SidebarButton button, JsonElement e) {
        if (!e.isJsonObject()) {
            button.setConfig(e.getAsBoolean());
            return;
        }

        JsonObject o = e.getAsJsonObject();
        if (o.has("enabled")) button.setConfig(o.get("enabled").getAsBoolean());
        if (o.has("priority")) button.setPriority(MathHelper.clamp_int(o.get("priority").getAsInt(), 0, MAX_PRIORITY));
    }

    /**
     * Visible buttons split into lines: one per group when grouped, otherwise a single line. A button with a priority
     * is moved to that exact slot of its line (1 = first), the rest fill the free slots in their default order.
     */
    public List<List<SidebarButton>> getButtonLines(EnumPlacement placement) {
        List<List<SidebarButton>> lines = new ArrayList<>();

        for (SidebarButtonGroup group : groups) {
            if (lines.isEmpty() || placement == EnumPlacement.GROUPED) lines.add(new ArrayList<>());
            for (SidebarButton button : group.getButtons()) {
                if (button.isActuallyVisible()) lines.get(lines.size() - 1).add(button);
            }
        }

        for (List<SidebarButton> line : lines) {
            List<SidebarButton> prioritized = line.stream().filter(b -> b.getPriority() > 0)
                    .sorted(Comparator.comparingInt(SidebarButton::getPriority)).collect(Collectors.toList());
            line.removeAll(prioritized);
            for (SidebarButton b : prioritized) {
                line.add(MathHelper.clamp_int(b.getPriority() - 1, 0, line.size()), b);
            }
        }

        return lines;
    }

    /**
     * Moves a button one slot up (-1) or down (1) within its line, then pins every button of that line to its new slot
     * so the order is kept on the next load.
     */
    public void moveButton(SidebarButton button, int offset) {
        for (List<SidebarButton> line : getButtonLines(ServerUtilitiesClientConfig.sidebar_placement)) {
            int index = line.indexOf(button);
            if (index == -1) continue;
            if (index + offset < 0 || index + offset >= line.size()) return;

            Collections.swap(line, index, index + offset);
            for (int i = 0; i < line.size(); i++) {
                line.get(i).setPriority(i < MAX_PRIORITY ? i + 1 : 0);
            }
            return;
        }
    }

    public void resetOrder() {
        for (SidebarButtonGroup group : groups) {
            for (SidebarButton button : group.getButtons()) {
                button.setPriority(0);
            }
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

                if (button.getPriority() > 0) {
                    JsonObject o3 = new JsonObject();
                    o3.addProperty("enabled", button.getConfig());
                    o3.addProperty("priority", button.getPriority());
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
