package com.mcphy.client.mixin;

import com.mcphy.client.render.RegionalWaveRenderer;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.physics.HullPocketHelper;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Keeps underwater camera fog in sync with claimed basin wave crests/troughs
 * and interior vessel cabin water levels rather than flat vanilla sea level.
 */
@Mixin(Camera.class)
public abstract class CameraMixin {
	@Shadow
	public abstract Vec3 position();

	@Inject(method = "getFluidInCamera", at = @At("RETURN"), cancellable = true)
	private void mcphy$syncWaveAndCabinFog(CallbackInfoReturnable<FogType> cir) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			return;
		}
		Vec3 pos = this.position();

		// 1. Check sub-surface vessel cabins first so flooded cabins match interiorWaterY
		List<PhysicsVesselEntity> vessels = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new net.minecraft.world.phys.AABB(
				pos.x - 16.0, pos.y - 16.0, pos.z - 16.0,
				pos.x + 16.0, pos.y + 16.0, pos.z + 16.0
			)
		);
		Vector3f probe = new Vector3f();
		Quaternionf invRot = new Quaternionf();
		for (PhysicsVesselEntity v : vessels) {
			if (v.isWreck() || v.getDryPockets().dryColumns().isEmpty()) {
				continue;
			}
			invRot.set(v.getRotation()).invert();
			probe.set(
				(float) (pos.x - v.getInterpolatedX(1.0f)),
				(float) (pos.y - v.getInterpolatedY(1.0f)),
				(float) (pos.z - v.getInterpolatedZ(1.0f))
			).rotate(invRot)
				.add(v.getComLocal().x + 0.5f, v.getComLocal().y + 0.5f, v.getComLocal().z + 0.5f);
			for (HullPocketHelper.DryColumn col : v.getDryPockets().dryColumns()) {
				// Include 0.45-block wall-hug margin and full top-of-cell height (maxDryY + 0.95)
				// so eye height in a 2-tall cabin stays inside the dry pocket check.
				if (Math.abs(probe.x - (col.lx() + 0.5f)) <= 0.95f
					&& Math.abs(probe.z - (col.lz() + 0.5f)) <= 0.95f
					&& probe.y >= col.minDryY() - 0.1f && probe.y <= col.maxDryY() + 0.95f) {
					boolean flooded = v.getFloodFraction() > 0.01f && pos.y < v.getInteriorWaterY();
					cir.setReturnValue(flooded ? FogType.WATER : FogType.NONE);
					return;
				}
			}
		}

		// 2. Check claimed regional wave surface
		int wx = (int) Math.floor(pos.x);
		int wz = (int) Math.floor(pos.z);
		if (RegionalWaveRenderer.isColumnClaimed(wx, wz)) {
			float waveY = RegionalWaveRenderer.sampleWaveHeight(pos.x, pos.z, -999.0f);
			if (waveY > -900.0f) {
				cir.setReturnValue(pos.y < waveY ? FogType.WATER : FogType.NONE);
			}
		}
	}
}
