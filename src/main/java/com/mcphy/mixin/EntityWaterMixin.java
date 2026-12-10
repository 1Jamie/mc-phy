package com.mcphy.mixin;

import com.mcphy.physics.DeckCollisionHandler;
import com.mcphy.physics.WaveHeightBridge;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.material.Fluid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
public abstract class EntityWaterMixin {
	@Shadow
	protected boolean wasTouchingWater;

	@Shadow
	protected boolean wasEyeInWater;

	@Inject(method = "updateFluidInteraction", at = @At("HEAD"), cancellable = true)
	private void mcphy$suppressFluidInDryHull(CallbackInfoReturnable<Boolean> cir) {
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isInsideDryHull(self)) {
			this.wasTouchingWater = false;
			this.wasEyeInWater = false;
			cir.setReturnValue(false);
		}
	}

	@Inject(method = "doWaterSplashEffect", at = @At("HEAD"), cancellable = true)
	private void mcphy$suppressSplashInDryHull(CallbackInfo ci) {
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isInsideDryHull(self)) {
			ci.cancel();
		}
	}

	@Inject(method = "getFluidHeight", at = @At("HEAD"), cancellable = true)
	private void mcphy$zeroFluidHeightInDryHull(TagKey<Fluid> fluid, CallbackInfoReturnable<Double> cir) {
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isInsideDryHull(self)) {
			cir.setReturnValue(0.0);
		}
	}

	@Inject(method = "getFluidHeight", at = @At("RETURN"), cancellable = true)
	private void mcphy$waveFluidHeight(TagKey<Fluid> fluid, CallbackInfoReturnable<Double> cir) {
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isInsideDryHull(self) || !fluid.equals(FluidTags.WATER)) {
			return;
		}
		float waveY = WaveHeightBridge.sampleWaveHeight(self.level(), self.getX(), self.getZ(), -999.0f);
		if (waveY > -900.0f && self.getY() < waveY && self.getY() > waveY - 12.0) {
			double sub = waveY - self.getY();
			if (sub > cir.getReturnValue()) {
				cir.setReturnValue(sub);
			}
		}
	}

	@Inject(method = "isInWater", at = @At("HEAD"), cancellable = true)
	private void mcphy$isInWaterInDryHull(CallbackInfoReturnable<Boolean> cir) {
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isInsideDryHull(self)) {
			cir.setReturnValue(false);
		}
	}

	@Inject(method = "isInWater", at = @At("RETURN"), cancellable = true)
	private void mcphy$isInWaterWave(CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue()) {
			return;
		}
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isInsideDryHull(self)) {
			return;
		}
		float waveY = WaveHeightBridge.sampleWaveHeight(self.level(), self.getX(), self.getZ(), -999.0f);
		if (waveY > -900.0f && self.getY() < waveY - 0.05 && self.getY() > waveY - 12.0) {
			cir.setReturnValue(true);
		}
	}

	@Inject(method = "isUnderWater", at = @At("HEAD"), cancellable = true)
	private void mcphy$isUnderWaterInDryHull(CallbackInfoReturnable<Boolean> cir) {
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isEyeDryInHull(self)) {
			cir.setReturnValue(false);
		}
	}

	@Inject(method = "isEyeInFluid", at = @At("HEAD"), cancellable = true)
	private void mcphy$isEyeInFluidInDryHull(TagKey<Fluid> fluid, CallbackInfoReturnable<Boolean> cir) {
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isEyeDryInHull(self)) {
			cir.setReturnValue(false);
		}
	}

	@Inject(method = "isEyeInFluid", at = @At("RETURN"), cancellable = true)
	private void mcphy$isEyeInWaveFluid(TagKey<Fluid> fluid, CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue() || !fluid.equals(FluidTags.WATER)) {
			return;
		}
		Entity self = (Entity) (Object) this;
		if (DeckCollisionHandler.isInsideDryHull(self)) {
			return;
		}
		float waveY = WaveHeightBridge.sampleWaveHeight(self.level(), self.getX(), self.getZ(), -999.0f);
		if (waveY > -900.0f && self.getEyeY() < waveY && self.getEyeY() > waveY - 12.0) {
			cir.setReturnValue(true);
		}
	}
}
