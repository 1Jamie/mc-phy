package com.mcphy.client;

import com.mcphy.network.ModPayloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

public class VesselSignEditScreen extends Screen {
	private final int entityId;
	private final long posKey;
	private final String[] initialLines;
	private final EditBox[] boxes = new EditBox[4];

	public VesselSignEditScreen(int entityId, long posKey, String[] initialLines) {
		super(Component.translatable("sign.edit"));
		this.entityId = entityId;
		this.posKey = posKey;
		this.initialLines = initialLines;
	}

	@Override
	protected void init() {
		int cx = this.width / 2;
		int startY = this.height / 4 + 24;
		for (int i = 0; i < 4; i++) {
			EditBox box = new EditBox(this.font, cx - 100, startY + i * 24, 200, 18, Component.literal("Line " + (i + 1)));
			box.setMaxLength(48);
			box.setValue(i < initialLines.length && initialLines[i] != null ? initialLines[i] : "");
			this.addRenderableWidget(box);
			this.boxes[i] = box;
		}
		this.setInitialFocus(this.boxes[0]);
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.onDone())
			.bounds(cx - 100, startY + 112, 200, 20)
			.build());
	}

	private void onDone() {
		String[] out = new String[4];
		for (int i = 0; i < 4; i++) {
			out[i] = this.boxes[i] != null ? this.boxes[i].getValue() : "";
		}
		ClientPlayNetworking.send(new ModPayloads.VesselSignUpdatePayload(this.entityId, this.posKey, out));
		if (this.minecraft != null) {
			this.minecraft.setScreenAndShow(null);
		}
	}

	@Override
	public void onClose() {
		onDone();
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
		graphics.centeredText(this.font, this.title, this.width / 2, 40, 0xFFFFFFFF);
	}
}
