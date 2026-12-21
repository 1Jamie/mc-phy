package com.mcphy.client.mixin;

import com.mcphy.client.render.StormRainRenderer;
import com.mcphy.client.weather.WeatherClientState;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.HullPocketHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Clamps vanilla rain/snow columns to the roof/deck height of nearby PhysicsVesselEntity
 * hulls so weather curtains stop on top of the deck instead of falling through cabins.
 */
@Mixin(WeatherEffectRenderer.class)
public abstract class WeatherEffectRendererMixin {
	@Inject(method = "extractRenderState", at = @At("RETURN"))
	private void mcphy$clampRainColumnsToVesselRoofs(
		ClientLevel level,
		float partialTick,
		Vec3 cameraPos,
		WeatherRenderState state,
		CallbackInfo ci
	) {
		if (level == null || (state.rainColumns.isEmpty() && state.snowColumns.isEmpty())) {
			return;
		}
		// Prevent double-layering vanilla rain/snow columns on top of StormRainRenderer
		Minecraft mc = Minecraft.getInstance();
		if (StormRainRenderer.getEffectivePrecip(level, mc.player) > 0.02f) {
			state.rainColumns.clear();
			state.snowColumns.clear();
			return;
		}
		List<PhysicsVesselEntity> vessels = level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new AABB(
				cameraPos.x - 24.0, cameraPos.y - 24.0, cameraPos.z - 24.0,
				cameraPos.x + 24.0, cameraPos.y + 24.0, cameraPos.z + 24.0
			)
		);
		if (vessels.isEmpty()) {
			return;
		}

		Map<Long, Integer> roofByCol = new HashMap<>();
		Vector3f rWorld = new Vector3f();
		Quaternionf rot = new Quaternionf();
		for (PhysicsVesselEntity v : vessels) {
			List<ModPayloads.VoxelEntry> voxels = v.getVoxels();
			if (voxels.isEmpty()) {
				continue;
			}
			rot.set(v.getRotation());
			Vector3f com = v.getComLocal();
			double vx = v.getX();
			double vy = v.getY();
			double vz = v.getZ();
			for (ModPayloads.VoxelEntry ve : voxels) {
				if ((ve.flags() & 1) == 0) {
					continue;
				}
				rWorld.set(ve.lx() - com.x, ve.ly() - com.y + 0.5f, ve.lz() - com.z).rotate(rot);
				int wx = (int) Math.floor(vx + rWorld.x);
				int wz = (int) Math.floor(vz + rWorld.z);
				int wy = (int) Math.ceil(vy + rWorld.y);
				long key = HullPocketHelper.packXZ(wx, wz);
				Integer prev = roofByCol.get(key);
				if (prev == null || wy > prev) {
					roofByCol.put(key, wy);
				}
			}
		}
		if (roofByCol.isEmpty()) {
			return;
		}

		clampColumnList(state.rainColumns, roofByCol);
		clampColumnList(state.snowColumns, roofByCol);
	}

	private static void clampColumnList(
		List<WeatherEffectRenderer.ColumnInstance> cols,
		Map<Long, Integer> roofByCol
	) {
		for (int i = cols.size() - 1; i >= 0; i--) {
			WeatherEffectRenderer.ColumnInstance col = cols.get(i);
			Integer roofY = roofByCol.get(HullPocketHelper.packXZ(col.x(), col.z()));
			if (roofY != null && roofY > col.bottomY()) {
				if (roofY >= col.topY()) {
					cols.remove(i);
				} else {
					cols.set(i, new WeatherEffectRenderer.ColumnInstance(
						col.x(), col.z(), roofY, col.topY(),
						col.uOffset(), col.vOffset(), col.lightCoords()
					));
				}
			}
		}
	}
}
