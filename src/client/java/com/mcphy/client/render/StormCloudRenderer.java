package com.mcphy.client.render;

import com.mcphy.PerfProfiler;
import com.mcphy.client.weather.WeatherClientState;
import com.mcphy.network.ModPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.util.List;

/**
 * Renders storm-coupled volumetric cloud decks driven by WeatherClientState's active
 * Cyclone, SquallLine, and Doldrums cells so players can spot approaching squall fronts,
 * cyclone spiral bands, and calm eyes from miles across the ocean.
 */
public final class StormCloudRenderer {
	private static final Identifier CLOUD_TEX_ID = Identifier.withDefaultNamespace("block/white_concrete");
	private static final int GRID_RADIUS = 44; // 88x88 cells -> 1760x1760 block cloud deck
	private static final int CLOUD_GRID_SIZE = GRID_RADIUS * 2;
	private static final int CLOUD_VERTEX_SIZE = CLOUD_GRID_SIZE + 1;
	private static final float[] CLOUD_DENSITY = new float[CLOUD_VERTEX_SIZE * CLOUD_VERTEX_SIZE];
	private static final float[] CLOUD_STORMINESS = new float[CLOUD_VERTEX_SIZE * CLOUD_VERTEX_SIZE];
	private static float[] cellDirX = new float[16];
	private static float[] cellDirZ = new float[16];
	private static float[] cellPerpX = new float[16];
	private static float[] cellPerpZ = new float[16];
	private static final float CELL_SIZE = 20.0f;
	private static final float BASE_CLOUD_Y = 192.0f;

	private static long lastFrameNanos = 0L;
	private static double cloudDriftX = 0.0;
	private static double cloudDriftZ = 0.0;
	private static int lastGridOriginX = Integer.MIN_VALUE;
	private static int lastGridOriginZ = Integer.MIN_VALUE;
	private static long lastGridRebuildMs = 0L;
	private static double lastGridDriftX = 0.0;
	private static double lastGridDriftZ = 0.0;
	private static Object lastGridLevel = null;
	private static boolean lastGridHasVisibleClouds = true;

	private StormCloudRenderer() {
	}

	public static void initialize() {
		LevelRenderEvents.COLLECT_SUBMITS.register(StormCloudRenderer::onCollectSubmits);
	}

	private static void onCollectSubmits(LevelRenderContext context) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null || !WeatherClientState.hasData()) {
			lastGridRebuildMs = 0L;
			lastGridLevel = null;
			return;
		}
		Vec3 cam = context.levelState().cameraRenderState.pos;
		PoseStack poseStack = context.poseStack();
		poseStack.pushPose();
		poseStack.translate(-cam.x, -cam.y, -cam.z);

		context.submitNodeCollector().order(0).submitCustomGeometry(
			poseStack,
			RenderTypes.entityTranslucent(TextureAtlas.LOCATION_BLOCKS, false),
			(pose, vc) -> renderClouds(mc, pose, vc, (float) cam.x, (float) cam.y, (float) cam.z)
		);

		poseStack.popPose();
	}

	private static void renderClouds(
		Minecraft mc,
		PoseStack.Pose pose,
		VertexConsumer vc,
		float camX,
		float camY,
		float camZ
	) {
		TextureAtlasSprite sprite = mc.getAtlasManager()
			.getAtlasOrThrow(AtlasIds.BLOCKS)
			.getSprite(CLOUD_TEX_ID);
		long profT0 = PerfProfiler.isEnabled() ? System.nanoTime() : 0L;
		float u0 = sprite.getU0();
		float u1 = sprite.getU1();
		float v0 = sprite.getV0();
		float v1 = sprite.getV1();

		long nowNanos = System.nanoTime();
		float frameDt = lastFrameNanos == 0L ? 0.016f : Math.min(0.05f, Math.max(0.0f, (nowNanos - lastFrameNanos) / 1_000_000_000.0f));
		lastFrameNanos = nowNanos;
		cloudDriftX += WeatherClientState.getWindX() * 0.14 * frameDt;
		cloudDriftZ += WeatherClientState.getWindZ() * 0.14 * frameDt;

		float timeSec = (mc.level.getGameTime() % 240000L) / 20.0f;
		float sunFactor = Math.max(0.24f, 1.0f - mc.level.getSkyDarken() * 0.068f);
		float flash = WeatherClientState.getSkyFlash() * 0.45f;

		List<ModPayloads.StormCellInfo> cells = WeatherClientState.getCells();
		int originCellX = (int) Math.floor(camX / CELL_SIZE) - GRID_RADIUS;
		int originCellZ = (int) Math.floor(camZ / CELL_SIZE) - GRID_RADIUS;
		int size = CLOUD_GRID_SIZE;
		int vSize = CLOUD_VERTEX_SIZE;

		float[] density = CLOUD_DENSITY;
		float[] storminess = CLOUD_STORMINESS;
		long nowMs = System.currentTimeMillis();
		boolean needRebuild = mc.level != lastGridLevel
			|| originCellX != lastGridOriginX
			|| originCellZ != lastGridOriginZ
			|| (nowMs - lastGridRebuildMs) >= 50L;

		if (needRebuild) {
			lastGridOriginX = originCellX;
			lastGridOriginZ = originCellZ;
			lastGridRebuildMs = nowMs;
			lastGridDriftX = cloudDriftX;
			lastGridDriftZ = cloudDriftZ;
			lastGridLevel = mc.level;

			int cellCount = cells.size();
			if (cellCount > cellDirX.length) {
				cellDirX = new float[cellCount];
				cellDirZ = new float[cellCount];
				cellPerpX = new float[cellCount];
				cellPerpZ = new float[cellCount];
			}
			for (int ci = 0; ci < cellCount; ci++) {
				ModPayloads.StormCellInfo c = cells.get(ci);
				if (c.kind() == 1 || c.kind() == 4 || c.kind() == 5) {
					float vLen = (float) Math.hypot(c.velX(), c.velZ());
					float dirX = vLen > 1e-4f ? c.velX() / vLen : 1.0f;
					float dirZ = vLen > 1e-4f ? c.velZ() / vLen : 0.0f;
					cellDirX[ci] = dirX;
					cellDirZ[ci] = dirZ;
					cellPerpX[ci] = -dirZ;
					cellPerpZ[ci] = dirX;
				}
			}
			float driftX = (float) lastGridDriftX;
			float driftZ = (float) lastGridDriftZ;
			boolean anyVisible = false;

			for (int vx = 0; vx < vSize; vx++) {
				float wx = (originCellX + vx) * CELL_SIZE;
				for (int vz = 0; vz < vSize; vz++) {
					float wz = (originCellZ + vz) * CELL_SIZE;

					// Fair-weather scattered cumulus noise + fine cloud detail octave (same drift frame)
					float sx = (wx - driftX) * 0.0085f;
					float sz = (wz - driftZ) * 0.0085f;
					float n1 = valueNoise(sx, sz);
					float n2 = valueNoise(sx * 2.3f + 17.3f, sz * 2.3f - 9.1f);
					float n3 = valueNoise(sx * 4.7f - 31.7f, sz * 4.7f + 13.4f);
					float baseCloud = Math.max(0.0f, (n1 * 0.62f + n2 * 0.26f + n3 * 0.12f) - 0.50f) * 2.1f;
					float d = Math.min(0.70f, baseCloud);
					float st = 0.0f;

				for (int ci = 0; ci < cellCount; ci++) {
					ModPayloads.StormCellInfo c = cells.get(ci);
					float cx = c.centerX();
					float cz = c.centerZ();
					if (c.kind() == 0) {
						// HighPressure: clear subsidence dome
						float dist = (float) Math.hypot(wx - cx, wz - cz);
						float clear = 1.0f - smoothstep(c.radius() * 0.35f, c.radius() * 1.15f, dist);
						d *= (1.0f - clear * 0.90f);
					} else if (c.kind() == 3) {
						// FairCumulus: drifting scattered fair-weather cumulus cells (elongated into cloud streets if halfLength > 1)
						float dist;
						if (c.halfLength() > 1.0f) {
							float dirX = cellDirX[ci], dirZ = cellDirZ[ci];
							float perpX = cellPerpX[ci], perpZ = cellPerpZ[ci];
							float relX = wx - cx, relZ = wz - cz;
							float along = relX * dirX + relZ * dirZ;
							float across = relX * perpX + relZ * perpZ;
							float clampedAlong = Math.max(-c.halfLength(), Math.min(c.halfLength(), along));
							dist = (float) Math.hypot(along - clampedAlong, across);
						} else {
							dist = (float) Math.hypot(wx - cx, wz - cz);
						}
						if (dist < c.radius()) {
							float env = 1.0f - smoothstep(c.radius() * 0.40f, c.radius(), dist);
							float puffs = Math.max(0.0f, n2 - 0.35f) * 1.45f;
							d = Math.min(0.85f, d + env * puffs * 0.45f);
						}
					} else if (c.kind() == 4) {
						// ColdFront: elongated linear convergence band + wider stratiform deck for gentle fronts
						float dirX = cellDirX[ci], dirZ = cellDirZ[ci];
						float perpX = cellPerpX[ci], perpZ = cellPerpZ[ci];
						float relX = wx - cx, relZ = wz - cz;
						float alongFront = relX * perpX + relZ * perpZ;
						float acrossFront = relX * dirX + relZ * dirZ;
						float clampedAlong = Math.max(-c.halfLength(), Math.min(c.halfLength(), alongFront));
						float segDist = (float) Math.hypot(alongFront - clampedAlong, acrossFront);
						float deckMult = c.intensity() < 0.85f ? 1.85f : 1.45f;
						float band = (1.0f - smoothstep(c.radius() * 0.30f, c.radius() * deckMult, segDist)) * Math.min(1.1f, c.intensity());
						float frontD = Math.min(0.95f, band * (0.78f + 0.22f * n2));
						if (frontD > d) d = frontD;
						st = Math.max(st, Math.min(0.75f, band * 0.80f));
					} else if (c.kind() == 5) {
						// Supercell: compact rotating core + strongly sheared downstream anvil plume
						float dirX = cellDirX[ci], dirZ = cellDirZ[ci];
						float relX = wx - cx, relZ = wz - cz;
						float dist = (float) Math.hypot(relX, relZ);
						float alongShear = relX * dirX + relZ * dirZ;
						float perpShear = Math.abs(-relX * dirZ + relZ * dirX);
						float core = (1.0f - smoothstep(c.radius() * 0.42f, c.radius() * 1.02f, dist)) * Math.min(1.25f, c.intensity());
						float anvil = (alongShear > 0.0f && alongShear < c.radius() * 1.9f)
							? (1.0f - smoothstep(c.radius() * 0.55f, c.radius() * 1.9f, alongShear))
								* (1.0f - smoothstep(c.radius() * 0.35f, c.radius() * 1.05f, perpShear)) * 0.72f
							: 0.0f;
						float scD = Math.min(1.0f, Math.max(core, anvil) * (0.85f + 0.15f * n2));
						if (scD > d) d = scD;
						st = Math.max(st, Math.min(1.0f, core * 1.15f));
					} else if (c.kind() == 1) {
						// SquallLine: bowing linear convective arc + leading shelf cloud
						float dirX = cellDirX[ci], dirZ = cellDirZ[ci];
						float perpX = cellPerpX[ci], perpZ = cellPerpZ[ci];
						float relX = wx - cx, relZ = wz - cz;
						float alongFront = relX * perpX + relZ * perpZ;
						float acrossFront = relX * dirX + relZ * dirZ;
						float normAlong = Math.min(1.0f, Math.abs(alongFront) / Math.max(1.0f, c.halfLength()));
						float bowOffset = c.radius() * 0.38f * (1.0f - normAlong * normAlong);
						float bowedAcross = acrossFront - bowOffset;
						float clampedAlong = Math.max(-c.halfLength(), Math.min(c.halfLength(), alongFront));
						float segDist = (float) Math.hypot(alongFront - clampedAlong, bowedAcross);
						float anvilAhead = (bowedAcross > 0.0f && bowedAcross < c.radius() * 1.6f)
							? (1.0f - bowedAcross / (c.radius() * 1.6f)) * (1.0f - smoothstep(c.halfLength() * 0.7f, c.halfLength() + c.radius(), Math.abs(alongFront))) * 0.58f
							: 0.0f;
						float wall = (1.0f - smoothstep(c.radius() * 0.32f, c.radius() * 1.32f, segDist)) * Math.min(1.25f, c.intensity());
						float squallD = Math.min(1.0f, Math.max(wall, anvilAhead) * (0.82f + 0.18f * n2));
						if (squallD > d) {
							d = squallD;
						}
						st = Math.max(st, Math.min(1.0f, wall * 1.1f));
					} else if (c.kind() == 2 || c.kind() == 6) {
						// Cyclone / SuperCyclone: open eye + spiral eyewall & outer rainbands
						float dx = wx - cx;
						float dz = wz - cz;
						float r = (float) Math.hypot(dx, dz);
						float reachMult = c.kind() == 6 ? 1.55f : 1.45f;
						if (r < c.radius() * reachMult) {
							float theta = (float) Math.atan2(dz, dx);
							float arms = c.kind() == 6 ? 4.0f : 3.0f;
							float spiral = 0.5f + 0.5f * (float) Math.sin(arms * theta - r * 0.032f + timeSec * 0.25f);
							float eyeClear = smoothstep(c.radius() * 0.10f, c.radius() * 0.24f, r);
							float envelope = 1.0f - smoothstep(c.radius() * 0.45f, c.radius() * reachMult, r);
							float cycD = envelope * eyeClear * (0.65f + 0.35f * spiral) * Math.min(1.3f, c.intensity());
							cycD = Math.min(1.0f, cycD);
							if (cycD > d) {
								d = cycD;
							}
							st = Math.max(st, Math.min(1.0f, envelope * eyeClear * c.intensity()));
						}
					}
				}
				int idx = vx * vSize + vz;
				density[idx] = d;
				storminess[idx] = st;
				if (d > 0.05f) {
					anyVisible = true;
				}
			}
		}
		lastGridHasVisibleClouds = anyVisible;
		}
		if (!lastGridHasVisibleClouds) {
			if (profT0 != 0L) {
				PerfProfiler.recordCloud(System.nanoTime() - profT0);
			}
			return;
		}

		float driftOffX = (float) (cloudDriftX - lastGridDriftX);
		float driftOffZ = (float) (cloudDriftZ - lastGridDriftZ);
		float maxCloudDist = GRID_RADIUS * CELL_SIZE * 0.98f;
		float fadeStart = maxCloudDist * 0.88f;

		Matrix4f mat = pose.pose();
		int fullLight = LightCoordsUtil.pack(15, 15);
		for (int gx = 0; gx < size; gx++) {
			float x0 = (originCellX + gx) * CELL_SIZE + driftOffX;
			float x1 = x0 + CELL_SIZE;
			for (int gz = 0; gz < size; gz++) {
				int i00 = gx * vSize + gz;
				int i01 = gx * vSize + (gz + 1);
				int i11 = (gx + 1) * vSize + (gz + 1);
				int i10 = (gx + 1) * vSize + gz;

				float d00 = density[i00], d01 = density[i01], d11 = density[i11], d10 = density[i10];
				if (d00 <= 0.05f && d01 <= 0.05f && d11 <= 0.05f && d10 <= 0.05f) {
					continue;
				}
				float z0 = (originCellZ + gz) * CELL_SIZE + driftOffZ;
				float z1 = z0 + CELL_SIZE;

				float f00 = 1.0f - smoothstep(fadeStart, maxCloudDist, (float) Math.hypot(x0 - camX, z0 - camZ));
				float f01 = 1.0f - smoothstep(fadeStart, maxCloudDist, (float) Math.hypot(x0 - camX, z1 - camZ));
				float f11 = 1.0f - smoothstep(fadeStart, maxCloudDist, (float) Math.hypot(x1 - camX, z1 - camZ));
				float f10 = 1.0f - smoothstep(fadeStart, maxCloudDist, (float) Math.hypot(x1 - camX, z0 - camZ));
				if (f00 <= 0.005f && f01 <= 0.005f && f11 <= 0.005f && f10 <= 0.005f) {
					continue;
				}

				float st00 = storminess[i00], st01 = storminess[i01], st11 = storminess[i11], st10 = storminess[i10];
				float y0_00 = BASE_CLOUD_Y - st00 * 14.0f;
				float y0_01 = BASE_CLOUD_Y - st01 * 14.0f;
				float y0_11 = BASE_CLOUD_Y - st11 * 14.0f;
				float y0_10 = BASE_CLOUD_Y - st10 * 14.0f;

				float y1_00 = y0_00 + 3.5f + d00 * 8.5f + st00 * 5.0f;
				float y1_01 = y0_01 + 3.5f + d01 * 8.5f + st01 * 5.0f;
				float y1_11 = y0_11 + 3.5f + d11 * 8.5f + st11 * 5.0f;
				float y1_10 = y0_10 + 3.5f + d10 * 8.5f + st10 * 5.0f;

				// Bottom face (shared corner vertices -> zero grid cuts, smooth radial horizon fade)
				emitCloudVertex(vc, mat, pose, x0, y0_00, z0, u0, v0, d00, st00, sunFactor, flash, f00, true, fullLight, 0, -1, 0);
				emitCloudVertex(vc, mat, pose, x1, y0_10, z0, u1, v0, d10, st10, sunFactor, flash, f10, true, fullLight, 0, -1, 0);
				emitCloudVertex(vc, mat, pose, x1, y0_11, z1, u1, v1, d11, st11, sunFactor, flash, f11, true, fullLight, 0, -1, 0);
				emitCloudVertex(vc, mat, pose, x0, y0_01, z1, u0, v1, d01, st01, sunFactor, flash, f01, true, fullLight, 0, -1, 0);

				// Top face when camera is high (airships)
				if (camY > BASE_CLOUD_Y - 22.0f) {
					emitCloudVertex(vc, mat, pose, x0, y1_00, z0, u0, v0, d00, st00, sunFactor, flash, f00, false, fullLight, 0, 1, 0);
					emitCloudVertex(vc, mat, pose, x0, y1_01, z1, u0, v1, d01, st01, sunFactor, flash, f01, false, fullLight, 0, 1, 0);
					emitCloudVertex(vc, mat, pose, x1, y1_11, z1, u1, v1, d11, st11, sunFactor, flash, f11, false, fullLight, 0, 1, 0);
					emitCloudVertex(vc, mat, pose, x1, y1_10, z0, u1, v0, d10, st10, sunFactor, flash, f10, false, fullLight, 0, 1, 0);
				}

				// Lower scud / shelf / eyewall formations derived from active storm cell storminess
				float sc00 = smoothstep(0.26f, 0.72f, st00) * smoothstep(0.16f, 0.55f, d00);
				float sc01 = smoothstep(0.26f, 0.72f, st01) * smoothstep(0.16f, 0.55f, d01);
				float sc11 = smoothstep(0.26f, 0.72f, st11) * smoothstep(0.16f, 0.55f, d11);
				float sc10 = smoothstep(0.26f, 0.72f, st10) * smoothstep(0.16f, 0.55f, d10);
				if (sc00 > 0.05f || sc01 > 0.05f || sc11 > 0.05f || sc10 > 0.05f) {
					float sy00 = BASE_CLOUD_Y - 28.0f - st00 * 18.0f;
					float sy01 = BASE_CLOUD_Y - 28.0f - st01 * 18.0f;
					float sy11 = BASE_CLOUD_Y - 28.0f - st11 * 18.0f;
					float sy10 = BASE_CLOUD_Y - 28.0f - st10 * 18.0f;
					emitCloudVertex(vc, mat, pose, x0, sy00, z0, u0, v0, sc00 * 0.72f, Math.min(1.0f, st00 * 1.15f), sunFactor, flash * 0.75f, f00, true, fullLight, 0, -1, 0);
					emitCloudVertex(vc, mat, pose, x1, sy10, z0, u1, v0, sc10 * 0.72f, Math.min(1.0f, st10 * 1.15f), sunFactor, flash * 0.75f, f10, true, fullLight, 0, -1, 0);
					emitCloudVertex(vc, mat, pose, x1, sy11, z1, u1, v1, sc11 * 0.72f, Math.min(1.0f, st11 * 1.15f), sunFactor, flash * 0.75f, f11, true, fullLight, 0, -1, 0);
					emitCloudVertex(vc, mat, pose, x0, sy01, z1, u0, v1, sc01 * 0.72f, Math.min(1.0f, st01 * 1.15f), sunFactor, flash * 0.75f, f01, true, fullLight, 0, -1, 0);
				}
			}
		}
		if (profT0 != 0L) {
			PerfProfiler.recordCloud(System.nanoTime() - profT0);
		}
	}

	private static void emitCloudVertex(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float x, float y, float z,
		float u, float v,
		float d, float st,
		float sunFactor, float flash, float edgeFade,
		boolean bottom, int light,
		float nx, float ny, float nz
	) {
		int r = (int) Math.min(255, ((248 - st * 172) * sunFactor) + flash * 160);
		int g = (int) Math.min(255, ((250 - st * 168) * sunFactor) + flash * 165);
		int b = (int) Math.min(255, ((255 - st * 155) * sunFactor) + flash * 185);
		if (bottom) {
			r = (int) (r * (0.86f - st * 0.16f));
			g = (int) (g * (0.86f - st * 0.16f));
			b = (int) (b * (0.89f - st * 0.14f));
		}
		int alpha = (int) Math.max(0, Math.min(242, smoothstep(0.05f, 0.45f, d) * (165 + d * 80) * edgeFade));
		vc.addVertex(mat, x, y, z).setColor(r, g, b, alpha).setUv(u, v).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
	}

	public static float sampleOverheadCloudDensity(float wx, float wz) {
		float sx = (wx - (float) cloudDriftX) * 0.0085f;
		float sz = (wz - (float) cloudDriftZ) * 0.0085f;
		float n1 = valueNoise(sx, sz);
		float n2 = valueNoise(sx * 2.3f + 17.3f, sz * 2.3f - 9.1f);
		float n3 = valueNoise(sx * 4.7f - 31.7f, sz * 4.7f + 13.4f);
		float d = Math.min(0.70f, Math.max(0.0f, (n1 * 0.62f + n2 * 0.26f + n3 * 0.12f) - 0.50f) * 2.1f);
		for (ModPayloads.StormCellInfo c : WeatherClientState.getCells()) {
			if (c.kind() == 0 && c.radius() > 1.0f) {
				float dist = (float) Math.hypot(wx - c.centerX(), wz - c.centerZ());
				float clear = 1.0f - smoothstep(c.radius() * 0.35f, c.radius() * 1.1f, dist);
				d *= (1.0f - clear * 0.88f);
			}
		}
		return d;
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
