package com.mcphy.client.mixin;

import com.mcphy.client.render.RegionalWaveRenderer;
import com.mcphy.client.weather.WeatherClientState;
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
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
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

	@Shadow
	public abstract float yRot();

	@Shadow
	public abstract float xRot();

	@Shadow
	public abstract net.minecraft.world.entity.Entity entity();

	@Shadow
	protected abstract void setRotation(float yRot, float xRot);

	@Shadow
	protected abstract void setPosition(double x, double y, double z);

	@Inject(method = "update", at = @At("TAIL"))
	private void mcphy$windAndFlashCameraSway(
		net.minecraft.client.DeltaTracker deltaTracker,
		CallbackInfo ci
	) {
		if (this.entity() instanceof net.minecraft.world.entity.LivingEntity le && le.isSleeping()) {
			Minecraft mc = Minecraft.getInstance();
			if (mc.level != null && mc.options.getCameraType().isFirstPerson()) {
				float pt = deltaTracker.getGameTimeDeltaPartialTick(true);
				List<PhysicsVesselEntity> vessels = mc.level.getEntitiesOfClass(
					PhysicsVesselEntity.class,
					le.getBoundingBox().inflate(6.0)
				);
				Vector3f tmp = new Vector3f();
				Quaternionf rot = new Quaternionf();
				double bestD2 = 16.0;
				double bestWx = 0.0, bestWy = 0.0, bestWz = 0.0;
				float bestYaw = this.yRot(), bestPitch = this.xRot();
				for (PhysicsVesselEntity v : vessels) {
					if (v.isRemoved() || v.getVoxels().isEmpty()) {
						continue;
					}
					v.getInterpolatedRotation(pt, rot);
					Vector3f com = v.getComLocal();
					double vx = v.getInterpolatedX(pt);
					double vy = v.getInterpolatedY(pt);
					double vz = v.getInterpolatedZ(pt);
					for (com.mcphy.network.ModPayloads.VoxelEntry ve : v.getVoxels()) {
						var bs = net.minecraft.world.level.block.Block.stateById(ve.blockStateId());
						if (bs.getBlock() instanceof net.minecraft.world.level.block.BedBlock
							&& bs.getValue(net.minecraft.world.level.block.BedBlock.PART) == net.minecraft.world.level.block.state.properties.BedPart.HEAD) {
							tmp.set(ve.lx() - com.x, ve.ly() + 0.54f - com.y, ve.lz() - com.z).rotate(rot);
							double wx = vx + tmp.x;
							double wy = vy + tmp.y;
							double wz = vz + tmp.z;
							double d2 = le.distanceToSqr(wx, wy, wz);
							if (d2 < bestD2) {
								bestD2 = d2;
								bestWx = wx;
								bestWy = wy;
								bestWz = wz;
								var opp = bs.getValue(net.minecraft.world.level.block.BedBlock.FACING).getOpposite();
								tmp.set(opp.getStepX(), 0.0f, opp.getStepZ()).rotate(rot).normalize();
								bestYaw = (float) (Math.toDegrees(Math.atan2(-tmp.x, tmp.z)));
								bestPitch = (float) (-Math.toDegrees(Math.asin(Math.max(-1.0f, Math.min(1.0f, tmp.y)))));
							}
						}
					}
				}
				if (bestD2 < 16.0) {
					this.setPosition(bestWx, bestWy, bestWz);
					this.setRotation(bestYaw, bestPitch);
				}
			}
			return;
		}
		if (!WeatherClientState.hasData() || this.entity() == null) {
			return;
		}
		float windSpeed = WeatherClientState.getWindSpeedHoriz();
		float flash = WeatherClientState.getSkyFlash();
		if (windSpeed <= 8.0f && flash <= 0.05f) {
			return;
		}
		double t = (System.currentTimeMillis() % 100000L) * 0.001;
		float windFactor = Math.max(0.0f, Math.min(1.0f, (windSpeed - 8.0f) / 22.0f));
		float swayYaw = (float) (Math.sin(t * 1.7) * windFactor * 0.25);
		float swayPitch = (float) (Math.cos(t * 2.3) * windFactor * 0.15);
		if (flash > 0.05f) {
			swayPitch += (float) (Math.sin(t * 37.0) * flash * 0.35);
		}
		this.setRotation(this.yRot() + swayYaw, this.xRot() + swayPitch);
	}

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
					boolean flooded;
					var comps = v.getCompartmentVisuals();
					if (!comps.isEmpty()) {
						flooded = false;
						for (int ci = 0; ci < comps.size(); ci++) {
							var cv = comps.get(ci);
							if (cv.fillFrac() > 0.01f
								&& col.lx() >= cv.minX() && col.lx() <= cv.maxX()
								&& col.lz() >= cv.minZ() && col.lz() <= cv.maxZ()
								&& col.maxDryY() >= cv.minY() && col.minDryY() <= cv.maxY()) {
								float waterLocalY = cv.planeYLocal() + 0.5f;
								if (probe.y < waterLocalY - 0.08f) {
									flooded = true;
								}
								break;
							}
						}
					} else {
						flooded = v.getFloodFraction() > 0.01f && pos.y < v.getInteriorWaterY() - 0.08f;
					}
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
