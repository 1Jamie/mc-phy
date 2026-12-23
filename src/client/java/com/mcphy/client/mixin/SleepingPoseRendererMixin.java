package com.mcphy.client.mixin;

import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Aligns sleeping player/entity body rotation continuously with a rotated PhysicsVesselEntity bed
 * instead of snapping to 90-degree cardinal directions.
 */
@Mixin(LivingEntityRenderer.class)
public abstract class SleepingPoseRendererMixin<S extends LivingEntityRenderState> {
	@Shadow
	protected abstract float getFlipDegrees();

	@Inject(method = "setupRotations", at = @At("HEAD"), cancellable = true)
	private void mcphy$continuousVesselSleepRotation(
		S state,
		PoseStack poseStack,
		float bodyRot,
		float scale,
		CallbackInfo ci
	) {
		if (!state.hasPose(Pose.SLEEPING) || state.deathTime > 0.0f || state.isAutoSpinAttack) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			return;
		}
		List<PhysicsVesselEntity> vessels = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new AABB(state.x - 4.0, state.y - 4.0, state.z - 4.0, state.x + 4.0, state.y + 4.0, state.z + 4.0)
		);
		if (vessels.isEmpty()) {
			return;
		}
		float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
		Vector3f tmp = new Vector3f();
		Quaternionf rot = new Quaternionf();
		Quaternionf bestRot = null;
		double bestD2 = 2.25;
		float bestLocalYaw = Float.NaN;
		net.minecraft.core.Direction bestLocalFacing = null;
		for (PhysicsVesselEntity v : vessels) {
			if (v.isRemoved() || v.getVoxels().isEmpty()) {
				continue;
			}
			v.getInterpolatedRotation(pt, rot);
			Vector3f com = v.getComLocal();
			double vx = v.getInterpolatedX(pt);
			double vy = v.getInterpolatedY(pt);
			double vz = v.getInterpolatedZ(pt);
			for (ModPayloads.VoxelEntry ve : v.getVoxels()) {
				var bs = Block.stateById(ve.blockStateId());
				if (bs.getBlock() instanceof BedBlock && bs.getValue(BedBlock.PART) == BedPart.HEAD) {
					tmp.set(ve.lx() - com.x, ve.ly() + 0.1875f - com.y, ve.lz() - com.z).rotate(rot);
					double dx = (vx + tmp.x) - state.x;
					double dy = (vy + tmp.y) - state.y;
					double dz = (vz + tmp.z) - state.z;
					double d2 = dx * dx + dy * dy + dz * dz;
					if (d2 < bestD2) {
						bestD2 = d2;
						bestRot = new Quaternionf(rot);
						bestLocalFacing = bs.getValue(BedBlock.FACING);
						bestLocalYaw = switch (bestLocalFacing) {
							case SOUTH -> 90.0f;
							case EAST -> 180.0f;
							case NORTH -> 270.0f;
							default -> 0.0f;
						};
					}
				}
			}
		}
		if (bestRot != null && bestLocalFacing != null) {
			if (state.bedOrientation != null) {
				float off = state.eyeHeight - 0.1f;
				poseStack.translate(
					state.bedOrientation.getStepX() * off,
					0.0f,
					state.bedOrientation.getStepZ() * off
				);
				poseStack.mulPose(new Matrix4f().rotation(bestRot));
				poseStack.translate(
					-bestLocalFacing.getStepX() * off,
					0.0f,
					-bestLocalFacing.getStepZ() * off
				);
			} else {
				poseStack.mulPose(new Matrix4f().rotation(bestRot));
			}
			poseStack.rotateDegrees(Axis.YP, bestLocalYaw);
			poseStack.rotateDegrees(Axis.ZP, this.getFlipDegrees());
			poseStack.rotateDegrees(Axis.YP, 270.0f);
			ci.cancel();
		}
	}
}
