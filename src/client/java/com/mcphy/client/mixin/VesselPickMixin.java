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
		double maxTargetDist = reach;
		if (bestVessel != null && bestDist < maxTargetDist) {
			maxTargetDist = bestDist;
		}
		if (worldHit != null && worldHit.getType() != HitResult.Type.MISS) {
			double worldDist = worldHit.getLocation().distanceTo(eye);
			if (worldDist < maxTargetDist) {
				maxTargetDist = worldDist;
			}
		}

		// Also pick non-vessel entities (mobs, players, boats, etc.) that are closer than the
		// struck vessel voxel or world block so you can attack enemies trapped below deck or in cabins.
		Vec3 rayEnd = eye.add(look.scale(maxTargetDist));
		Entity bestEntity = null;
		Vec3 bestEntityHit = null;
		double bestEntityDistSq = maxTargetDist * maxTargetDist;
		net.minecraft.world.phys.AABB searchBox = new net.minecraft.world.phys.AABB(eye, rayEnd).inflate(1.0);
		for (Entity target : self.level().getEntities(cameraEntity, searchBox, e -> !e.isSpectator() && e.isPickable() && !(e instanceof PhysicsVesselEntity))) {
			net.minecraft.world.phys.AABB targetBox = target.getBoundingBox().inflate(target.getPickRadius());
			java.util.Optional<Vec3> clip = targetBox.clip(eye, rayEnd);
			if (targetBox.contains(eye)) {
				bestEntity = target;
				bestEntityHit = eye;
				bestEntityDistSq = 0.0;
				break;
			}
			if (clip.isPresent()) {
				double dSq = eye.distanceToSqr(clip.get());
				if (dSq < bestEntityDistSq) {
					bestEntityDistSq = dSq;
					bestEntity = target;
					bestEntityHit = clip.get();
				}
			}
		}
		if (bestEntity != null && bestEntityHit != null) {
			cir.setReturnValue(new EntityHitResult(bestEntity, bestEntityHit));
			return;
		}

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
