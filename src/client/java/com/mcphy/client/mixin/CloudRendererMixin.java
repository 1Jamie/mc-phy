package com.mcphy.client.mixin;

import com.mcphy.client.weather.WeatherClientState;
import com.mojang.renderpearl.api.commands.RenderPass;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses vanilla static scattered clouds when MC-Phy's StormCloudRenderer is active
 * so cloud coverage, darkness, and storm shapes match moving weather cells.
 */
@Mixin(CloudRenderer.class)
public abstract class CloudRendererMixin {
	@Inject(method = "render(Lnet/minecraft/client/CloudStatus;Lcom/mojang/renderpearl/api/commands/RenderPass;)V", at = @At("HEAD"), cancellable = true)
	private void mcphy$suppressVanillaClouds(CloudStatus status, RenderPass pass, CallbackInfo ci) {
		if (WeatherClientState.hasData()) {
			ci.cancel();
		}
	}

	@Inject(method = "renderOit", at = @At("HEAD"), cancellable = true)
	private void mcphy$suppressVanillaCloudsOit(
		CloudStatus status,
		OitStage stage,
		GpuTextureView view,
		OitRenderPassProvider.Parameters params,
		CallbackInfo ci
	) {
		if (WeatherClientState.hasData()) {
			ci.cancel();
		}
	}
}
