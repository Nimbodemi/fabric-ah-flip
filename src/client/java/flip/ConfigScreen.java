package flip;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class ConfigScreen extends Screen {
    private final Screen parent;
    private EditBox profit, cost;

    public ConfigScreen(Screen parent) {
        super(Component.literal("AH Flip config"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int x = width / 2 - 100;
        profit = box(x, 60, "Minimum profit", Config.minProfit);
        cost = box(x, 100, "Maximum cost", Config.maxCost);
        addRenderableWidget(Button.builder(Component.literal("Save"), b -> {
            Config.minProfit = Config.parse(profit.getValue(), Config.minProfit);
            Config.maxCost = Config.parse(cost.getValue(), Config.maxCost);
            Config.save();
            onClose();
        }).bounds(x, 140, 200, 20).build());
    }

    private EditBox box(int x, int y, String label, long value) {
        EditBox b = new EditBox(font, x, y, 200, 20, Component.literal(label));
        b.setValue(Long.toString(value));
        return addRenderableWidget(b);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        super.extractRenderState(g, mouseX, mouseY, delta);
        g.centeredText(font, title, width / 2, 20, 0xFFFFFFFF);
        g.text(font, "Minimum profit (e.g. 500k)", width / 2 - 100, 49, 0xFFAAAAAA, true);
        g.text(font, "Maximum cost (e.g. 20m)", width / 2 - 100, 89, 0xFFAAAAAA, true);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
