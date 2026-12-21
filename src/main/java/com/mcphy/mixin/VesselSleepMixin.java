package com.mcphy.mixin;

import com.mcphy.physics.DeckCollisionHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LivingEntity.class)
public abstract class VesselSleepMixin {
	@Inject(method = "startSleeping", at = @At("HEAD"), cancellable = true)
	private void mcphy$startVesselSleep(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
		LivingEntity self = (LivingEntity) (Object) this;
		if (DeckCollisionHandler.isSleepingOnVessel(self)) {
			if (self.isPassenger()) {
				self.stopRiding();
			}
			self.setPose(Pose.SLEEPING);
			self.setSleepingPos(pos);
			self.setDeltaMovement(Vec3.ZERO);
			self.needsSync = true;
			cir.setReturnValue(true);
		}
	}

	@Inject(method = "checkBedExists", at = @At("HEAD"), cancellable = true)
	private void mcphy$keepVesselBedAlive(CallbackInfoReturnable<Boolean> cir) {
		LivingEntity self = (LivingEntity) (Object) this;
		if (DeckCollisionHandler.isSleepingOnVessel(self)) {
			cir.setReturnValue(true);
		}
	}

	@Inject(method = "getBedOrientation", at = @At("HEAD"), cancellable = true)
	private void mcphy$vesselBedOrientation(CallbackInfoReturnable<Direction> cir) {
		LivingEntity self = (LivingEntity) (Object) this;
		Direction dir = DeckCollisionHandler.getSleepingBedOrientation(self);
		if (dir != null) {
			cir.setReturnValue(dir);
		}
	}

	@Inject(method = "stopSleeping", at = @At("HEAD"))
	private void mcphy$clearVesselSleep(CallbackInfo ci) {
		LivingEntity self = (LivingEntity) (Object) this;
		DeckCollisionHandler.stopVesselSleep(self);
	}
}
