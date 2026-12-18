package serverutils.client.gui;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.resources.I18n;
import net.minecraft.util.StatCollector;

import cpw.mods.fml.common.registry.LanguageRegistry;
import serverutils.client.EnumSidebarLocation;
import serverutils.client.ServerUtilitiesClientConfig;
import serverutils.lib.gui.GuiHelper;
import serverutils.lib.gui.GuiIcons;
import serverutils.lib.gui.Panel;
import serverutils.lib.gui.SimpleTextButton;
import serverutils.lib.gui.Theme;
import serverutils.lib.gui.misc.GuiButtonListBase;
import serverutils.lib.icon.Color4I;
import serverutils.lib.util.misc.MouseButton;

public class GuiSidebarButtonConfig extends GuiButtonListBase {

    private static final Color4I COLOR_ENABLED = Color4I.rgba(0x5547BF41);
    private static final Color4I COLOR_UNAVAILABLE = Color4I.rgba(0x550094FF);
    private static final Color4I COLOR_DISABLED = Color4I.rgba(0x55BC4242);
    private static final int ARROWS_WIDTH = 11;

    private static class ButtonConfigSidebarButton extends SimpleTextButton {

        private final SidebarButton sidebarButton;
        private final boolean canMoveUp, canMoveDown;
        private String tooltip = "";

        public ButtonConfigSidebarButton(Panel panel, SidebarButton s, boolean up, boolean down) {
            super(panel, I18n.format(s.getLangKey()), s.getIcon());
            sidebarButton = s;
            canMoveUp = up;
            canMoveDown = down;
            setWidth(width + ARROWS_WIDTH);
            if (!LanguageRegistry.instance().getStringLocalization(s.getTooltipLangKey()).isEmpty()) {
                tooltip = I18n.format(s.getTooltipLangKey());
            }
        }

        private int getArrowUnderMouse() {
            if (getMouseX() < getX() + width - ARROWS_WIDTH) return 0;
            if (getMouseY() < getY() + height / 2) return canMoveUp ? -1 : 0;
            return canMoveDown ? 1 : 0;
        }

        @Override
        public void addMouseOverText(List<String> list) {
            int arrow = getArrowUnderMouse();
            if (arrow != 0) {
                list.add(
                        StatCollector.translateToLocal(
                                arrow < 0 ? "serverutilities.sidebar_button.move_up"
                                        : "serverutilities.sidebar_button.move_down"));
                return;
            }

            list.add(
                    sidebarButton.getConfig() ? I18n.format("addServer.resourcePack.enabled")
                            : I18n.format("addServer.resourcePack.disabled"));

            if (!tooltip.isEmpty()) {
                list.add(tooltip);
            }
        }

        @Override
        public void drawBackground(Theme theme, int x, int y, int w, int h) {
            super.drawBackground(theme, x, y, w, h);
            (sidebarButton.getConfig() ? (sidebarButton.isVisible() ? COLOR_ENABLED : COLOR_UNAVAILABLE)
                    : COLOR_DISABLED).draw(x, y, w, h);
        }

        @Override
        public void draw(Theme theme, int x, int y, int w, int h) {
            super.draw(theme, x, y, w, h);

            if (canMoveUp) GuiIcons.UP.draw(x + w - ARROWS_WIDTH, y + 1, 9, 9);
            if (canMoveDown) GuiIcons.DOWN.draw(x + w - ARROWS_WIDTH, y + h - 10, 9, 9);
        }

        @Override
        public void onClicked(MouseButton button) {
            GuiHelper.playClickSound();

            int arrow = getArrowUnderMouse();

            if (arrow != 0) {
                SidebarButtonManager.INSTANCE.moveButton(sidebarButton, arrow);
            } else if (isCtrlKeyDown()) {
                sidebarButton.onClicked(isShiftKeyDown());
                return;
            } else {
                sidebarButton.setConfig(!sidebarButton.getConfig());
            }

            parent.refreshWidgets();
        }
    }

    private static class ButtonResetOrder extends SimpleTextButton {

        public ButtonResetOrder(Panel panel) {
            super(
                    panel,
                    StatCollector.translateToLocal("serverutilities.sidebar_button.reset_order"),
                    GuiIcons.REFRESH);
        }

        @Override
        public void addMouseOverText(List<String> list) {
            list.add(StatCollector.translateToLocal("serverutilities.sidebar_button.reset_order.tooltip"));
        }

        @Override
        public void drawBackground(Theme theme, int x, int y, int w, int h) {
            super.drawBackground(theme, x, y, w, h);
            COLOR_ENABLED.draw(x, y, w, h);
        }

        @Override
        public void onClicked(MouseButton button) {
            GuiHelper.playClickSound();
            SidebarButtonManager.INSTANCE.resetOrder();
            parent.refreshWidgets();
        }
    }

    private static class ButtonResetSidebar extends SimpleTextButton {

        public ButtonResetSidebar(Panel panel) {
            super(panel, StatCollector.translateToLocal("serverutilities.sidebar_button.reset"), GuiIcons.REFRESH);
        }

        @Override
        public void addMouseOverText(List<String> list) {
            list.add(StatCollector.translateToLocal("serverutilities.sidebar_button.reset.tooltip"));
        }

        @Override
        public void drawBackground(Theme theme, int x, int y, int w, int h) {
            super.drawBackground(theme, x, y, w, h);
            COLOR_ENABLED.draw(x, y, w, h);
        }

        @Override
        public void onClicked(MouseButton button) {
            GuiHelper.playClickSound();
            GuiSidebar.dragOffsetX = 0;
            GuiSidebar.dragOffsetY = 0;
        }
    }

    public GuiSidebarButtonConfig() {
        setTitle(I18n.format("sidebar_button"));
    }

    @Override
    public void addButtons(Panel panel) {
        if (ServerUtilitiesClientConfig.sidebar_buttons == EnumSidebarLocation.UNLOCKED) {
            panel.add(new ButtonResetSidebar(panel));
        }
        panel.add(new ButtonResetOrder(panel));

        // Buttons shown on the sidebar first, in their real order. A button can only move within its own line.
        List<SidebarButton> shown = new ArrayList<>();
        for (SidebarButtonManager.Line line : SidebarButtonManager.INSTANCE
                .getLines(ServerUtilitiesClientConfig.sidebar_placement)) {
            for (int i = 0; i < line.buttons.size(); i++) {
                panel.add(
                        new ButtonConfigSidebarButton(panel, line.buttons.get(i), i > 0, i < line.buttons.size() - 1));
            }
            shown.addAll(line.buttons);
        }

        // Then the turned-off ones, which take no slot and so can't be moved
        for (SidebarButtonGroup group : SidebarButtonManager.INSTANCE.groups) {
            for (SidebarButton button : group.getButtons()) {
                if (button.isVisible() && !shown.contains(button)) {
                    panel.add(new ButtonConfigSidebarButton(panel, button, false, false));
                }
            }
        }
    }

    @Override
    public void onClosed() {
        super.onClosed();
        SidebarButtonManager.INSTANCE.saveConfig();
    }
}
