package com.mcphy.client.mixin;

import com.mcphy.client.render.RegionalWaveRenderer;
import net.caffeinemc.mods.sodium.client.model.color.ColorProvider;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.buffers.ChunkModelBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.DefaultFluidRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.Material;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.TranslucentGeometryCollector;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses Sodium's flat chunk water quads inside claimed MC-Phy wave columns
 * so Sodium + Iris do not double-render vanilla water beneath our dynamic wave surface.
 */
@Mixin(value = DefaultFluidRenderer.class, remap = false)
public abstract class SodiumFluidRendererMixin {
	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void mcphy$suppressClaimedBasinWater(
		LevelSlice level,
		BlockState blockState,
		FluidState fluidState,
		BlockPos blockPos,
		BlockPos offset,
		TranslucentGeometryCollector collector,
		ChunkModelBuilder meshBuilder,
		Material material,
		ColorProvider<FluidState> colorProvider,
		FluidModel model,
		CallbackInfo ci
	) {
		if (!fluidState.is(FluidTags.WATER)) {
			return;
		}
		if (RegionalWaveRenderer.isColumnClaimed(blockPos.getX(), blockPos.getZ())) {
			ci.cancel();
		}
	}
}
