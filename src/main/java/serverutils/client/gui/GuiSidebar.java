package serverutils.client.gui;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiContainerCreative;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.MathHelper;
import net.minecraft.util.StatCollector;
import net.minecraftforge.client.event.GuiScreenEvent;

import org.lwjgl.opengl.GL11;

import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.relauncher.Side;
import serverutils.client.EnumPlacement;
import serverutils.client.EnumSidebarLocation;
import serverutils.client.ServerUtilitiesClientConfig;
import serverutils.lib.client.ClientUtils;
import serverutils.lib.client.GlStateManager;
import serverutils.lib.icon.Color4I;

@EventBusSubscriber(side = Side.CLIENT)
public class GuiSidebar extends GuiButton {

    private static final List<String> sidebarButtonTooltip = new ArrayList<>();
    private static final int DRAG_THRESHOLD = 4;
    public static int dragOffsetX = 0, dragOffsetY = 0;
    private final GuiContainer gui;
    public final List<GuiButtonSidebar> buttons;
    private final List<EmptySlot> emptySlots = new ArrayList<>();
    private int dragStartX, dragStartY;
    private int pressX, pressY;
    private GuiButtonSidebar mouseOver;
    private GuiButtonSidebar pressedButton;
    private GuiButtonSidebar draggedButton;
    private int reorderTarget = -1;
    private int reorderEmptyTarget = -1;
    private boolean isDragging;
    private boolean reordering;
    private final EnumSidebarLocation location;
    private EnumPlacement placement;

    public GuiSidebar(GuiContainer g) {
        super(495829, 0, 0, 0, 0, "");
        gui = g;
        buttons = new ArrayList<>();
        location = ServerUtilitiesClientConfig.sidebar_buttons;
        placement = ServerUtilitiesClientConfig.sidebar_placement;
    }

    @Override
    public void drawButton(Minecraft mc, int mx, int my) {
        mouseOver = null;
        if (ServerUtilitiesClientConfig.sidebar_buttons != location) {
            clearButtons();
        }

        if (buttons.isEmpty() && emptySlots.isEmpty()) {
            addButtonsToSidebar();
        }

        setButtonLocations(mc, mx, my);
        int x = Integer.MAX_VALUE;
        int y = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;

        for (GuiButtonSidebar b : buttons) {
            if (b.x >= 0 && b.y >= 0) {
                x = Math.min(x, b.x);
                y = Math.min(y, b.y);
                maxX = Math.max(maxX, b.x + 16);
                maxY = Math.max(maxY, b.y + 16);
            }

            if (mx >= b.x && my >= b.y && mx < b.x + 16 && my < b.y + 16) {
                mouseOver = b;
            }
        }

        for (EmptySlot slot : emptySlots) {
            x = Math.min(x, slot.x);
            y = Math.min(y, slot.y);
            maxX = Math.max(maxX, slot.x + 16);
            maxY = Math.max(maxY, slot.y + 16);
        }

        if (reordering) {
            mouseOver = null;
        }

        x -= 2;
        y -= 2;
        maxX += 2;
        maxY += 2;

        width = maxX - x;
        height = maxY - y;
        zLevel = 0F;

        xPosition = x;
        yPosition = y;

        GlStateManager.pushMatrix();
        GlStateManager.translate(0, 0, 100);

        FontRenderer font = mc.fontRenderer;

        GlStateManager.enableBlend();
        GlStateManager.enableDepth();
        GlStateManager.blendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GlStateManager.color(1F, 1F, 1F, 1F);

        for (GuiButtonSidebar b : buttons) {
            if (reordering && b == draggedButton) continue;

            b.button.getIcon().draw(b.x, b.y, 16, 16);

            if (b == mouseOver) {
                Color4I.WHITE.withAlpha(33).draw(b.x, b.y, 16, 16);
            }

            if (b.button.getCustomTextHandler() != null) {
                String text = b.button.getCustomTextHandler().get();

                if (!text.isEmpty()) {
                    int nw = font.getStringWidth(text);
                    int width = 16;
                    Color4I.LIGHT_RED.draw(b.x + width - nw, b.y - 1, nw + 1, 9);
                    font.drawString(text, b.x + width - nw + 1, b.y, 0xFFFFFFFF);
                    GlStateManager.color(1F, 1F, 1F, 1F);
                }
            }
        }

        if (reordering && reorderEmptyTarget >= 0 && reorderEmptyTarget < emptySlots.size()) {
            EmptySlot slot = emptySlots.get(reorderEmptyTarget);
            Color4I.WHITE.withAlpha(60).draw(slot.x, slot.y, 16, 16);
        }

        if (reordering) {
            if (reorderTarget >= 0 && reorderTarget < buttons.size()) {
                GuiButtonSidebar target = buttons.get(reorderTarget);
                Color4I.WHITE.withAlpha(90).draw(target.x, target.y, 16, 16);
            }

            if (draggedButton != null) {
                draggedButton.button.getIcon().draw(mx - 8, my - 8, 16, 16);
            }
        }

        GlStateManager.color(1F, 1F, 1F, 1F);
        GlStateManager.disableDepth();
        GlStateManager.popMatrix();
        zLevel = 0F;
    }

    public void addTooltip(List<String> textLines) {
        if (mouseOver != null) {
            mouseOver.addTooltip(textLines);
        }
    }

    @Override
    public boolean mousePressed(Minecraft mc, int mx, int my) {
        if (super.mousePressed(mc, mx, my)) {
            if (mouseOver != null) {
                if (GuiScreen.isCtrlKeyDown() && !location.isLocked()) {
                    this.isDragging = true;
                    this.dragStartX = mx;
                    this.dragStartY = my;
                } else {
                    this.pressedButton = mouseOver;
                    this.pressX = mx;
                    this.pressY = my;
                }
                return true;
            }
        }
        return false;
    }

    public void mouseDragged(Minecraft mc, int mx, int my) {
        if (isDragging) {
            int newDragOffsetX = mx - dragStartX;
            int newDragOffsetY = my - dragStartY;

            for (GuiButtonSidebar button : buttons) {
                int newX = button.x + newDragOffsetX;
                int newY = button.y + newDragOffsetY;

                if (newX < 0 || newX + 16 > mc.currentScreen.width || newY < 0 || newY + 16 > mc.currentScreen.height) {
                    return;
                }
            }

            dragOffsetX += newDragOffsetX;
            dragOffsetY += newDragOffsetY;
            dragStartX = mx;
            dragStartY = my;
            return;
        }

        if (pressedButton != null
                && (Math.abs(mx - pressX) > DRAG_THRESHOLD || Math.abs(my - pressY) > DRAG_THRESHOLD)) {
            reordering = true;
            draggedButton = pressedButton;
            pressedButton = null;
        }

        if (reordering) {
            updateReorderTarget(mx, my);
        }
    }

    @Override
    public void mouseReleased(int mx, int my) {
        if (isDragging) {
            this.isDragging = false;
            SidebarButtonManager.INSTANCE.saveConfig();
            return;
        }

        if (reordering) {
            reordering = false;

            if (draggedButton != null) {
                if (reorderTarget >= 0 && reorderTarget < buttons.size()) {
                    moveButton(draggedButton, reorderTarget, mx, my);
                } else if (reorderEmptyTarget >= 0 && reorderEmptyTarget < emptySlots.size()) {
                    moveToEmptySlot(draggedButton, emptySlots.get(reorderEmptyTarget));
                }
            }

            draggedButton = null;
            reorderTarget = -1;
            reorderEmptyTarget = -1;
            pressedButton = null;
            return;
        }

        if (pressedButton != null) {
            pressedButton.button.onClicked(GuiScreen.isShiftKeyDown());
            pressedButton = null;
        }
    }

    /**
     * Picks the icon or the empty column closest to the mouse. The dragged icon is ignored.
     */
    private void updateReorderTarget(int mx, int my) {
        reorderTarget = -1;
        reorderEmptyTarget = -1;

        int bestDistance = Integer.MAX_VALUE;

        for (int i = 0; i < buttons.size(); i++) {
            GuiButtonSidebar b = buttons.get(i);

            if (b == draggedButton) continue;

            int dx = (b.x + 8) - mx;
            int dy = (b.y + 8) - my;
            int distance = dx * dx + dy * dy;

            if (distance < bestDistance) {
                bestDistance = distance;
                reorderTarget = i;
            }
        }

        for (int i = 0; i < emptySlots.size(); i++) {
            EmptySlot slot = emptySlots.get(i);

            if (slot.group == draggedButton.button.group) continue;

            int dx = (slot.x + 8) - mx;
            int dy = (slot.y + 8) - my;
            int distance = dx * dx + dy * dy;

            if (distance < bestDistance) {
                bestDistance = distance;
                reorderTarget = -1;
                reorderEmptyTarget = i;
            }
        }
    }

    /** Moves the dragged icon into an empty column. */
    private void moveToEmptySlot(GuiButtonSidebar dragged, EmptySlot slot) {
        SidebarButton moved = dragged.button;

        if (slot.group == null || slot.group == moved.group) return;

        SidebarButtonGroup oldGroup = moved.group;
        SidebarButtonManager.moveToGroup(moved, slot.group);

        SidebarButtonManager.renumber(oldGroup);
        SidebarButtonManager.renumber(slot.group);

        SidebarButtonManager.INSTANCE.saveConfig();
        clearButtons();
    }

    /**
     * Drops the dragged icon onto the slot of the target icon, writes the new order to the config and rebuilds the
     * sidebar. In GROUPED placement a drop on another column also moves the icon into the group of that column.
     */
    private void moveButton(GuiButtonSidebar dragged, int targetIndex, int mx, int my) {
        SidebarButton moved = dragged.button;
        SidebarButton target = buttons.get(targetIndex).button;

        if (moved == target) return;

        boolean after = isAfter(buttons.get(targetIndex), mx, my);

        if (placement == EnumPlacement.GROUPED && moved.group != target.group) {
            SidebarButtonGroup oldGroup = moved.group;
            SidebarButtonManager.moveToGroup(moved, target.group);
            SidebarButtonManager.renumber(oldGroup);
        }

        List<SidebarButton> line = getLineFor(moved);
        List<SidebarButton> order = SidebarButtonManager.visibleOrderOf(line);

        order.remove(moved);

        int index = order.indexOf(target);

        if (index < 0) return;

        order.add(after ? index + 1 : index, moved);
        SidebarButtonManager.applyOrder(line, order);

        SidebarButtonManager.INSTANCE.saveConfig();
        clearButtons();
    }

    /**
     * True when the mouse is past the middle of the target icon, seen along the way the icons of a line grow. That
     * decides if the dropped icon goes before or after the target.
     */
    private boolean isAfter(GuiButtonSidebar target, int mx, int my) {
        int stepX = placement == EnumPlacement.HORIZONTAL ? 0 : 1;
        int stepY = placement == EnumPlacement.HORIZONTAL ? 1 : 0;
        int dirX = location == EnumSidebarLocation.TOP_LEFT ? stepX : -stepY;
        int dirY = location == EnumSidebarLocation.TOP_LEFT ? stepY : stepX;

        int dx = mx - (target.x + 8);
        int dy = my - (target.y + 8);

        return dx * dirX + dy * dirY > 0;
    }

    private List<SidebarButton> getLineFor(SidebarButton button) {
        for (SidebarButtonManager.Line line : SidebarButtonManager.INSTANCE.getLines(placement)) {
            if (line.buttons.contains(button)) {
                return line.buttons;
            }
        }

        return new ArrayList<>();
    }

    private void addButtonsToSidebar() {
        int rx = 0, ry = 0;
        int max = placement.getMaxInRow();

        emptySlots.clear();

        for (SidebarButtonManager.Line line : SidebarButtonManager.INSTANCE.getLines(placement)) {
            boolean addedAny = false;
            for (SidebarButton button : line.buttons) {
                if (!button.isActuallyVisible()) continue;

                buttons.add(new GuiButtonSidebar(rx, ry, button));
                switch (placement) {
                    case HORIZONTAL -> ry++;
                    case VERTICAL -> rx++;
                    case GROUPED -> {
                        rx++;
                        addedAny = true;
                    }
                }

                if (placement != EnumPlacement.GROUPED) {
                    if (ry >= max) {
                        ry = 0;
                        rx--;
                    } else if (rx >= max) {
                        rx = 0;
                        ry++;
                    }
                }
            }
            if (addedAny) {
                rx = 0;
                ry++;
            } else if (line.group != null && line.buttons.isEmpty()) {
                emptySlots.add(new EmptySlot(rx, ry, line.group));
                rx = 0;
                ry++;
            }
        }
    }

    private void setButtonLocations(Minecraft mc, int mx, int my) {
        int offsetX = 18;
        int offsetY = 8;

        if (gui instanceof GuiContainerCreative) {
            offsetY = 6;
        }

        if (location.above()) {
            placement = ClientUtils.isCreativePlusGui(gui) ? placement : EnumPlacement.HORIZONTAL;
            offsetX = 22;
            offsetY = -18;
        }

        if (ClientUtils.isCreativePlusGui(gui)) {
            offsetY = 22;
            offsetX = 41;
        }

        this.mouseDragged(mc, mx, my);
        int actualOffsetX = location.isLocked() ? offsetX : offsetX - dragOffsetX;
        int actualOffsetY = location.isLocked() ? offsetY : -offsetY - dragOffsetY;
        int maxOffsetX = mc.currentScreen.width - 16;
        int maxOffsetY = mc.currentScreen.height - 16;

        for (GuiButtonSidebar button : buttons) {
            setLocation(button, offsetX, offsetY, actualOffsetX, actualOffsetY, maxOffsetX, maxOffsetY);
        }

        for (EmptySlot slot : emptySlots) {
            setLocation(slot, offsetX, offsetY, actualOffsetX, actualOffsetY, maxOffsetX, maxOffsetY);
        }
    }

    private void setLocation(GuiButtonSidebar button, int offsetX, int offsetY, int actualOffsetX, int actualOffsetY,
            int maxOffsetX, int maxOffsetY) {
        if (location == EnumSidebarLocation.TOP_LEFT) {
            button.x = 1 + button.buttonX * 17;
            button.y = 1 + button.buttonY * 17;
        } else if (location.isLocked()) {
            button.x = gui.guiLeft - offsetX - button.buttonY * 17;
            button.y = gui.guiTop + offsetY + button.buttonX * 17;
        } else {
            button.x = MathHelper.clamp_int((gui.guiLeft - button.buttonY * 17) - actualOffsetX, 0, maxOffsetX);
            button.y = MathHelper.clamp_int((gui.guiTop + button.buttonX * 17) - actualOffsetY, 0, maxOffsetY);
        }
    }

    private void setLocation(EmptySlot slot, int offsetX, int offsetY, int actualOffsetX, int actualOffsetY,
            int maxOffsetX, int maxOffsetY) {
        if (location == EnumSidebarLocation.TOP_LEFT) {
            slot.x = 1 + slot.buttonX * 17;
            slot.y = 1 + slot.buttonY * 17;
        } else if (location.isLocked()) {
            slot.x = gui.guiLeft - offsetX - slot.buttonY * 17;
            slot.y = gui.guiTop + offsetY + slot.buttonX * 17;
        } else {
            slot.x = MathHelper.clamp_int((gui.guiLeft - slot.buttonY * 17) - actualOffsetX, 0, maxOffsetX);
            slot.y = MathHelper.clamp_int((gui.guiTop + slot.buttonX * 17) - actualOffsetY, 0, maxOffsetY);
        }
    }

    public void clearButtons() {
        buttons.clear();
        emptySlots.clear();
    }

    private static class EmptySlot {

        final int buttonX, buttonY;
        final SidebarButtonGroup group;
        int x, y;

        EmptySlot(int x, int y, SidebarButtonGroup group) {
            buttonX = x;
            buttonY = y;
            this.group = group;
        }
    }

    public static class GuiButtonSidebar {

        public final int buttonX, buttonY;
        public final SidebarButton button;
        public int x, y;

        public GuiButtonSidebar(int x, int y, SidebarButton b) {
            buttonX = x;
            buttonY = y;
            button = b;
        }

        public void addTooltip(List<String> textLines) {
            textLines.add(StatCollector.translateToLocal(button.getLangKey()));

            if (button.isDisabled()) {
                textLines.add(EnumChatFormatting.RED + ClientUtils.getDisabledTip());
            }

            if (button.getTooltipHandler() != null) {
                button.getTooltipHandler().accept(textLines);
            }
        }
    }

    /**
     * Renders sidebar button tooltips outside of {@link GuiSidebar#drawButton} so that other screen elements don't draw
     * over it.
     */
    @SubscribeEvent
    public static void onGuiScreenDraw(final GuiScreenEvent.DrawScreenEvent.Post event) {
        if (ClientUtils.areButtonsVisible(event.gui)) {
            event.gui.buttonList.forEach((GuiButton button) -> {
                if (button instanceof GuiSidebar sidebar) {
                    sidebarButtonTooltip.clear();
                    sidebar.addTooltip(sidebarButtonTooltip);
                    event.gui.func_146283_a(sidebarButtonTooltip, event.mouseX, event.mouseY);
                }
            });
        }
    }

    @SuppressWarnings("unchecked")
    @SubscribeEvent
    public static void onGuiInit(final GuiScreenEvent.InitGuiEvent.Post event) {
        if (ClientUtils.areButtonsVisible(event.gui)) {
            event.buttonList.add(new GuiSidebar((GuiContainer) event.gui));
        }
    }
}
