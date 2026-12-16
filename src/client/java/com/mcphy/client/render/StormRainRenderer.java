package com.mcphy.client.render;

import com.mcphy.PerfProfiler;
import com.mcphy.client.weather.WeatherClientState;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.HullPocketHelper;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.List;

/**
 * Renders wind-sheared, swirling rain curtains driven by WeatherClientState's local
 * intensity, wind vector, and storm cell turbulence, clamped to terrain and vessel roofs.
 */
public final class StormRainRenderer {
	private static final Identifier RAIN_TEX = Identifier.withDefaultNamespace("textures/environment/rain.png");

	private static final Long2IntOpenHashMap ROOF_BY_COL = new Long2IntOpenHashMap();

	static { ROOF_BY_COL.defaultReturnValue(Integer.MIN_VALUE); }

	private StormRainRenderer() {
	}

	public static void initialize() {
		LevelRenderEvents.COLLECT_SUBMITS.register(StormRainRenderer::onCollectSubmits);
	}

	private static void onCollectSubmits(LevelRenderContext context) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null || !WeatherClientState.hasData()) {
			return;
		}
		float rawRain = WeatherClientState.getLocalRain();
		float localRain = rawRain <= 0.18f ? 0.0f : (rawRain - 0.18f) / 0.82f;
		float eyeFactor = WeatherClientState.getCycloneEyeFactor((float) mc.player.getX(), (float) mc.player.getZ());
		localRain *= (1.0f - eyeFactor * 0.75f);
		float vanillaRain = mc.level.getRainLevel(1.0f);
		float rain = Math.max(localRain, vanillaRain);
		if (rain <= 0.04f) {
			return;
		}

		Vec3 cam = context.levelState().cameraRenderState.pos;
		PoseStack poseStack = context.poseStack();
		poseStack.pushPose();
		poseStack.translate(-cam.x, -cam.y, -cam.z);

		final float effRain = rain;
		context.submitNodeCollector().order(1).submitCustomGeometry(
			poseStack,
			RenderTypes.entityTranslucent(RAIN_TEX),
			(pose, vc) -> renderRainCurtains(mc, pose, vc, (float) cam.x, (float) cam.y, (float) cam.z, effRain)
		);

		poseStack.popPose();
	}

	private static void renderRainCurtains(
		Minecraft mc,
		PoseStack.Pose pose,
		VertexConsumer vc,
		float camX,
		float camY,
		float camZ,
		float rain
	) {
		long profT0 = PerfProfiler.isEnabled() ? System.nanoTime() : 0L;
		List<PhysicsVesselEntity> vessels = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new AABB(camX - 24.0, camY - 24.0, camZ - 24.0, camX + 24.0, camY + 24.0, camZ + 24.0)
		);
		ROOF_BY_COL.clear();
		Vector3f rWorld = new Vector3f();
		Quaternionf rot = new Quaternionf();
		for (PhysicsVesselEntity v : vessels) {
			if (v.getVoxels().isEmpty()) {
				continue;
			}
			rot.set(v.getRotation());
			Vector3f com = v.getComLocal();
			double vx = v.getX();
			double vy = v.getY();
			double vz = v.getZ();
			for (ModPayloads.VoxelEntry ve : v.getVoxels()) {
				if ((ve.flags() & 1) == 0) {
					continue;
				}
				rWorld.set(ve.lx() - com.x, ve.ly() - com.y + 0.5f, ve.lz() - com.z).rotate(rot);
				int wx = (int) Math.floor(vx + rWorld.x);
				int wz = (int) Math.floor(vz + rWorld.z);
				int wy = (int) Math.ceil(vy + rWorld.y);
				long key = HullPocketHelper.packXZ(wx, wz);
				int prev = ROOF_BY_COL.get(key);
				if (prev == Integer.MIN_VALUE || wy > prev) {
					ROOF_BY_COL.put(key, wy);
				}
			}
		}

		float windX = WeatherClientState.getWindX();
		float windZ = WeatherClientState.getWindZ();
		float windSpeed = WeatherClientState.getWindSpeedHoriz();
		int domKind = WeatherClientState.getDominantCellKind(camX, camZ);

		// Wind shear slant: how far horizontally a 14-block tall rain sheet leans
		float fallSpeed = 14.5f;
		float shearScale = 12.0f / fallSpeed;
		float leanX = Math.max(-10.5f, Math.min(10.5f, windX * shearScale));
		float leanZ = Math.max(-10.5f, Math.min(10.5f, windZ * shearScale));

		float timeSec = (float) (System.nanoTime() * 1.0e-9 % 4096.0);
		float vScroll = timeSec * (1.8f + rain * 1.4f + windSpeed * 0.08f);
		float swirlSpeed = 0.25f + windSpeed * 0.03f;

		int radius = rain > 0.65f ? 11 : (rain > 0.35f ? 9 : 7);
		int step = rain > 0.55f ? 2 : 3;
		int cx0 = (int) Math.floor(camX);
		int cz0 = (int) Math.floor(camZ);
		Matrix4f mat = pose.pose();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

		for (int dx = -radius; dx <= radius; dx += step) {
			for (int dz = -radius; dz <= radius; dz += step) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				int distSq = dx * dx + dz * dz;
				if (distSq > radius * radius) {
					continue;
				}
				int wx = cx0 + dx;
				int wz = cz0 + dz;
				cursor.set(wx, (int) Math.floor(camY), wz);
				if (mc.level.getBiome(cursor).value().getPrecipitationAt(cursor, mc.level.getSeaLevel()) != Biome.Precipitation.RAIN) {
					continue;
				}

				int terrainY = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, wx, wz);
				int roofY = ROOF_BY_COL.get(HullPocketHelper.packXZ(wx, wz));
				int bottomY = roofY != Integer.MIN_VALUE ? Math.max(terrainY, roofY) : terrainY;
				float yBot = Math.max(bottomY, camY - 9.0f);
				float yTop = camY + 11.0f;
				if (yTop <= yBot + 0.5f) {
					continue;
				}

				// Swirling gust-band modulation so heavy storms whip past in visible sheets
				float swirlX = wx * 0.14f - windX * timeSec * swirlSpeed * 0.12f;
				float swirlZ = wz * 0.14f - windZ * timeSec * swirlSpeed * 0.12f;
				if (domKind == 2) {
					swirlX += (float) Math.sin(wz * 0.18f + timeSec * 1.4f) * 0.65f;
					swirlZ += (float) Math.cos(wx * 0.18f - timeSec * 1.4f) * 0.65f;
				}
				float band = valueNoise(swirlX, swirlZ);
				float bandAlpha = 0.42f + 0.58f * smoothstep(0.28f, 0.78f, band);
				float distFade = 1.0f - smoothstep(radius * 0.55f, radius, (float) Math.sqrt(distSq));
				int alpha = (int) Math.max(0, Math.min(215, (38 + rain * 155) * bandAlpha * distFade));
				if (alpha < 12) {
					continue;
				}

				int sky = mc.level.getBrightness(LightLayer.SKY, cursor);
				int blk = mc.level.getBrightness(LightLayer.BLOCK, cursor);
				int light = LightCoordsUtil.pack(blk, sky);

				// Crossed diagonal sheets oriented around camera + slanted by wind shear
				float hFrac = (yTop - yBot) / 12.0f;
				float topShiftX = -leanX * hFrac;
				float topShiftZ = -leanZ * hFrac;
				float v0 = -vScroll;
				float v1 = v0 + (yTop - yBot) * 0.25f;

				float px = wx + 0.5f;
				float pz = wz + 0.5f;
				float halfW = 0.65f;

				// Sheet A (NW-SE)
				emitRainQuad(vc, mat, pose,
					px - halfW, yBot, pz - halfW,
					px + halfW, yBot, pz + halfW,
					px + halfW + topShiftX, yTop, pz + halfW + topShiftZ,
					px - halfW + topShiftX, yTop, pz - halfW + topShiftZ,
					0.0f, 1.0f, v0, v1, alpha, light);

				// Sheet B (NE-SW)
				emitRainQuad(vc, mat, pose,
					px - halfW, yBot, pz + halfW,
					px + halfW, yBot, pz - halfW,
					px + halfW + topShiftX, yTop, pz - halfW + topShiftZ,
					px - halfW + topShiftX, yTop, pz + halfW + topShiftZ,
					0.0f, 1.0f, v0 + 0.35f, v1 + 0.35f, alpha, light);
			}
		}
		if (profT0 != 0L) {
			PerfProfiler.recordRain(System.nanoTime() - profT0);
		}
	}

	private static void emitRainQuad(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float x0, float y0, float z0,
		float x1, float y1, float z1,
		float x2, float y2, float z2,
		float x3, float y3, float z3,
		float u0, float u1, float v0, float v1,
		int alpha, int light
	) {
		vc.addVertex(mat, x0, y0, z0).setColor(215, 228, 250, alpha).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x1, y1, z1).setColor(215, 228, 250, alpha).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x2, y2, z2).setColor(215, 228, 250, alpha).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x3, y3, z3).setColor(215, 228, 250, alpha).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);

		vc.addVertex(mat, x1, y1, z1).setColor(215, 228, 250, alpha).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x0, y0, z0).setColor(215, 228, 250, alpha).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x3, y3, z3).setColor(215, 228, 250, alpha).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x2, y2, z2).setColor(215, 228, 250, alpha).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.max(0.0f, Math.min(1.0f, (x - edge0) / (edge1 - edge0)));
		return t * t * (3.0f - 2.0f * t);
	}

	private static float hashNoise(int x, int z) {
		int h = x * 374761393 + z * 668265263;
		h = (h ^ (h >>> 13)) * 1274126177;
		h ^= h >>> 16;
		return (h & 0xFFFF) / 65535.0f;
	}

	private static float valueNoise(float x, float z) {
		int x0 = (int) Math.floor(x);
		int z0 = (int) Math.floor(z);
		float tx = x - x0;
		float tz = z - z0;
		tx = tx * tx * (3.0f - 2.0f * tx);
		tz = tz * tz * (3.0f - 2.0f * tz);
		float a = hashNoise(x0, z0);
		float b = hashNoise(x0 + 1, z0);
		float c = hashNoise(x0, z0 + 1);
		float d = hashNoise(x0 + 1, z0 + 1);
		return (a + (b - a) * tx) + ((c + (d - c) * tx) - (a + (b - a) * tx)) * tz;
	}
}
