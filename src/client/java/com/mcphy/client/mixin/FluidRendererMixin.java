package com.mcphy.client.mixin;

import com.mcphy.client.render.RegionalWaveRenderer;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses vanilla water quad emission inside claimed shallow-water basin columns
 * so wave troughs and beach backwash render cleanly without a second flat water surface.
 */
@Mixin(FluidRenderer.class)
public abstract class FluidRendererMixin {
	@Inject(method = "tesselate", at = @At("HEAD"), cancellable = true)
	private void mcphy$suppressClaimedBasinWater(
		BlockAndTintGetter level,
		BlockPos pos,
		FluidRenderer.Output output,
		BlockState blockState,
		FluidState fluidState,
		CallbackInfo ci
	) {
		if (!fluidState.is(FluidTags.WATER)) {
			return;
		}
		if (RegionalWaveRenderer.isColumnClaimed(pos.getX(), pos.getZ())) {
			ci.cancel();
		}
	}
}
