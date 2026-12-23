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
	// Cached per-column terrain height + biome precipitation weights:
	// bits 0..15: terrainY (signed short), bits 16..23: biomeWeight*255, bit 24: colSnow, bit 25: colDust
	private static final Long2IntOpenHashMap COL_CACHE = new Long2IntOpenHashMap();
	private static int cacheAnchorX = Integer.MIN_VALUE;
	private static int cacheAnchorZ = Integer.MIN_VALUE;
	private static boolean cacheSnowState = false;
	private static boolean cacheDustState = false;
	private static int cacheAgeFrames = 0;

	static {
		ROOF_BY_COL.defaultReturnValue(Integer.MIN_VALUE);
		COL_CACHE.defaultReturnValue(Integer.MIN_VALUE);
	}

	private StormRainRenderer() {
	}

	public static void initialize() {
		LevelRenderEvents.COLLECT_SUBMITS.register(StormRainRenderer::onCollectSubmits);
	}

	public static float getEffectivePrecip(net.minecraft.client.multiplayer.ClientLevel level, net.minecraft.world.entity.player.Player player) {
		if (level == null || player == null || !WeatherClientState.hasData()) {
			return 0.0f;
		}
		float localRain = WeatherClientState.getNormalizedRain();
		float eyeFactor = WeatherClientState.getCycloneEyeFactor((float) player.getX(), (float) player.getZ());
		localRain *= (1.0f - eyeFactor * 0.75f);
		// level.getRainLevel(1.0f) already returns max(vanillaRain, localRain) via WeatherLevelMixin without compounding
		float rain = Math.max(localRain, level.getRainLevel(1.0f));
		float localTemp = WeatherClientState.getLocalTemp();
		float windSpeed = WeatherClientState.getWindSpeedHoriz();
		float aridFactor = WeatherClientState.getAridFactor();
		boolean dustStorm = aridFactor > 0.05f && localTemp > 1.20f && windSpeed > 7.5f;
		if (rain <= 0.02f && !dustStorm) {
			return 0.0f;
		}
		if (dustStorm && rain <= 0.02f) {
			rain = Math.min(0.65f, (windSpeed - 7.5f) * 0.08f) * aridFactor;
		}
		return rain;
	}

	private static void onCollectSubmits(LevelRenderContext context) {
		Minecraft mc = Minecraft.getInstance();
		float rain = getEffectivePrecip(mc.level, mc.player);
		if (rain <= 0.02f) {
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

		float localTemp = WeatherClientState.getLocalTemp();
		float thunder = WeatherClientState.getNormalizedThunder();
		boolean isSnow = localTemp < 0.15f;
		boolean isHail = !isSnow && domKind == 5 && thunder > 0.45f && rain > 0.40f;
		boolean isDust = !isSnow && localTemp > 1.20f && windSpeed > 7.5f
			&& WeatherClientState.getAridFactor() > 0.05f;

		float timeSec = (float) (System.nanoTime() * 1.0e-9 % 4096.0);
		float vScrollRate = isSnow ? (0.55f + windSpeed * 0.05f) : (isHail ? 2.6f : (1.7f + rain * 1.5f + windSpeed * 0.08f));
		float vScroll = timeSec * vScrollRate;
		float swirlSpeed = 0.65f + windSpeed * 0.14f;

		// Continuous grid calibrated so light showers (<0.35) are sparse, normal fronts (0.35-0.65)
		// match OG Minecraft density, and only severe storms (>0.68) bring in the outer far ring.
		int nearRadius = 8;
		int farRadius = 15;
		int cx0 = (int) Math.floor(camX);
		int cz0 = (int) Math.floor(camZ);
		if (cacheAnchorX == Integer.MIN_VALUE
			|| Math.abs(cx0 - cacheAnchorX) >= 4
			|| Math.abs(cz0 - cacheAnchorZ) >= 4
			|| cacheSnowState != isSnow
			|| cacheDustState != isDust
			|| ++cacheAgeFrames >= 20) {
			COL_CACHE.clear();
			cacheAnchorX = cx0;
			cacheAnchorZ = cz0;
			cacheSnowState = isSnow;
			cacheDustState = isDust;
			cacheAgeFrames = 0;
		}
		float activeFrac = 0.22f + 0.78f * smoothstep(0.15f, 0.90f, rain);
		Matrix4f mat = pose.pose();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

		renderRainRing(mc, pose, vc, mat, cursor, camX, camY, camZ, rain, windX, windZ, windSpeed,
			domKind, isSnow, isHail, isDust, leanX, leanZ, timeSec, vScroll, swirlSpeed,
			cx0, cz0, 1, nearRadius, 1, activeFrac, false);

		if (rain > 0.68f) {
			float farFade = smoothstep(0.68f, 0.96f, rain);
			int farCx0 = Math.floorDiv(cx0, 3) * 3;
			int farCz0 = Math.floorDiv(cz0, 3) * 3;
			renderRainRing(mc, pose, vc, mat, cursor, camX, camY, camZ, rain, windX, windZ, windSpeed,
				domKind, isSnow, isHail, isDust, leanX, leanZ, timeSec, vScroll, swirlSpeed,
				farCx0, farCz0, 6, farRadius, 3, farFade, true);
		}
		if (profT0 != 0L) {
			PerfProfiler.recordRain(System.nanoTime() - profT0);
		}
	}

	private static void renderRainRing(
		Minecraft mc,
		PoseStack.Pose pose,
		VertexConsumer vc,
		Matrix4f mat,
		BlockPos.MutableBlockPos cursor,
		float camX,
		float camY,
		float camZ,
		float rain,
		float windX,
		float windZ,
		float windSpeed,
		int domKind,
		boolean isSnow,
		boolean isHail,
		boolean isDust,
		float leanX,
		float leanZ,
		float timeSec,
		float vScroll,
		float swirlSpeed,
		int cx0,
		int cz0,
		int minRadius,
		int maxRadius,
		int step,
		float densityFade,
		boolean isFarRing
	) {
		int minRadiusSq = minRadius * minRadius;
		int maxRadiusSq = maxRadius * maxRadius;
		int upwindOx = Math.round(-leanX * 0.30f);
		int upwindOz = Math.round(-leanZ * 0.30f);

		for (int dx = -maxRadius; dx <= maxRadius; dx += step) {
			for (int dz = -maxRadius; dz <= maxRadius; dz += step) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				int distSq = dx * dx + dz * dz;
				if (distSq < minRadiusSq || distSq > maxRadiusSq) {
					continue;
				}
				int wx = cx0 + dx;
				int wz = cz0 + dz;
				float colDensity = 1.0f;
				if (!isFarRing) {
					float h = colHash(wx, wz);
					if (h > densityFade + 0.14f) {
						continue;
					}
					colDensity = h <= densityFade ? 1.0f : (1.0f - (h - densityFade) / 0.14f);
					if (colDensity <= 0.04f) {
						continue;
					}
				} else {
					colDensity = densityFade;
				}
				long colKey = HullPocketHelper.packXZ(wx, wz);
				int cached = COL_CACHE.get(colKey);
				int camYi = (int) Math.floor(camY);
				float biomeWeight;
				boolean colSnow;
				boolean colDust;
				int terrainY;
				if (cached != Integer.MIN_VALUE) {
					terrainY = (short) (cached & 0xFFFF);
					biomeWeight = ((cached >>> 16) & 0xFF) / 255.0f;
					colSnow = (cached & (1 << 24)) != 0;
					colDust = (cached & (1 << 25)) != 0;
				} else {
					// 5-tap biome weather blending across +-8 blocks so biome borders fade smoothly
					float rainWeight = 0.0f;
					float snowWeight = 0.0f;
					float dustWeight = 0.0f;
					int seaLvl = mc.level.getSeaLevel();
					final int[] tapOx = { 0, -8, 8, 0, 0 };
					final int[] tapOz = { 0, 0, 0, -8, 8 };
					final float[] tapW = { 2.0f, 1.0f, 1.0f, 1.0f, 1.0f };
					for (int t = 0; t < 5; t++) {
						cursor.set(wx + tapOx[t], camYi, wz + tapOz[t]);
						var b = mc.level.getBiome(cursor);
						Biome.Precipitation p = b.value().getPrecipitationAt(cursor, seaLvl);
						boolean sav = b.is(net.minecraft.tags.BiomeTags.IS_SAVANNA);
						boolean hasP = b.value().hasPrecipitation();
						float w = tapW[t] / 6.0f;
						if (p == Biome.Precipitation.SNOW || (isSnow && hasP)) {
							snowWeight += w;
						} else if (p == Biome.Precipitation.RAIN || sav) {
							rainWeight += w;
						} else if (isDust && !hasP && !sav) {
							dustWeight += w;
						}
					}
					biomeWeight = Math.max(rainWeight, Math.max(snowWeight, dustWeight));
					colSnow = snowWeight >= rainWeight && snowWeight >= dustWeight;
					colDust = !colSnow && dustWeight > rainWeight;
					terrainY = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, wx, wz);
					int bwInt = Math.max(0, Math.min(255, Math.round(biomeWeight * 255.0f)));
					int packed = (terrainY & 0xFFFF) | (bwInt << 16)
						| (colSnow ? (1 << 24) : 0)
						| (colDust ? (1 << 25) : 0);
					COL_CACHE.put(colKey, packed);
				}
				if (biomeWeight <= 0.02f) {
					continue;
				}
				cursor.set(wx, camYi, wz);
				int roofY = ROOF_BY_COL.get(colKey);
				int bottomY = roofY != Integer.MIN_VALUE ? Math.max(terrainY, roofY) : terrainY;
				float shelterFactor = 1.0f;
				float yBot = Math.max(bottomY, camY - 9.0f);
				float yTop = camY + 11.0f;
				// Trajectory-aware overhang transition: if covered directly overhead, check if wind
				// slants rain in from an open upwind edge, allowing reduced overhang rain.
				if (yTop <= yBot + 0.5f && (upwindOx != 0 || upwindOz != 0)) {
					int upTerrainY = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, wx + upwindOx, wz + upwindOz);
					int upRoofY = ROOF_BY_COL.get(HullPocketHelper.packXZ(wx + upwindOx, wz + upwindOz));
					int upBottomY = upRoofY != Integer.MIN_VALUE ? Math.max(upTerrainY, upRoofY) : upTerrainY;
					float upYBot = Math.max(upBottomY, camY - 9.0f);
					if (yTop > upYBot + 0.5f) {
						yBot = upYBot;
						shelterFactor = 0.42f;
					} else {
						continue;
					}
				} else if (yTop <= yBot + 0.5f) {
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
				float minBand = rain > 0.78f ? 0.78f : (0.45f + 0.25f * rain);
				float bandAlpha = minBand + (1.0f - minBand) * smoothstep(0.28f, 0.78f, band);
				float dist = (float) Math.sqrt(distSq);
				float distFade = isFarRing
					? smoothstep(6.5f, 9.5f, dist) * (1.0f - smoothstep(11.0f, maxRadius, dist)) * 0.55f
					: 1.0f - smoothstep(maxRadius * 0.55f, maxRadius + 1.0f, dist);
				float rainCurve = rain * rain * (0.65f + 0.35f * rain);
				int alpha = (int) Math.max(0, Math.min(165, (10 + rainCurve * 124) * bandAlpha * distFade * biomeWeight * colDensity * shelterFactor));
				if (alpha < 10) {
					continue;
				}

				int sky = mc.level.getBrightness(LightLayer.SKY, cursor);
				int blk = mc.level.getBrightness(LightLayer.BLOCK, cursor);
				int light = LightCoordsUtil.pack(blk, sky);

				// Crossed diagonal sheets oriented around camera + slanted by wind shear, with per-column jitter
				float hFrac = (yTop - yBot) / 12.0f;
				float topShiftX = -leanX * hFrac;
				float topShiftZ = -leanZ * hFrac;
				float colScroll = colSnow ? (timeSec * (0.55f + windSpeed * 0.05f)) : vScroll;
				float vPhase = hashNoise(wx * 3 + 7, wz * 3 - 11);
				float v0 = -colScroll + vPhase;
				float v1 = v0 + (yTop - yBot) * 0.25f;

				float jx = (hashNoise(wx + 19, wz - 23) - 0.5f) * 0.85f * step;
				float jz = (hashNoise(wz - 37, wx + 41) - 0.5f) * 0.85f * step;
				float px = wx + 0.5f + jx;
				float pz = wz + 0.5f + jz;
				float halfW = (colSnow ? 0.85f : (colDust ? 0.90f : 0.82f)) * (isFarRing ? 1.45f : 1.0f);
				int cr = colDust ? 218 : (colSnow ? 242 : (isHail ? 235 : 215));
				int cg = colDust ? 184 : (colSnow ? 248 : (isHail ? 245 : 228));
				int cb = colDust ? 130 : (colSnow ? 255 : (isHail ? 255 : 250));
				int finalAlpha = colDust ? (int) (alpha * 0.55f) : (colSnow ? (int) (alpha * 0.82f) : alpha);
				int alphaTop = (int) (finalAlpha * 0.35f);
				int alphaBot = bottomY > camY - 9.0f ? finalAlpha : (int) (finalAlpha * 0.45f);

				// Sheet A (NW-SE)
				emitRainQuad(vc, mat, pose,
					px - halfW, yBot, pz - halfW,
					px + halfW, yBot, pz + halfW,
					px + halfW + topShiftX, yTop, pz + halfW + topShiftZ,
					px - halfW + topShiftX, yTop, pz - halfW + topShiftZ,
					0.0f, 1.0f, v0, v1, cr, cg, cb, alphaBot, alphaTop, light);

				// Sheet B (NE-SW)
				emitRainQuad(vc, mat, pose,
					px - halfW, yBot, pz + halfW,
					px + halfW, yBot, pz - halfW,
					px + halfW + topShiftX, yTop, pz - halfW + topShiftZ,
					px - halfW + topShiftX, yTop, pz + halfW + topShiftZ,
					0.0f, 1.0f, v0 + 0.35f, v1 + 0.35f, cr, cg, cb, alphaBot, alphaTop, light);
			}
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
		int r, int g, int b, int alphaBot, int alphaTop, int light
	) {
		vc.addVertex(mat, x0, y0, z0).setColor(r, g, b, alphaBot).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x1, y1, z1).setColor(r, g, b, alphaBot).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x2, y2, z2).setColor(r, g, b, alphaTop).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x3, y3, z3).setColor(r, g, b, alphaTop).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);

		vc.addVertex(mat, x1, y1, z1).setColor(r, g, b, alphaBot).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x0, y0, z0).setColor(r, g, b, alphaBot).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x3, y3, z3).setColor(r, g, b, alphaTop).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x2, y2, z2).setColor(r, g, b, alphaTop).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
	}

	private static float colHash(int x, int z) {
		int h = x * 374761393 + z * 668265263;
		h = (h ^ (h >>> 13)) * 1274126177;
		return ((h ^ (h >>> 16)) & 0xFFFF) / 65535.0f;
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
