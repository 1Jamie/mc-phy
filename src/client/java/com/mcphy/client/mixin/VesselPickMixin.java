package com.mcphy.client.mixin;

import com.mcphy.entity.PhysicsVesselEntity;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LocalPlayer.class)
public abstract class VesselPickMixin {

	@Inject(method = "raycastHitResult", at = @At("RETURN"), cancellable = true)
	private void mcphy$fallThroughEmptyVesselAabb(
		float partialTick,
		Entity cameraEntity,
		CallbackInfoReturnable<HitResult> cir
	) {
		HitResult current = cir.getReturnValue();
		if (!(current instanceof EntityHitResult ehr) || !(ehr.getEntity() instanceof PhysicsVesselEntity)) {
			return;
		}
		LocalPlayer self = (LocalPlayer) (Object) this;
		double reach = Math.max(self.blockInteractionRange(), self.entityInteractionRange());
		Vec3 eye = cameraEntity.getEyePosition(partialTick);
		Vec3 look = cameraEntity.getViewVector(partialTick);

		PhysicsVesselEntity bestVessel = null;
		float bestDist = Float.MAX_VALUE;
		for (PhysicsVesselEntity candidate : self.level().getEntitiesOfClass(
			PhysicsVesselEntity.class,
			cameraEntity.getBoundingBox().inflate(reach + 24.0)
		)) {
			float d = candidate.raycastClientVoxelDistance(eye, look, reach, partialTick);
			if (d >= 0.0f && d < bestDist) {
				bestDist = d;
				bestVessel = candidate;
			}
		}

		HitResult worldHit = cameraEntity.pick(reach, partialTick, false);
		if (bestVessel == null) {
			// Aim ray missed all vessel voxels: fall back to the main world hit (e.g. pier fence post)
			cir.setReturnValue(worldHit);
			return;
		}

		if (worldHit != null && worldHit.getType() != HitResult.Type.MISS) {
			double worldDistSq = worldHit.getLocation().distanceToSqr(eye);
			if (worldDistSq < (double) bestDist * (double) bestDist) {
				cir.setReturnValue(worldHit);
				return;
			}
		}
		cir.setReturnValue(new EntityHitResult(bestVessel, eye.add(look.scale(bestDist))));
	}
}
