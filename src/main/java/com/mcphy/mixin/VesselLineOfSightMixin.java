package com.mcphy.mixin;

import com.mcphy.physics.DeckCollisionHandler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Blocks mob/entity line-of-sight rays with solid PhysicsVesselEntity hull voxels so
 * Drowned, Skeletons, Zombies, and Creepers cannot target players through solid cabin walls.
 */
@Mixin(LivingEntity.class)
public abstract class VesselLineOfSightMixin {
	@Inject(
		method = "hasLineOfSight(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/level/ClipContext$Block;Lnet/minecraft/world/level/ClipContext$Fluid;D)Z",
		at = @At("RETURN"),
		cancellable = true
	)
	private void mcphy$occludeVesselLineOfSight(
		Entity target,
		ClipContext.Block blockMode,
		ClipContext.Fluid fluidMode,
		double targetY,
		CallbackInfoReturnable<Boolean> cir
	) {
		if (!cir.getReturnValue() || target == null) {
			return;
		}
		LivingEntity self = (LivingEntity) (Object) this;
		if (self.level() != target.level()) {
			return;
		}
		Vec3 from = new Vec3(self.getX(), self.getEyeY(), self.getZ());
		Vec3 to = new Vec3(target.getX(), targetY, target.getZ());
		if (DeckCollisionHandler.isRayBlockedByVessel(self.level(), from, to)) {
			cir.setReturnValue(false);
		}
	}
}
