package com.mcphy.client.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Matches vanilla Minecraft's first-person sleeping behavior by hiding
 * first-person hands and held items whenever the camera entity is sleeping.
 */
@Mixin(FirstPersonHandsAndItemsRenderer.class)
public abstract class FirstPersonSleepHandMixin {
	@Inject(method = "submitHandsWithItems", at = @At("HEAD"), cancellable = true)
	private void mcphy$hideFirstPersonHandWhileSleeping(
		float partialTick,
		PoseStack poseStack,
		SubmitNodeCollector submitNodeCollector,
		PlayerRenderState playerRenderState,
		FirstPersonHandsAndItemsRenderState handState,
		CallbackInfo ci
	) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.getCameraEntity() instanceof LivingEntity le && le.isSleeping()) {
			ci.cancel();
		}
	}
}
