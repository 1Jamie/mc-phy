package com.mcphy.client.render;

import com.mcphy.PerfProfiler;
import com.mcphy.client.weather.WeatherClientState;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.HullPocketHelper;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Renders the claimed shallow-water wave crests, troughs, and overland storm pools
 * on top of chunk columns where vanilla water quads are suppressed by FluidRendererMixin.
 */
public final class RegionalWaveRenderer {
	private static final Identifier WATER_STILL_ID = Identifier.withDefaultNamespace("block/water_still");

	private record WaveSnapshot(ModPayloads.RegionalWavePayload payload, long arrivalNanos) {
	}

	private static volatile ModPayloads.RegionalWavePayload latest;
	private static volatile ModPayloads.RegionalWavePayload lastRendered;
	private static final java.util.ArrayList<WaveSnapshot> SNAPSHOT_QUEUE = new java.util.ArrayList<>(12);
	private static long nextSeqNanos = 0L;
	private static long lastPacketWallNanos = 0L;
	private static long smoothedIntervalNanos = 50_000_000L;
	private static long renderClockNanos = 0L;
	private static double renderClockFrac = 0.0;
	private static long lastRenderNanos = 0L;
	private static float frameTimeSec = 0.0f;
	private static float frameWindSpeed = 4.5f;
	private static float[] swashFoam = new float[0];
	private static float[] swashFoamAlt = new float[0];
	private static int swashOriginX = Integer.MIN_VALUE;
	private static int swashOriginZ = Integer.MIN_VALUE;
	private static float[] wakeFoam = new float[0];
	private static float[] wakeFoamAlt = new float[0];
	private static int wakeOriginX = Integer.MIN_VALUE;
	private static int wakeOriginZ = Integer.MIN_VALUE;
	private static int[] cachedCoarseColor = new int[0];
	private static int[] cachedCoarseLight = new int[0];
	private static boolean[] cachedCoarseUniformColor = new boolean[0];
	private static PhysicsVesselEntity[] scratchActiveVessels = new PhysicsVesselEntity[16];
	private static float[] scratchVesselRadiusSq = new float[16];
	private static int prevActiveVesselCount = 0;
	private static int cachedBiomeOriginX = Integer.MIN_VALUE;
	private static int cachedBiomeOriginZ = Integer.MIN_VALUE;
	private static long lastBiomeSampleNanos = 0L;
	private static int[] cachedMacroColor = new int[0];
	private static int cachedMacroColorOriginX = Integer.MIN_VALUE;
	private static int cachedMacroColorOriginZ = Integer.MIN_VALUE;
	private static long lastMacroColorSampleNanos = 0L;
	private static final Set<Long> CLAIMED_CHUNKS = ConcurrentHashMap.newKeySet();
	private static final java.util.Map<Long, Integer> CLAIMED_CHUNK_COUNTS = new java.util.HashMap<>();

	// Reusable per-frame scratch buffers (eliminates ~400 KB/frame GC pressure)
	private static float[] scratchMCornerY = new float[0];
	private static float[] scratchMCornerCurv = new float[0];
	private static float[] scratchMFade = new float[0];
	private static int cachedMFadeMs = -1;
	private static float[] scratchInterpMacroY = new float[0];
	private static boolean[] scratchInterpMacroWet = new boolean[0];
	private static float[] scratchInterpCoarseY = new float[0];
	private static boolean[] scratchInterpCoarseWet = new boolean[0];
	private static float[] scratchCCornerY = new float[0];
	private static float[] scratchCCornerCurv = new float[0];
	private static boolean[] scratchCAnyWet = new boolean[0];
	private static float[] scratchInterpCellY = new float[0];
	private static boolean[] scratchInterpCellWet = new boolean[0];
	private static float[] scratchInterpCellWeight = new float[0];
	private static float[] scratchCornerY = new float[0];
	private static float[] scratchCornerCurv = new float[0];
	private static boolean[] scratchCornerWet = new boolean[0];
	private static boolean[] scratchCornerFullWet = new boolean[0];
	private static boolean[] scratchCornerShore = new boolean[0];
	private static float[] scratchCornerWakeFoam = new float[0];
	private static float[] scratchVesselHf = new float[0];
	private static float[] stokesSmoothY = new float[0];
	private static float[] stokesRawCurv = new float[0];
	private static float[] vtxNx = new float[0];
	private static float[] vtxNy = new float[0];
	private static float[] vtxNz = new float[0];
	private static float[] vtxShade = new float[0];
	private static float[] vtxWhitecap = new float[0];
	private static float[] vtxShoreInstant = new float[0];
	private static float[] vtxTmpNx = new float[0];
	private static float[] vtxTmpNy = new float[0];
	private static float[] vtxTmpNz = new float[0];
	private static WaveSnapshot cachedMidMacroSnapB = null;
	private static float cachedMidMacroT = -1.0f;
	private static ModPayloads.RegionalWavePayload prevClaimedPayload = null;
	// Lightweight client-side wave jitter diagnostics (logs at most once per 1.5s when triggered)
	private static long jitterLastLogNanos = 0L;
	private static int jitterUnderruns = 0;
	private static int jitterOriginShifts = 0;
	private static int jitterDirtyChunks = 0;
	private static int jitterFineRev = 0;
	private static int jitterCoarseRev = 0;
	private static int jitterMacroRev = 0;
	private static float jitterMaxRevAmp = 0.0f;
	private static long jitterMinBufMs = Long.MAX_VALUE;
	private static long jitterMaxFrameMs = 0L;
	private static ModPayloads.RegionalWavePayload jitterPrevSnap = null;
	private static ModPayloads.RegionalWavePayload jitterPrev2Snap = null;
	private static final int FINE_TILE_SIZE = 8;
	private static boolean[] fineTileVis = new boolean[0];
	private static boolean[] fineTileHaloVis = new boolean[0];
	private static int[] scratchSeamDist = new int[0];
	private static float[] scratchSeamRestY = new float[0];
	private static ModPayloads.RegionalWavePayload cachedSeamPayload = null;
	private static boolean cachedSeamHasAny = false;
	private static int cachedSeamOriginX = Integer.MIN_VALUE;
	private static int cachedSeamOriginZ = Integer.MIN_VALUE;
	private static int cachedSeamSeaY = Integer.MIN_VALUE;
	private static int cachedSeamClaimedHash = 0;
	private static int[] seamFrontierA = new int[512];
	private static int[] seamFrontierB = new int[512];
	private static final BlockPos.MutableBlockPos SEAM_CURSOR = new BlockPos.MutableBlockPos();

	private RegionalWaveRenderer() {
	}

	public static void reset() {
		latest = null;
		synchronized (SNAPSHOT_QUEUE) {
			SNAPSHOT_QUEUE.clear();
			nextSeqNanos = 0L;
			lastPacketWallNanos = 0L;
			smoothedIntervalNanos = 50_000_000L;
			renderClockNanos = 0L;
			renderClockFrac = 0.0;
		}
		lastRenderNanos = 0L;
		swashFoam = new float[0];
		swashOriginX = Integer.MIN_VALUE;
		swashOriginZ = Integer.MIN_VALUE;
		wakeFoam = new float[0];
		wakeOriginX = Integer.MIN_VALUE;
		wakeOriginZ = Integer.MIN_VALUE;
		cachedCoarseColor = new int[0];
		cachedCoarseLight = new int[0];
		cachedBiomeOriginX = Integer.MIN_VALUE;
		cachedBiomeOriginZ = Integer.MIN_VALUE;
		lastBiomeSampleNanos = 0L;
		cachedMacroColor = new int[0];
		cachedMacroColorOriginX = Integer.MIN_VALUE;
		cachedMacroColorOriginZ = Integer.MIN_VALUE;
		lastMacroColorSampleNanos = 0L;
		CLAIMED_CHUNKS.clear();
		CLAIMED_CHUNK_COUNTS.clear();
		cachedMidMacroSnapB = null;
		cachedMidMacroT = -1.0f;
		prevClaimedPayload = null;
		jitterPrevSnap = null;
		jitterPrev2Snap = null;
		jitterLastLogNanos = 0L;
		jitterUnderruns = 0;
		jitterOriginShifts = 0;
		jitterDirtyChunks = 0;
		jitterFineRev = 0;
		jitterCoarseRev = 0;
		jitterMacroRev = 0;
		jitterMaxRevAmp = 0.0f;
		jitterMinBufMs = Long.MAX_VALUE;
		jitterMaxFrameMs = 0L;
		cachedSeamPayload = null;
	}

	public static void update(ModPayloads.RegionalWavePayload payload) {
		ModPayloads.RegionalWavePayload prev = latest;
		latest = payload;
		if (payload != null) {
			synchronized (SNAPSHOT_QUEUE) {
				// Reset playback queue cleanly on teleport/world-reload origin jumps
				if (prev != null && (Math.abs(payload.originX() - prev.originX()) > 32
					|| Math.abs(payload.originZ() - prev.originZ()) > 32)) {
					SNAPSHOT_QUEUE.clear();
					renderClockNanos = 0L;
					renderClockFrac = 0.0;
					nextSeqNanos = 0L;
					lastPacketWallNanos = 0L;
				}
				nextSeqNanos += 50_000_000L; // Exact 20 Hz (50ms) simulation time per server broadcast
				SNAPSHOT_QUEUE.add(new WaveSnapshot(payload, nextSeqNanos));
				if (SNAPSHOT_QUEUE.size() > 48) {
					SNAPSHOT_QUEUE.remove(0);
				}
			}
		}
	}

	private static void syncClaimedChunks(
		Minecraft mc,
		ModPayloads.RegionalWavePayload payload,
		ModPayloads.RegionalWavePayload prev
	) {
		if (mc.level == null || mc.player == null || payload == null) {
			return;
		}
		int pChunkX = ((int) Math.floor(mc.player.getX())) >> 4;
		int pChunkZ = ((int) Math.floor(mc.player.getZ())) >> 4;
		int secY = ((int) Math.floor(payload.seaLevel())) >> 4;

		java.util.Map<Long, Integer> claimedColCounts = new java.util.HashMap<>();
		int sx = payload.sizeX();
		int sz = payload.sizeZ();

		int minFCx = payload.originX() >> 4;
		int maxFCx = (payload.originX() + sx - 1) >> 4;
		int minFCz = payload.originZ() >> 4;
		int maxFCz = (payload.originZ() + sz - 1) >> 4;
		for (int cx = minFCx; cx <= maxFCx; cx++) {
			int x0 = Math.max(0, (cx << 4) - payload.originX());
			int x1 = Math.min(sx, ((cx + 1) << 4) - payload.originX());
			for (int cz = minFCz; cz <= maxFCz; cz++) {
				int z0 = Math.max(0, (cz << 4) - payload.originZ());
				int z1 = Math.min(sz, ((cz + 1) << 4) - payload.originZ());
				int cnt = 0;
				for (int x = x0; x < x1; x++) {
					int row = x * sz;
					for (int z = z0; z < z1; z++) {
						if (payload.isClaimed(row + z)) {
							cnt++;
						}
					}
				}
				if (cnt > 0) {
					claimedColCounts.put((((long) cx) << 32) | (cz & 0xFFFFFFFFL), cnt);
				}
			}
		}
		// Also promote mid-LOD (384x384) and macro (1024x1024) ocean chunks so vanilla water does not double-layer
		int cs = payload.coarseSize();
		int cStepUpdate = (cs > 0 && cs <= 48) ? 8 : 4;
		for (int x = 0; x < cs; x++) {
			int wx = payload.coarseOriginX() + x * cStepUpdate;
			int cx = wx >> 4;
			for (int z = 0; z < cs; z++) {
				if (payload.isCoarseWet(x * cs + z)) {
					int cz = (payload.coarseOriginZ() + z * cStepUpdate) >> 4;
					long ck = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
					Integer cur = claimedColCounts.get(ck);
					claimedColCounts.put(ck, cur == null ? 1 : cur + 1);
				}
			}
		}
		int ms = payload.macroSize();
		float mHalf = ms * 0.5f;
		for (int x = 0; x < ms; x++) {
			int wx = payload.macroOriginX() + x * 16;
			int cx = wx >> 4;
			for (int z = 0; z < ms; z++) {
				if (payload.isMacroWet(x * ms + z)) {
					// Match render()'s mFade cutoff so outer macro corners never hide vanilla water without drawing macro water
					if (mHalf > 0.0f) {
						float rx = (x + 0.5f - mHalf) / mHalf;
						float rz = (z + 0.5f - mHalf) / mHalf;
						if (rx * rx + rz * rz >= 0.94f * 0.94f) {
							continue;
						}
					}
					int cz = (payload.macroOriginZ() + z * 16) >> 4;
					long ck = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
					Integer cur = claimedColCounts.get(ck);
					claimedColCounts.put(ck, cur == null ? 1 : cur + 1);
				}
			}
		}

		// Promote chunks within render distance + 1; demote when > render distance + 3 away
		int rd = mc.options.renderDistance().get();
		int promoteDistSq = (rd + 1) * (rd + 1);
		int demoteDistSq = (rd + 3) * (rd + 3);
		Iterator<Long> it = CLAIMED_CHUNKS.iterator();
		while (it.hasNext()) {
			long key = it.next();
			int cx = (int) (key >> 32);
			int cz = (int) key;
			int dx = cx - pChunkX;
			int dz = cz - pChunkZ;
			if (!claimedColCounts.containsKey(key) || (dx * dx + dz * dz) > demoteDistSq) {
				it.remove();
				CLAIMED_CHUNK_COUNTS.remove(key);
				mc.level.setSectionRangeDirty(cx, secY - 1, cz, cx, secY + 2, cz);
				jitterDirtyChunks++;
			}
		}
		boolean fineOriginMoved = prev == null
			|| prev.originX() != payload.originX()
			|| prev.originZ() != payload.originZ();
		int minFineCx = payload.originX() >> 4;
		int maxFineCx = (payload.originX() + sx - 1) >> 4;
		int minFineCz = payload.originZ() >> 4;
		int maxFineCz = (payload.originZ() + sz - 1) >> 4;

		int prevMinFineCx = prev != null ? (prev.originX() >> 4) : Integer.MAX_VALUE;
		int prevMaxFineCx = prev != null ? ((prev.originX() + prev.sizeX() - 1) >> 4) : Integer.MIN_VALUE;
		int prevMinFineCz = prev != null ? (prev.originZ() >> 4) : Integer.MAX_VALUE;
		int prevMaxFineCz = prev != null ? ((prev.originZ() + prev.sizeZ() - 1) >> 4) : Integer.MIN_VALUE;

		for (java.util.Map.Entry<Long, Integer> entry : claimedColCounts.entrySet()) {
			long key = entry.getKey();
			int newCount = entry.getValue();
			int cx = (int) (key >> 32);
			int cz = (int) key;
			if (!mc.level.hasChunk(cx, cz)) {
				continue;
			}
			if (CLAIMED_CHUNKS.contains(key)) {
				Integer prevCount = CLAIMED_CHUNK_COUNTS.get(key);
				boolean countChanged = prevCount == null || prevCount.intValue() != newCount;
				boolean crossedFineMid = false;
				if (fineOriginMoved) {
					boolean inNow = cx >= minFineCx && cx <= maxFineCx && cz >= minFineCz && cz <= maxFineCz;
					boolean inPrev = cx >= prevMinFineCx && cx <= prevMaxFineCx && cz >= prevMinFineCz && cz <= prevMaxFineCz;
					crossedFineMid = (inNow != inPrev);
				}
				if (countChanged || crossedFineMid) {
					CLAIMED_CHUNK_COUNTS.put(key, newCount);
					mc.level.setSectionRangeDirty(cx, secY - 1, cz, cx, secY + 2, cz);
					jitterDirtyChunks++;
				}
				continue;
			}
			int dx = cx - pChunkX;
			int dz = cz - pChunkZ;
			if (dx * dx + dz * dz <= promoteDistSq) {
				CLAIMED_CHUNKS.add(key);
				CLAIMED_CHUNK_COUNTS.put(key, newCount);
				mc.level.setSectionRangeDirty(cx, secY - 1, cz, cx, secY + 2, cz);
				jitterDirtyChunks++;
			}
		}
	}

	/**
	 * Per-column check used by FluidRendererMixin so only claimed fine/mid ocean columns
	 * inside promoted chunks suppress vanilla water quads.
	 */
	public static boolean isColumnClaimed(int wx, int wz) {
		ModPayloads.RegionalWavePayload data = lastRendered != null ? lastRendered : latest;
		if (data == null) {
			return false;
		}
		long chunkKey = (((long) (wx >> 4)) << 32) | ((wz >> 4) & 0xFFFFFFFFL);
		if (!CLAIMED_CHUNKS.contains(chunkKey)) {
			return false;
		}
		int gx = wx - data.originX();
		int gz = wz - data.originZ();
		if (gx >= 0 && gz >= 0 && gx < data.sizeX() && gz < data.sizeZ()) {
			return data.isClaimed(gx * data.sizeZ() + gz);
		}
		int cs = data.coarseSize();
		int cStepCol = (cs > 0 && cs <= 48) ? 8 : 4;
		int cx = Math.floorDiv(wx - data.coarseOriginX(), cStepCol);
		int cz = Math.floorDiv(wz - data.coarseOriginZ(), cStepCol);
		if (cx >= 0 && cz >= 0 && cx < cs && cz < cs) {
			return data.isCoarseWet(cx * cs + cz);
		}
		int mx = Math.floorDiv(wx - data.macroOriginX(), 16);
		int mz = Math.floorDiv(wz - data.macroOriginZ(), 16);
		int ms = data.macroSize();
		if (mx >= 0 && mz >= 0 && mx < ms && mz < ms) {
			return data.isMacroWet(mx * ms + mz);
		}
		return false;
	}

	private static float shoreApronWeight(ModPayloads.RegionalWavePayload data, float[] h, int cx, int cz, int sx, int sz) {
		float hSelf = h[cx * sz + cz];
		float maxWetH = hSelf;
		boolean hasWetNeighbor = false;
		if (cx > 0) {
			int nIdx = (cx - 1) * sz + cz;
			if (data.isClaimed(nIdx)) {
				hasWetNeighbor = true;
				if (h[nIdx] > maxWetH) maxWetH = h[nIdx];
			}
		}
		if (cx + 1 < sx) {
			int nIdx = (cx + 1) * sz + cz;
			if (data.isClaimed(nIdx)) {
				hasWetNeighbor = true;
				if (h[nIdx] > maxWetH) maxWetH = h[nIdx];
			}
		}
		if (cz > 0) {
			int nIdx = cx * sz + (cz - 1);
			if (data.isClaimed(nIdx)) {
				hasWetNeighbor = true;
				if (h[nIdx] > maxWetH) maxWetH = h[nIdx];
			}
		}
		if (cz + 1 < sz) {
			int nIdx = cx * sz + (cz + 1);
			if (data.isClaimed(nIdx)) {
				hasWetNeighbor = true;
				if (h[nIdx] > maxWetH) maxWetH = h[nIdx];
			}
		}
		if (!hasWetNeighbor) {
			return 0.0f;
		}
		return smoothstep(0.05f, 0.11f, maxWetH - hSelf);
	}

	/**
	 * Samples the client-cached regional wave height at (worldX, worldZ).
	 * Returns fallback if outside the active wave grid or on dry land.
	 */
	public static float sampleWaveHeight(double worldX, double worldZ, float fallback) {
		ModPayloads.RegionalWavePayload data = latest;
		if (data == null) {
			return fallback;
		}
		int gx = (int) Math.floor(worldX) - data.originX();
		int gz = (int) Math.floor(worldZ) - data.originZ();
		if (gx >= 0 && gz >= 0 && gx < data.sizeX() && gz < data.sizeZ()) {
			int idx = gx * data.sizeZ() + gz;
			return data.isWet(idx) ? data.heights()[idx] : fallback;
		}
		int cs = data.coarseSize();
		int cStepSamp = (cs > 0 && cs <= 48) ? 8 : 4;
		int cx = Math.floorDiv((int) Math.floor(worldX) - data.coarseOriginX(), cStepSamp);
		int cz = Math.floorDiv((int) Math.floor(worldZ) - data.coarseOriginZ(), cStepSamp);
		if (cx >= 0 && cz >= 0 && cx < cs && cz < cs) {
			int cidx = cx * cs + cz;
			return data.isCoarseWet(cidx) ? data.coarseHeights()[cidx] : fallback;
		}
		return fallback;
	}

	public static void initialize() {
		LevelRenderEvents.COLLECT_SUBMITS.register(RegionalWaveRenderer::onCollectSubmits);
	}

	/**
	 * Spawns client-side breaking surf spray and foam particles where steep waves crash onto
	 * shorelines and seawalls (called once per client tick).
	 */
	public static void tickSurfParticles(Minecraft mc) {
		ModPayloads.RegionalWavePayload data = latest;
		if (data == null || mc.level == null || mc.player == null || mc.isPaused()) {
			return;
		}
		int sx = data.sizeX();
		int sz = data.sizeZ();
		float[] h = data.heights();
		if (sx <= 2 || sz <= 2 || h.length < sx * sz) {
			return;
		}
		float sea = data.seaLevel();
		float windSpeed = WeatherClientState.hasData() ? WeatherClientState.getWindSpeedHoriz() : 4.5f;
		if (windSpeed < 2.2f) {
			return; // Glassy calm doldrums: no breaking surf spray
		}
		var rng = mc.level.getRandom();
		int px = (int) Math.floor(mc.player.getX());
		int pz = (int) Math.floor(mc.player.getZ());
		int minX = Math.max(1, px - 36 - data.originX());
		int maxX = Math.min(sx - 2, px + 36 - data.originX());
		int minZ = Math.max(1, pz - 36 - data.originZ());
		int maxZ = Math.min(sz - 2, pz + 36 - data.originZ());

		List<PhysicsVesselEntity> vessels = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			mc.player.getBoundingBox().inflate(36.0)
		);
		Vector3f probe = new Vector3f();
		Quaternionf invRot = new Quaternionf();

		float windX = WeatherClientState.hasData() ? WeatherClientState.getWindX() : 0.0f;
		float windZ = WeatherClientState.hasData() ? WeatherClientState.getWindZ() : 0.0f;

		int spawned = 0;
		for (int x = minX; x <= maxX && spawned < 10; x += 2) {
			for (int z = minZ; z <= maxZ && spawned < 10; z += 2) {
				int idx = x * sz + z;
				if (!data.isWet(idx)) {
					continue;
				}
				boolean dryMx = !data.isWet((x - 1) * sz + z);
				boolean dryPx = !data.isWet((x + 1) * sz + z);
				boolean dryMz = !data.isWet(x * sz + (z - 1));
				boolean dryPz = !data.isWet(x * sz + (z + 1));
				boolean shore = dryMx || dryPx || dryMz || dryPz;
				float hi = h[idx];
				float dh = Math.max(
					Math.abs(h[(x + 1) * sz + z] - h[(x - 1) * sz + z]),
					Math.abs(h[x * sz + (z + 1)] - h[x * sz + (z - 1)])
				) * 0.5f;

				if (shore && hi > sea + 0.12f && dh > 0.18f && rng.nextFloat() < 0.28f) {
					double wx = data.originX() + x + rng.nextDouble();
					double wz = data.originZ() + z + rng.nextDouble();
					if (isPointInDryHullList(vessels, (float) wx, hi + 0.08f, (float) wz, probe, invRot)) {
						continue;
					}
					float snx = (dryPx ? 1.0f : 0.0f) - (dryMx ? 1.0f : 0.0f);
					float snz = (dryPz ? 1.0f : 0.0f) - (dryMz ? 1.0f : 0.0f);
					float snLen = (float) Math.hypot(snx, snz);
					if (snLen > 0.1f) {
						snx /= snLen;
						snz /= snLen;
					}
					mc.level.addParticle(
						ParticleTypes.SPLASH,
						wx, hi + 0.08, wz,
						snx * (0.06 + dh * 0.14) + windX * 0.012,
						0.10 + dh * 0.28,
						snz * (0.06 + dh * 0.14) + windZ * 0.012
					);
					spawned++;
				} else if (!shore && dh > 0.36f && hi > sea + 0.40f && windSpeed > 10.5f && rng.nextFloat() < 0.10f) {
					double wx = data.originX() + x + rng.nextDouble();
					double wz = data.originZ() + z + rng.nextDouble();
					if (isPointInDryHullList(vessels, (float) wx, hi + 0.05f, (float) wz, probe, invRot)) {
						continue;
					}
					mc.level.addParticle(
						ParticleTypes.SPLASH,
						wx, hi + 0.05, wz,
						windX * 0.022,
						0.08 + dh * 0.18,
						windZ * 0.022
					);
					spawned++;
				}
			}
		}

		// Relative-velocity bow spray when moving vessels slam into wave crests
		Vector3f rWorld = new Vector3f();
		Vector3f vHit = new Vector3f();
		for (PhysicsVesselEntity vessel : vessels) {
			float speed = (float) Math.hypot(vessel.getLinVel().x, vessel.getLinVel().z);
			if (speed < 1.8f || vessel.getVoxels().isEmpty()) {
				continue;
			}
			float[] vhf = vessel.getHeightfield();
			int vsx = vessel.getHfSizeX();
			int vsz = vessel.getHfSizeZ();
			if (vhf == null || vhf.length < vsx * vsz || vsx <= 2 || vsz <= 2) {
				continue;
			}
			int vox = vessel.getHfOriginX();
			int voz = vessel.getHfOriginZ();
			Vector3f com = vessel.getComLocal();
			Quaternionf rot = vessel.getRotation();
			Vector3f linVel = vessel.getLinVel();
			Vector3f angVel = vessel.getAngVel();

			for (int k = 0; k < 4; k++) {
				var v = vessel.getVoxels().get(rng.nextInt(vessel.getVoxels().size()));
				if ((v.flags() & 1) == 0) {
					continue;
				}
				rWorld.set(v.lx() - com.x, v.ly() - com.y, v.lz() - com.z).rotate(rot);
				double wx = vessel.getX() + rWorld.x;
				double wy = vessel.getY() + rWorld.y;
				double wz = vessel.getZ() + rWorld.z;
				int lx = (int) Math.floor(wx) - vox;
				int lz = (int) Math.floor(wz) - voz;
				if (lx < 0 || lx >= vsx || lz < 0 || lz >= vsz) {
					continue;
				}
				float localH = vhf[lz * vsx + lx];
				if (Math.abs(wy - localH) > 0.65f || localH < sea + 0.12f) {
					continue;
				}
				if (isPointInDryHullList(vessels, (float) wx, localH + 0.15f, (float) wz, probe, invRot)) {
					continue;
				}
				// Inherit 55% of hull's local normal/surface velocity + upward/outward scatter
				vHit.set(angVel).cross(rWorld).add(linVel);
				double vx = vHit.x * 0.05 * 0.55 + (rng.nextDouble() - 0.5) * 0.08;
				double vy = Math.max(0.08, vHit.y * 0.05 * 0.45 + 0.12 + speed * 0.015);
				double vz = vHit.z * 0.05 * 0.55 + (rng.nextDouble() - 0.5) * 0.08;
				mc.level.addParticle(ParticleTypes.SPLASH, wx, localH + 0.15, wz, vx, vy, vz);
			}
		}
	}

	public static boolean isPointInDryHullList(
		List<PhysicsVesselEntity> vessels,
		float wx,
		float wy,
		float wz,
		Vector3f probe,
		Quaternionf invRot
	) {
		for (PhysicsVesselEntity v : vessels) {
			if (v.isWreck() || v.getDryPockets().dryColumns().isEmpty()) {
				continue;
			}
			float dx = wx - (float) v.getX();
			float dy = wy - (float) v.getY();
			float dz = wz - (float) v.getZ();
			if (dx * dx + dy * dy + dz * dz > 36.0f * 36.0f) {
				continue;
			}
			invRot.set(v.getRotation()).invert();
			probe.set(dx, dy, dz)
				.rotate(invRot)
				.add(v.getComLocal().x + 0.5f, v.getComLocal().y + 0.5f, v.getComLocal().z + 0.5f);
			for (HullPocketHelper.DryColumn col : v.getDryPockets().dryColumns()) {
				if (Math.abs(probe.x - (col.lx() + 0.5f)) <= 0.90f
					&& Math.abs(probe.z - (col.lz() + 0.5f)) <= 0.90f
					&& probe.y >= col.minDryY() - 0.15f && probe.y <= col.maxDryY() + 1.35f) {
					return true;
				}
			}
		}
		return false;
	}

	private static void onCollectSubmits(LevelRenderContext context) {
		ModPayloads.RegionalWavePayload data = latest;
		if (data == null || data.sizeX() <= 2 || data.sizeZ() <= 2) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null) {
			return;
		}

		List<PhysicsVesselEntity> nearbyVessels = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			mc.player.getBoundingBox().inflate(56.0)
		);

		Vec3 cam = context.levelState().cameraRenderState.pos;
		Vec3 look = mc.player.getLookAngle();
		PoseStack poseStack = context.poseStack();
		poseStack.pushPose();
		poseStack.translate(-cam.x, -cam.y, -cam.z);

		context.submitNodeCollector().order(0).submitCustomGeometry(
			poseStack,
			IrisCompat.getWaterRenderType(),
			(pose, vc) -> {
				IrisCompat.beginWaterBlock(vc, data.originX(), (int) Math.floor(data.seaLevel()), data.originZ());
				try {
					renderRegionalSurface(
						pose, vc, data, nearbyVessels,
						(float) cam.x, (float) cam.y, (float) cam.z, (float) look.x, (float) look.z
					);
				} finally {
					IrisCompat.endWaterBlock(vc);
				}
			}
		);

		poseStack.popPose();
	}

	private static void renderRegionalSurface(
		PoseStack.Pose pose,
		VertexConsumer vc,
		ModPayloads.RegionalWavePayload data,
		List<PhysicsVesselEntity> vessels,
		float camX,
		float camY,
		float camZ,
		float lookX,
		float lookZ
	) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			return;
		}
		long profT0 = PerfProfiler.isEnabled() ? System.nanoTime() : 0L;
		TextureAtlasSprite sprite = mc.getAtlasManager()
			.getAtlasOrThrow(AtlasIds.BLOCKS)
			.getSprite(WATER_STILL_ID);
		float u0 = sprite.getU0();
		float u1 = sprite.getU1();
		float v0 = sprite.getV0();
		float v1 = sprite.getV1();

		Matrix4f mat = pose.pose();
		int sx = data.sizeX();
		int sz = data.sizeZ();
		float[] h = data.heights();
		float sea = data.seaLevel();
		int sampleY = (int) Math.ceil(sea) + 1;

		// Precompute vessel horizontal bounding radii so 95%+ of quads skip hull checks in O(1)
		int vesselCount = 0;
		if (vessels.size() > scratchActiveVessels.length) {
			scratchActiveVessels = new PhysicsVesselEntity[vessels.size()];
			scratchVesselRadiusSq = new float[vessels.size()];
		}
		PhysicsVesselEntity[] activeVessels = scratchActiveVessels;
		float[] vesselRadiusSq = scratchVesselRadiusSq;
		for (PhysicsVesselEntity v : vessels) {
			if (!v.isWreck() && !v.getDryPockets().dryColumns().isEmpty()) {
				activeVessels[vesselCount] = v;
				float maxR = 4.0f;
				for (HullPocketHelper.DryColumn col : v.getDryPockets().dryColumns()) {
					float rx = Math.abs(col.lx() - v.getComLocal().x) + 2.0f;
					float rz = Math.abs(col.lz() - v.getComLocal().z) + 2.0f;
					maxR = Math.max(maxR, (float) Math.hypot(rx, rz));
				}
				vesselRadiusSq[vesselCount] = maxR * maxR;
				vesselCount++;
			}
		}
		if (vesselCount < prevActiveVesselCount) {
			Arrays.fill(activeVessels, vesselCount, prevActiveVesselCount, null);
		}
		prevActiveVesselCount = vesselCount;

		// Sample biome water color & world light on a coarse 8x8-block grid (cached ~200ms)
		int step = 8;
		int csx = (sx + step - 1) / step + 1;
		int csz = (sz + step - 1) / step + 1;
		long nowNanos = System.nanoTime();
		if (cachedCoarseColor.length != csx * csz
			|| cachedBiomeOriginX != data.originX()
			|| cachedBiomeOriginZ != data.originZ()
			|| (nowNanos - lastBiomeSampleNanos) > 200_000_000L) {
			if (cachedCoarseColor.length != csx * csz) {
				cachedCoarseColor = new int[csx * csz];
				cachedCoarseLight = new int[csx * csz];
				cachedCoarseUniformColor = new boolean[Math.max(1, (csx - 1) * (csz - 1))];
			}
			BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
			for (int cx = 0; cx < csx; cx++) {
				int wx = data.originX() + Math.min(sx - 1, cx * step);
				for (int cz = 0; cz < csz; cz++) {
					int wz = data.originZ() + Math.min(sz - 1, cz * step);
					cursor.set(wx, sampleY, wz);
					int cIdx = cx * csz + cz;
					cachedCoarseColor[cIdx] = BiomeColors.getAverageWaterColor(mc.level, cursor);
					// Walk upward out of solid shoreline blocks so sky/block light never reads 0 inside terrain
					int ly = sampleY;
					while (ly < sampleY + 24 && !mc.level.getBlockState(cursor).getCollisionShape(mc.level, cursor).isEmpty()) {
						ly++;
						cursor.setY(ly);
					}
					int sky = mc.level.getBrightness(LightLayer.SKY, cursor);
					int block = mc.level.getBrightness(LightLayer.BLOCK, cursor);
					cachedCoarseLight[cIdx] = (sky << 20) | (block << 4);
				}
			}
			for (int cx = 0; cx < csx - 1; cx++) {
				for (int cz = 0; cz < csz - 1; cz++) {
					int c00 = cachedCoarseColor[cx * csz + cz];
					cachedCoarseUniformColor[cx * (csz - 1) + cz] =
						c00 == cachedCoarseColor[cx * csz + cz + 1]
						&& c00 == cachedCoarseColor[(cx + 1) * csz + cz]
						&& c00 == cachedCoarseColor[(cx + 1) * csz + cz + 1];
				}
			}
			cachedBiomeOriginX = data.originX();
			cachedBiomeOriginZ = data.originZ();
			lastBiomeSampleNanos = nowNanos;
		}
		int[] coarseColor = cachedCoarseColor;
		int[] coarseLight = cachedCoarseLight;

		Vector3f probe = new Vector3f();
		Quaternionf invRot = new Quaternionf();

		// Monotonic adaptive jitter-buffered snapshot interpolation:
		// automatically adapts to server broadcast cadence (20 Hz / 10 Hz / etc.) and prevents
		// underrun freezes, 10 Hz ramping, and 1-2 frame rewinds.
		double frameDtNanos = lastRenderNanos == 0L ? 16_000_000.0 : Math.min(500_000_000.0, Math.max(0.0, (double) (nowNanos - lastRenderNanos)));
		float frameDt = (float) (frameDtNanos / 1_000_000_000.0);
		lastRenderNanos = nowNanos;
		frameTimeSec = (frameTimeSec + frameDt) % 4096.0f;
		frameWindSpeed = WeatherClientState.hasData() ? WeatherClientState.getWindSpeedHoriz() : 4.5f;

		WaveSnapshot snap0 = null;
		WaveSnapshot snapA = null;
		WaveSnapshot snapB = null;
		WaveSnapshot snap3 = null;
		ModPayloads.RegionalWavePayload prev = null;
		float interpT = 1.0f;
		synchronized (SNAPSHOT_QUEUE) {
			if (!SNAPSHOT_QUEUE.isEmpty()) {
				WaveSnapshot oldest = SNAPSHOT_QUEUE.get(0);
				WaveSnapshot newest = SNAPSHOT_QUEUE.get(SNAPSHOT_QUEUE.size() - 1);
				long targetBufferNanos = 300_000_000L;
				long deadbandNanos = 140_000_000L;
				long bufferRemaining = newest.arrivalNanos - renderClockNanos;
				if (renderClockNanos == 0L || renderClockNanos < oldest.arrivalNanos) {
					renderClockNanos = Math.max(oldest.arrivalNanos, newest.arrivalNanos - targetBufferNanos);
					renderClockFrac = 0.0;
				} else if (bufferRemaining > 1_500_000_000L) {
					// Loading screen / teleport burst: snap clock forward to steady target buffer
					renderClockNanos = Math.max(oldest.arrivalNanos, newest.arrivalNanos - targetBufferNanos);
					renderClockFrac = 0.0;
				} else {
					long error = bufferRemaining - targetBufferNanos;
					long bufMs = bufferRemaining / 1_000_000L;
					if (bufMs < jitterMinBufMs) jitterMinBufMs = bufMs;
					double rate = 1.0;
					if (bufferRemaining <= 0L) {
						rate = 0.0;
						jitterUnderruns++;
					} else if (Math.abs(error) > deadbandNanos) {
						double excess = error > 0 ? (error - deadbandNanos) : (error + deadbandNanos);
						double minRate = bufferRemaining < 80_000_000L ? 0.90 : 0.96;
						rate = Math.max(minRate, Math.min(1.04, 1.0 + (excess / (double) targetBufferNanos) * 0.04));
					}
					double clockStep = frameDtNanos * rate + renderClockFrac;
					long whole = (long) clockStep;
					renderClockFrac = clockStep - whole;
					long nextClock = renderClockNanos + whole;
					renderClockNanos = Math.min(newest.arrivalNanos, nextClock);
				}

				int idxA = 0;
				int idxB = SNAPSHOT_QUEUE.size() - 1;
				for (int i = 0; i < SNAPSHOT_QUEUE.size() - 1; i++) {
					WaveSnapshot s0 = SNAPSHOT_QUEUE.get(i);
					WaveSnapshot s1 = SNAPSHOT_QUEUE.get(i + 1);
					if (renderClockNanos >= s0.arrivalNanos && renderClockNanos <= s1.arrivalNanos) {
						idxA = i;
						idxB = i + 1;
						break;
					}
					if (renderClockNanos > s1.arrivalNanos) {
						idxA = i + 1;
						idxB = i + 1;
					}
				}
				snapA = SNAPSHOT_QUEUE.get(idxA);
				snapB = SNAPSHOT_QUEUE.get(idxB);
				snap0 = SNAPSHOT_QUEUE.get(Math.max(0, idxA - 1));
				snap3 = SNAPSHOT_QUEUE.get(Math.min(SNAPSHOT_QUEUE.size() - 1, idxB + 1));
				if (snapA != snapB && snapB.arrivalNanos > snapA.arrivalNanos) {
					prev = snapA.payload;
					data = snapB.payload;
					sx = data.sizeX();
					sz = data.sizeZ();
					h = data.heights();
					interpT = Math.max(0.0f, Math.min(1.0f,
						(float) (renderClockNanos - snapA.arrivalNanos) / (float) (snapB.arrivalNanos - snapA.arrivalNanos)));
				} else {
					data = snapB.payload;
					prev = snapB.payload;
					sx = data.sizeX();
					sz = data.sizeZ();
					h = data.heights();
					interpT = 1.0f;
				}
			}
		}
		lastRendered = data;
		long frameMs = (long) (frameDt * 1000.0f);
		if (frameMs > jitterMaxFrameMs) jitterMaxFrameMs = frameMs;
		if (data != prevClaimedPayload) {
			if (prevClaimedPayload != null && (data.originX() != prevClaimedPayload.originX() || data.originZ() != prevClaimedPayload.originZ())) {
				jitterOriginShifts++;
			}
			// Sparse reversal check across fine/coarse/macro when a new snapshot becomes active
			if (jitterPrevSnap != null && jitterPrev2Snap != null
				&& data.sizeX() == jitterPrevSnap.sizeX() && data.sizeX() == jitterPrev2Snap.sizeX()
				&& data.originX() == jitterPrevSnap.originX() && data.originZ() == jitterPrevSnap.originZ()
				&& data.originX() == jitterPrev2Snap.originX() && data.originZ() == jitterPrev2Snap.originZ()) {
				float[] h0 = jitterPrev2Snap.heights();
				float[] h1 = jitterPrevSnap.heights();
				float[] h2 = data.heights();
				int fLen = Math.min(h0.length, Math.min(h1.length, h2.length));
				int fStep = Math.max(1, data.sizeX() / 16);
				for (int ix = 0; ix < data.sizeX(); ix += fStep) {
					for (int iz = 0; iz < data.sizeZ(); iz += fStep) {
						int idx = ix * data.sizeZ() + iz;
						if (idx < fLen && data.isClaimed(idx)) {
							float d1 = h1[idx] - h0[idx];
							float d2 = h2[idx] - h1[idx];
							if (d1 * d2 < 0.0f) {
								float amp = Math.min(Math.abs(d1), Math.abs(d2));
								if (amp > 0.015f) {
									jitterFineRev++;
									if (amp > jitterMaxRevAmp) jitterMaxRevAmp = amp;
								}
							}
						}
					}
				}
				int csChk = data.coarseSize();
				if (csChk > 2 && csChk == jitterPrevSnap.coarseSize() && csChk == jitterPrev2Snap.coarseSize()
					&& data.coarseOriginX() == jitterPrevSnap.coarseOriginX() && data.coarseOriginZ() == jitterPrevSnap.coarseOriginZ()) {
					float[] c0 = jitterPrev2Snap.coarseHeights();
					float[] c1 = jitterPrevSnap.coarseHeights();
					float[] c2 = data.coarseHeights();
					int cLen = Math.min(c0.length, Math.min(c1.length, c2.length));
					for (int i = 0; i < cLen; i += 4) {
						if (data.isCoarseWet(i)) {
							float d1 = c1[i] - c0[i];
							float d2 = c2[i] - c1[i];
							if (d1 * d2 < 0.0f) {
								float amp = Math.min(Math.abs(d1), Math.abs(d2));
								if (amp > 0.015f) {
									jitterCoarseRev++;
									if (amp > jitterMaxRevAmp) jitterMaxRevAmp = amp;
								}
							}
						}
					}
				}
				int msChk = data.macroSize();
				if (msChk > 2 && msChk == jitterPrevSnap.macroSize() && msChk == jitterPrev2Snap.macroSize()
					&& data.macroOriginX() == jitterPrevSnap.macroOriginX() && data.macroOriginZ() == jitterPrevSnap.macroOriginZ()) {
					float[] m0 = jitterPrev2Snap.macroHeights();
					float[] m1 = jitterPrevSnap.macroHeights();
					float[] m2 = data.macroHeights();
					int mLen = Math.min(m0.length, Math.min(m1.length, m2.length));
					for (int i = 0; i < mLen; i += 4) {
						if (data.isMacroWet(i)) {
							float d1 = m1[i] - m0[i];
							float d2 = m2[i] - m1[i];
							if (d1 * d2 < 0.0f) {
								float amp = Math.min(Math.abs(d1), Math.abs(d2));
								if (amp > 0.015f) {
									jitterMacroRev++;
									if (amp > jitterMaxRevAmp) jitterMaxRevAmp = amp;
								}
							}
						}
					}
				}
			}
			jitterPrev2Snap = jitterPrevSnap;
			jitterPrevSnap = data;
			syncClaimedChunks(mc, data, prevClaimedPayload);
			prevClaimedPayload = data;
		}
		if (PerfProfiler.isEnabled() && nowNanos - jitterLastLogNanos >= 1_500_000_000L) {
			if (jitterUnderruns > 0 || jitterFineRev > 0 || jitterCoarseRev > 0 || jitterMacroRev > 0
				|| jitterOriginShifts > 0 || jitterDirtyChunks > 0 || jitterMaxFrameMs >= 60) {
				com.mcphy.McPhyMod.LOGGER.info(
					"[mc-phy-wave-jitter] underrun={} minBuf={}ms maxFrame={}ms originShifts={} dirtyChunks={} rev(f/c/m)={}/{}/{} maxRevAmp={}",
					jitterUnderruns,
					jitterMinBufMs == Long.MAX_VALUE ? -1 : jitterMinBufMs,
					jitterMaxFrameMs,
					jitterOriginShifts,
					jitterDirtyChunks,
					jitterFineRev,
					jitterCoarseRev,
					jitterMacroRev,
					String.format(java.util.Locale.ROOT, "%.3f", jitterMaxRevAmp)
				);
			}
			jitterLastLogNanos = nowNanos;
			jitterUnderruns = 0;
			jitterOriginShifts = 0;
			jitterDirtyChunks = 0;
			jitterFineRev = 0;
			jitterCoarseRev = 0;
			jitterMacroRev = 0;
			jitterMaxRevAmp = 0.0f;
			jitterMinBufMs = Long.MAX_VALUE;
			jitterMaxFrameMs = 0L;
		}

		// 0A + 0B. Precompute Tier-0 Macro & Tier-1 Mid corner heights at 20 Hz (once per snapshot)
		int ms = data.macroSize();
		float[] mh = data.macroHeights();
		int mStep = 16;
		boolean hasMacro = ms > 2 && mh.length >= ms * ms;
		int cs = data.coarseSize();
		float[] ch = data.coarseHeights();
		int cStep = (cs > 0 && cs <= 48) ? 8 : 4;
		boolean hasCoarse = cs > 2 && ch.length >= cs * cs;
		boolean needMidMacroPrep = (hasMacro || hasCoarse) && (
			(snapB != cachedMidMacroSnapB)
			|| (hasMacro && scratchMCornerY.length < (ms + 1) * (ms + 1))
			|| (hasCoarse && scratchCCornerY.length < (cs + 1) * (cs + 1))
			|| Math.abs(interpT - cachedMidMacroT) > 0.002f
		);
		float[] mCornerY = hasMacro ? scratchMCornerY : null;
		float[] mCornerCurv = hasMacro ? scratchMCornerCurv : null;
		float[] mFade = hasMacro ? scratchMFade : null;
		float[] cCornerY = hasCoarse ? scratchCCornerY : null;
		float[] cCornerCurv = hasCoarse ? scratchCCornerCurv : null;

		if (needMidMacroPrep) {
			cachedMidMacroSnapB = snapB;
			cachedMidMacroT = interpT;
			if (hasMacro) {
				boolean canInterpMacro = prev != null
					&& prev.macroSize() == ms
					&& prev.macroHeights().length == mh.length;
				float[] prevMh = canInterpMacro ? prev.macroHeights() : mh;
				int mShiftX = canInterpMacro ? (data.macroOriginX() - prev.macroOriginX()) / mStep : 0;
				int mShiftZ = canInterpMacro ? (data.macroOriginZ() - prev.macroOriginZ()) / mStep : 0;
				float mHalf = ms * 0.5f;
				int mCells = ms * ms;
				if (scratchInterpMacroY.length < mCells) {
					scratchInterpMacroY = new float[mCells];
					scratchInterpMacroWet = new boolean[mCells];
				}
				float[] interpMacroY = scratchInterpMacroY;
				boolean[] interpMacroWet = scratchInterpMacroWet;
				for (int cx = 0; cx < ms; cx++) {
					int px = cx + mShiftX;
					boolean pxIn = canInterpMacro && px >= 0 && px < ms;
					for (int cz = 0; cz < ms; cz++) {
						int idx = cx * ms + cz;
						boolean wet = data.isMacroWet(idx);
						interpMacroWet[idx] = wet;
						if (wet) {
							int pz = cz + mShiftZ;
							float pVal = (pxIn && pz >= 0 && pz < ms) ? prevMh[px * ms + pz] : mh[idx];
							interpMacroY[idx] = pVal + (mh[idx] - pVal) * interpT;
						}
					}
				}

				int mVerts = (ms + 1) * (ms + 1);
				if (scratchMCornerY.length < mVerts) {
					scratchMCornerY = new float[mVerts];
					scratchMCornerCurv = new float[mVerts];
					scratchMFade = new float[mVerts];
					cachedMFadeMs = -1;
				}
				mCornerY = scratchMCornerY;
				mCornerCurv = scratchMCornerCurv;
				mFade = scratchMFade;
				if (cachedMFadeMs != ms) {
					cachedMFadeMs = ms;
					for (int vx = 0; vx <= ms; vx++) {
						for (int vz = 0; vz <= ms; vz++) {
							mFade[vx * (ms + 1) + vz] = radialFade(vx, vz, mHalf, mHalf);
						}
					}
				}
				java.util.Arrays.fill(mCornerCurv, 0, mVerts, 0.0f);
				for (int vx = 0; vx <= ms; vx++) {
					int cx0 = Math.max(0, vx - 1);
					int cx1 = Math.min(ms - 1, vx);
					for (int vz = 0; vz <= ms; vz++) {
						int vIdx = vx * (ms + 1) + vz;
						int cz0 = Math.max(0, vz - 1);
						int cz1 = Math.min(ms - 1, vz);
						int i00 = cx0 * ms + cz0;
						int i01 = cx0 * ms + cz1;
						int i10 = cx1 * ms + cz0;
						int i11 = cx1 * ms + cz1;
						if (interpMacroWet[i00] && interpMacroWet[i01] && interpMacroWet[i10] && interpMacroWet[i11]) {
							float avg = (interpMacroY[i00] + interpMacroY[i01] + interpMacroY[i10] + interpMacroY[i11]) * 0.25f;
							mCornerY[vIdx] = sea + (avg - sea) * mFade[vIdx] + 0.004f;
						} else {
							mCornerY[vIdx] = sea + 0.004f;
						}
					}
				}
			}

			if (hasCoarse) {
				boolean canInterpCoarse = prev != null
					&& prev.coarseSize() == cs
					&& prev.coarseHeights().length == ch.length;
				boolean canHermiteCoarse = canInterpCoarse
					&& snap0 != null && snap0.payload.coarseSize() == cs && snap0.payload.coarseHeights().length == ch.length
					&& snap3 != null && snap3.payload.coarseSize() == cs && snap3.payload.coarseHeights().length == ch.length;
				float[] prevCh = canInterpCoarse ? prev.coarseHeights() : ch;
				float[] ch0Arr = canHermiteCoarse ? snap0.payload.coarseHeights() : prevCh;
				float[] ch3Arr = canHermiteCoarse ? snap3.payload.coarseHeights() : ch;
				int cShiftX = canInterpCoarse ? (data.coarseOriginX() - prev.coarseOriginX()) / cStep : 0;
				int cShiftZ = canInterpCoarse ? (data.coarseOriginZ() - prev.coarseOriginZ()) / cStep : 0;
				int c0ShiftX = canHermiteCoarse ? (data.coarseOriginX() - snap0.payload.coarseOriginX()) / cStep : 0;
				int c0ShiftZ = canHermiteCoarse ? (data.coarseOriginZ() - snap0.payload.coarseOriginZ()) / cStep : 0;
				int c3ShiftX = canHermiteCoarse ? (data.coarseOriginX() - snap3.payload.coarseOriginX()) / cStep : 0;
				int c3ShiftZ = canHermiteCoarse ? (data.coarseOriginZ() - snap3.payload.coarseOriginZ()) / cStep : 0;
				int cCells = cs * cs;
				if (scratchInterpCoarseY.length < cCells) {
					scratchInterpCoarseY = new float[cCells];
					scratchInterpCoarseWet = new boolean[cCells];
				}
				float[] interpCoarseY = scratchInterpCoarseY;
				boolean[] interpCoarseWet = scratchInterpCoarseWet;
				for (int cx = 0; cx < cs; cx++) {
					int px = cx + cShiftX;
					int x0 = cx + c0ShiftX;
					int x3 = cx + c3ShiftX;
					boolean pxIn = canInterpCoarse && px >= 0 && px < cs;
					boolean x0In = canHermiteCoarse && x0 >= 0 && x0 < cs;
					boolean x3In = canHermiteCoarse && x3 >= 0 && x3 < cs;
					for (int cz = 0; cz < cs; cz++) {
						int idx = cx * cs + cz;
						boolean wet = data.isCoarseWet(idx);
						interpCoarseWet[idx] = wet;
						if (wet) {
							int pz = cz + cShiftZ;
							float p1 = (pxIn && pz >= 0 && pz < cs) ? prevCh[px * cs + pz] : ch[idx];
							float p2 = ch[idx];
							if (x0In && x3In) {
								int z0 = cz + c0ShiftZ;
								int z3 = cz + c3ShiftZ;
								float p0 = (z0 >= 0 && z0 < cs) ? ch0Arr[x0 * cs + z0] : p1;
								float p3 = (z3 >= 0 && z3 < cs) ? ch3Arr[x3 * cs + z3] : p2;
								interpCoarseY[idx] = monotoneHermite(p0, p1, p2, p3, interpT);
							} else {
								interpCoarseY[idx] = p1 + (p2 - p1) * interpT;
							}
						}
					}
				}

				int cVerts = (cs + 1) * (cs + 1);
				if (scratchCCornerY.length < cVerts) {
					scratchCCornerY = new float[cVerts];
					scratchCCornerCurv = new float[cVerts];
					scratchCAnyWet = new boolean[cVerts];
				}
				cCornerY = scratchCCornerY;
				cCornerCurv = scratchCCornerCurv;
				boolean[] cAnyWet = scratchCAnyWet;
				java.util.Arrays.fill(cCornerCurv, 0, cVerts, 0.0f);
				for (int vx = 0; vx <= cs; vx++) {
					int cx0 = Math.max(0, vx - 1);
					int cx1 = Math.min(cs - 1, vx);
					for (int vz = 0; vz <= cs; vz++) {
						int vIdx = vx * (cs + 1) + vz;
						int cz0 = Math.max(0, vz - 1);
						int cz1 = Math.min(cs - 1, vz);
						float sum = 0.0f;
						int wetCount = 0;
						int i00 = cx0 * cs + cz0;
						int i01 = cx0 * cs + cz1;
						int i10 = cx1 * cs + cz0;
						int i11 = cx1 * cs + cz1;
						if (interpCoarseWet[i00]) { sum += interpCoarseY[i00]; wetCount++; }
						if (interpCoarseWet[i01]) { sum += interpCoarseY[i01]; wetCount++; }
						if (interpCoarseWet[i10]) { sum += interpCoarseY[i10]; wetCount++; }
						if (interpCoarseWet[i11]) { sum += interpCoarseY[i11]; wetCount++; }
						cCornerY[vIdx] = wetCount == 4 ? (sum * 0.25f) + 0.004f : sea + 0.004f;
						cAnyWet[vIdx] = wetCount > 0;
					}
				}
				if (hasMacro) {
					for (int vx = 0; vx <= cs; vx++) {
						for (int vz = 0; vz <= cs; vz++) {
							int vIdx = vx * (cs + 1) + vz;
							int edgeDist = Math.min(Math.min(vx, cs - vx), Math.min(vz, cs - vz));
							if (edgeDist < 6 && cAnyWet[vIdx]) {
								float blend = smoothstep(0.0f, 6.0f, edgeDist);
								int wx = data.coarseOriginX() + vx * cStep;
								int wz = data.coarseOriginZ() + vz * cStep;
								float macroY = sampleCoarseCornerBilinear(wx, wz, mCornerY, data.macroOriginX(), data.macroOriginZ(), ms, mStep, cCornerY[vIdx]);
								float macroCurv = sampleCoarseCornerBilinear(wx, wz, mCornerCurv, data.macroOriginX(), data.macroOriginZ(), ms, mStep, cCornerCurv[vIdx]);
								cCornerY[vIdx] = macroY + (cCornerY[vIdx] - macroY) * blend;
								cCornerCurv[vIdx] = macroCurv + (cCornerCurv[vIdx] - macroCurv) * blend;
							}
						}
					}
				}
			}
		}

		// 1. Fine 1x1 inner grid: interpolate raw PDE cell heights via C1-continuous monotone
		//    Hermite (zero overshoot, zero 10 Hz velocity kinks), average onto corners, then shape.
		boolean canInterpFine = prev != null && prev.sizeX() == sx && prev.sizeZ() == sz && prev.heights().length == h.length;
		boolean canHermiteFine = canInterpFine
			&& snap0 != null && snap0.payload.sizeX() == sx && snap0.payload.sizeZ() == sz && snap0.payload.heights().length == h.length
			&& snap3 != null && snap3.payload.sizeX() == sx && snap3.payload.sizeZ() == sz && snap3.payload.heights().length == h.length;
		float[] prevH = canInterpFine ? prev.heights() : h;
		float[] h0Arr = canHermiteFine ? snap0.payload.heights() : prevH;
		float[] h3Arr = canHermiteFine ? snap3.payload.heights() : h;
		int fShiftX = canInterpFine ? (data.originX() - prev.originX()) : 0;
		int fShiftZ = canInterpFine ? (data.originZ() - prev.originZ()) : 0;
		int f0ShiftX = canHermiteFine ? (data.originX() - snap0.payload.originX()) : 0;
		int f0ShiftZ = canHermiteFine ? (data.originZ() - snap0.payload.originZ()) : 0;
		int f3ShiftX = canHermiteFine ? (data.originX() - snap3.payload.originX()) : 0;
		int f3ShiftZ = canHermiteFine ? (data.originZ() - snap3.payload.originZ()) : 0;

		int fineCells = sx * sz;
		if (scratchInterpCellY.length < fineCells) {
			scratchInterpCellY = new float[fineCells];
			scratchInterpCellWet = new boolean[fineCells];
			scratchInterpCellWeight = new float[fineCells];
		}
		float ht2 = interpT * interpT;
		float ht3 = ht2 * interpT;
		float hh00 = 2.0f * ht3 - 3.0f * ht2 + 1.0f;
		float hh10 = ht3 - 2.0f * ht2 + interpT;
		float hh01 = -2.0f * ht3 + 3.0f * ht2;
		float hh11 = ht3 - ht2;
		float[] interpCellY = scratchInterpCellY;
		boolean[] interpCellWet = scratchInterpCellWet;
		float[] interpCellWeight = scratchInterpCellWeight;

		// Precompute 8x8 tile visibility + 1-tile halo so fInterp, stokes, and Fine skip off-screen tiles
		float rightX = -lookZ;
		float rightZ = lookX;
		float heightMargin = Math.max(0.0f, camY - sea) * 0.75f;
		int tilesX = (sx + FINE_TILE_SIZE - 1) / FINE_TILE_SIZE;
		int tilesZ = (sz + FINE_TILE_SIZE - 1) / FINE_TILE_SIZE;
		int totalTiles = tilesX * tilesZ;
		if (fineTileVis.length < totalTiles) {
			fineTileVis = new boolean[totalTiles];
			fineTileHaloVis = new boolean[totalTiles];
		}
		for (int tx = 0; tx < tilesX; tx++) {
			int x0 = tx * FINE_TILE_SIZE;
			int x1 = Math.min(sx, x0 + FINE_TILE_SIZE);
			float relX = (data.originX() + (x0 + x1) * 0.5f) - camX;
			for (int tz = 0; tz < tilesZ; tz++) {
				int z0 = tz * FINE_TILE_SIZE;
				int z1 = Math.min(sz, z0 + FINE_TILE_SIZE);
				float relZ = (data.originZ() + (z0 + z1) * 0.5f) - camZ;
				float fwdDot = relX * lookX + relZ * lookZ;
				boolean vis = fwdDot >= -(10.0f + heightMargin);
				if (vis && fwdDot > 10.0f) {
					float sideDot = Math.abs(relX * rightX + relZ * rightZ);
					if (sideDot > fwdDot * 1.35f + 10.0f + heightMargin) {
						vis = false;
					}
				}
				fineTileVis[tx * tilesZ + tz] = vis;
			}
		}
		for (int tx = 0; tx < tilesX; tx++) {
			int tx0 = Math.max(0, tx - 1);
			int tx1 = Math.min(tilesX - 1, tx + 1);
			for (int tz = 0; tz < tilesZ; tz++) {
				int tz0 = Math.max(0, tz - 1);
				int tz1 = Math.min(tilesZ - 1, tz + 1);
				boolean halo = false;
				for (int hx = tx0; hx <= tx1 && !halo; hx++) {
					for (int hz = tz0; hz <= tz1; hz++) {
						if (fineTileVis[hx * tilesZ + hz]) {
							halo = true;
							break;
						}
					}
				}
				fineTileHaloVis[tx * tilesZ + tz] = halo;
			}
		}

		boolean zeroShift = canHermiteFine && fShiftX == 0 && fShiftZ == 0 && f0ShiftX == 0 && f0ShiftZ == 0 && f3ShiftX == 0 && f3ShiftZ == 0;
		byte[] curWetMask = data.wetMask();
		byte[] curClaimedMask = data.claimedMask();
		byte[] prevWetMask = prev.wetMask();
		byte[] prevClaimedMask = prev.claimedMask();
		for (int tx = 0; tx < tilesX; tx++) {
			int xStart = tx * FINE_TILE_SIZE;
			int xEnd = Math.min(sx, xStart + FINE_TILE_SIZE);
			for (int tz = 0; tz < tilesZ; tz++) {
				int zStart = tz * FINE_TILE_SIZE;
				int zEnd = Math.min(sz, zStart + FINE_TILE_SIZE);
				if (!fineTileHaloVis[tx * tilesZ + tz]) {
					for (int cx = xStart; cx < xEnd; cx++) {
						java.util.Arrays.fill(interpCellWet, cx * sz + zStart, cx * sz + zEnd, false);
					}
					continue;
				}
				if (zeroShift) {
					for (int cx = xStart; cx < xEnd; cx++) {
						int row = cx * sz;
						for (int cz = zStart; cz < zEnd; cz++) {
							int idx = row + cz;
							int bIdx = idx >> 3;
							int bit = 1 << (idx & 7);
							boolean wetB = ((curWetMask[bIdx] | curClaimedMask[bIdx]) & bit) != 0;
							boolean wetA = ((prevWetMask[bIdx] | prevClaimedMask[bIdx]) & bit) != 0;
							if (wetB & wetA) {
								interpCellWet[idx] = true;
								interpCellWeight[idx] = 1.0f;
								float p0 = h0Arr[idx];
								float p1 = prevH[idx];
								float p2 = h[idx];
								float p3 = h3Arr[idx];
								float val = hh00 * p1 + hh10 * (0.45f * (p2 - p0)) + hh01 * p2 + hh11 * (0.45f * (p3 - p1));
								float lo = Math.min(p1, p2) - 0.12f;
								float hi = Math.max(p1, p2) + 0.12f;
								interpCellY[idx] = Math.max(lo, Math.min(hi, val));
							} else {
								float wB = wetB ? 1.0f : shoreApronWeight(data, h, cx, cz, sx, sz);
								float wA = wetA ? 1.0f : (canInterpFine ? shoreApronWeight(prev, prevH, cx, cz, sx, sz) : wB);
								float w = canInterpFine ? (wA + (wB - wA) * interpT) : wB;
								if (w > 0.001f) {
									interpCellWet[idx] = true;
									interpCellWeight[idx] = w;
									float p2 = h[idx];
									float p1 = (canInterpFine && (wetA || !wetB)) ? prevH[idx] : p2;
									interpCellY[idx] = p1 + (p2 - p1) * interpT;
								} else {
									interpCellWet[idx] = false;
									interpCellWeight[idx] = 0.0f;
								}
							}
						}
					}
				} else {
					for (int cx = xStart; cx < xEnd; cx++) {
						int px = cx + fShiftX;
						int x0 = cx + f0ShiftX;
						int x3 = cx + f3ShiftX;
						boolean pxIn = canInterpFine && px >= 0 && px < sx;
						boolean x0In = canHermiteFine && x0 >= 0 && x0 < sx;
						boolean x3In = canHermiteFine && x3 >= 0 && x3 < sx;
						for (int cz = zStart; cz < zEnd; cz++) {
							int idx = cx * sz + cz;
							int bIdx = idx >> 3;
							int bit = 1 << (idx & 7);
							boolean wetB = ((curWetMask[bIdx] | curClaimedMask[bIdx]) & bit) != 0;
							int pz = cz + fShiftZ;
							boolean prevIn = pxIn && pz >= 0 && pz < sz;
							boolean wetA = false;
							if (prevIn) {
								int pIdx = px * sz + pz;
								int pbIdx = pIdx >> 3;
								int pBit = 1 << (pIdx & 7);
								wetA = ((prevWetMask[pbIdx] | prevClaimedMask[pbIdx]) & pBit) != 0;
							}
							if (wetB && wetA) {
								interpCellWet[idx] = true;
								interpCellWeight[idx] = 1.0f;
								float p2 = h[idx];
								float p1 = prevH[px * sz + pz];
								if (x0In && x3In) {
									int z0 = cz + f0ShiftZ;
									int z3 = cz + f3ShiftZ;
									float p0 = (z0 >= 0 && z0 < sz) ? h0Arr[x0 * sz + z0] : p1;
									float p3 = (z3 >= 0 && z3 < sz) ? h3Arr[x3 * sz + z3] : p2;
									float val = hh00 * p1 + hh10 * (0.45f * (p2 - p0)) + hh01 * p2 + hh11 * (0.45f * (p3 - p1));
									float lo = Math.min(p1, p2) - 0.12f;
									float hi = Math.max(p1, p2) + 0.12f;
									interpCellY[idx] = Math.max(lo, Math.min(hi, val));
								} else {
									interpCellY[idx] = p1 + (p2 - p1) * interpT;
								}
							} else {
								float wB = wetB ? 1.0f : shoreApronWeight(data, h, cx, cz, sx, sz);
								float wA = wetA ? 1.0f : (prevIn ? shoreApronWeight(prev, prevH, px, pz, sx, sz) : wB);
								float w = prevIn ? (wA + (wB - wA) * interpT) : wB;
								if (w > 0.001f) {
									interpCellWet[idx] = true;
									interpCellWeight[idx] = w;
									float p2 = h[idx];
									float p1 = (prevIn && (wetA || !wetB)) ? prevH[px * sz + pz] : p2;
									interpCellY[idx] = p1 + (p2 - p1) * interpT;
								} else {
									interpCellWet[idx] = false;
									interpCellWeight[idx] = 0.0f;
								}
							}
						}
					}
				}
			}
		}

		int fineVerts = (sx + 1) * (sz + 1);
		if (scratchCornerY.length < fineVerts) {
			scratchCornerY = new float[fineVerts];
			scratchCornerCurv = new float[fineVerts];
			scratchCornerWet = new boolean[fineVerts];
			scratchCornerFullWet = new boolean[fineVerts];
			scratchCornerShore = new boolean[fineVerts];
			scratchCornerWakeFoam = new float[fineVerts];
		}
		float[] cornerY = scratchCornerY;
		float[] cornerCurv = scratchCornerCurv;
		boolean[] cornerWet = scratchCornerWet;
		boolean[] cornerFullWet = scratchCornerFullWet;
		boolean[] cornerShore = scratchCornerShore;
		java.util.Arrays.fill(cornerCurv, 0, fineVerts, 0.0f);
		java.util.Arrays.fill(cornerWet, 0, fineVerts, false);
		java.util.Arrays.fill(cornerShore, 0, fineVerts, false);

		int rowStride = sz + 1;
		for (int tx = 0; tx < tilesX; tx++) {
			int vxStart = tx * FINE_TILE_SIZE;
			int vxEnd = (tx == tilesX - 1) ? sx : (vxStart + FINE_TILE_SIZE - 1);
			for (int tz = 0; tz < tilesZ; tz++) {
				if (!fineTileHaloVis[tx * tilesZ + tz]) {
					continue;
				}
				int vzStart = tz * FINE_TILE_SIZE;
				int vzEnd = (tz == tilesZ - 1) ? sz : (vzStart + FINE_TILE_SIZE - 1);
				for (int vx = vxStart; vx <= vxEnd; vx++) {
					int cx0 = Math.max(0, vx - 1);
					int cx1 = Math.min(sx - 1, vx);
					int row0 = cx0 * sz;
					int row1 = cx1 * sz;
					int vRow = vx * rowStride;
					for (int vz = vzStart; vz <= vzEnd; vz++) {
						int vIdx = vRow + vz;
						int cz0 = Math.max(0, vz - 1);
						int cz1 = Math.min(sz - 1, vz);
						int i00 = row0 + cz0;
						int i01 = row0 + cz1;
						int i10 = row1 + cz0;
						int i11 = row1 + cz1;
						float w00 = interpCellWeight[i00];
						float w01 = interpCellWeight[i01];
						float w10 = interpCellWeight[i10];
						float w11 = interpCellWeight[i11];
						if (w00 >= 0.999f && w01 >= 0.999f && w10 >= 0.999f && w11 >= 0.999f) {
							cornerY[vIdx] = (interpCellY[i00] + interpCellY[i01] + interpCellY[i10] + interpCellY[i11]) * 0.25f + 0.005f;
							cornerWet[vIdx] = true;
							cornerFullWet[vIdx] = true;
							cornerShore[vIdx] = false;
							continue;
						}
						float sum = 0.0f;
						float weightSum = 0.0f;
						int fullWetCount = 0;
						if (interpCellWet[i00]) { sum += interpCellY[i00] * w00; weightSum += w00; if (w00 >= 0.999f) fullWetCount++; }
						if (interpCellWet[i01]) { sum += interpCellY[i01] * w01; weightSum += w01; if (w01 >= 0.999f) fullWetCount++; }
						if (interpCellWet[i10]) { sum += interpCellY[i10] * w10; weightSum += w10; if (w10 >= 0.999f) fullWetCount++; }
						if (interpCellWet[i11]) { sum += interpCellY[i11] * w11; weightSum += w11; if (w11 >= 0.999f) fullWetCount++; }
						if (weightSum > 0.001f) {
							cornerY[vIdx] = (sum / weightSum) + 0.005f;
							cornerWet[vIdx] = true;
							cornerFullWet[vIdx] = (fullWetCount == 4);
							cornerShore[vIdx] = (fullWetCount < 4);
						} else {
							cornerY[vIdx] = sea + 0.005f;
							cornerWet[vIdx] = false;
							cornerFullWet[vIdx] = false;
							cornerShore[vIdx] = false;
						}
					}
				}
			}
		}

		// Blend per-vessel LocalFluid bow waves and wake troughs into the fine surface before
		// Stokes smoothing/shaping so local hull displacement waves never form unsmoothed 1-vertex spikes.
		float[] cornerWakeFoam = scratchCornerWakeFoam;
		java.util.Arrays.fill(cornerWakeFoam, 0, fineVerts, 0.0f);
		for (PhysicsVesselEntity v : vessels) {
			float[] vhf = v.getHeightfield();
			int vsx = v.getHfSizeX();
			int vsz = v.getHfSizeZ();
			if (vhf == null || vhf.length < vsx * vsz || vsx <= 2 || vsz <= 2) {
				continue;
			}
			float speed = (float) Math.hypot(v.getLinVel().x, v.getLinVel().z);
			List<ModPayloads.VoxelEntry> emitters = v.getWakeEmitters();
			boolean hasActiveProp = false;
			float maxPropPower = 0.0f;
			for (int ei = 0; ei < emitters.size(); ei++) {
				int f = emitters.get(ei).flags();
				if ((f & (com.mcphy.block.PhysicsHelmBlock.FLAG_PROP | com.mcphy.block.PhysicsHelmBlock.FLAG_POWER_ACTIVE))
					== (com.mcphy.block.PhysicsHelmBlock.FLAG_PROP | com.mcphy.block.PhysicsHelmBlock.FLAG_POWER_ACTIVE)) {
					hasActiveProp = true;
					int pwr = (f >> 16) & 0xF;
					float pFrac = pwr > 0 ? (pwr / 15.0f) : 1.0f;
					if (pFrac > maxPropPower) {
						maxPropPower = pFrac;
					}
				}
			}
			float propWeight = hasActiveProp ? (0.35f + 0.50f * maxPropPower) : 0.0f;
			float motionWeight = Math.max(propWeight, smoothstep(1.15f, 2.2f, speed));
			float splashWeight = v.getClientSplashWeight(nowNanos);
			float blendWeight = Math.max(motionWeight, splashWeight);
			if (blendWeight <= 0.001f) {
				continue;
			}
			int vox = v.getHfOriginX();
			int voz = v.getHfOriginZ();
			int minVx = Math.max(0, vox - data.originX());
			int maxVx = Math.min(sx, vox + vsx - 1 - data.originX());
			int minVz = Math.max(0, voz - data.originZ());
			int maxVz = Math.min(sz, voz + vsz - 1 - data.originZ());
			if (minVx > maxVx || minVz > maxVz) {
				continue;
			}
			int hfLen = vsx * vsz;
			if (scratchVesselHf.length < hfLen) {
				scratchVesselHf = new float[hfLen];
			}
			float[] vesselHf = scratchVesselHf;
			for (int lx = 0; lx < vsx; lx++) {
				int wxPos = vox + lx;
				for (int lz = 0; lz < vsz; lz++) {
					vesselHf[lz * vsx + lx] = v.sampleInterpolatedHeightfield(wxPos, voz + lz, sea, nowNanos);
				}
			}
			float halfX = vsx * 0.5f;
			float halfZ = vsz * 0.5f;
			float invHalfX = 1.0f / Math.max(1.0f, halfX);
			float invHalfZ = 1.0f / Math.max(1.0f, halfZ);
			for (int vx = minVx; vx <= maxVx; vx++) {
				int lx = (data.originX() + vx) - vox;
				int edgeX = Math.min(lx, vsx - 1 - lx);
				if (edgeX <= 0) {
					continue;
				}
				float rx = (lx - halfX) * invHalfX;
				float rxSq = rx * rx;
				if (rxSq >= 1.0f) {
					continue;
				}
				int vRow = vx * (sz + 1);
				for (int vz = minVz; vz <= maxVz; vz++) {
					int vIdx = vRow + vz;
					if (!cornerWet[vIdx]) {
						continue;
					}
					int lz = (data.originZ() + vz) - voz;
					int edge = Math.min(edgeX, Math.min(lz, vsz - 1 - lz));
					if (edge <= 0) {
						continue;
					}
					float rz = (lz - halfZ) * invHalfZ;
					float rSq = rxSq + rz * rz;
					if (rSq >= 1.0f) {
						continue;
					}
					float fade = (rSq <= 0.3025f) ? 1.0f : (1.0f - smoothstep(0.55f, 1.0f, (float) Math.sqrt(rSq)));
					if (fade <= 0.001f) {
						continue;
					}
					float baseRegH = cornerY[vIdx];
					int hfIdx = lz * vsx + lx;
					float hC = vesselHf[hfIdx];
					float localH = (4.0f * hC + vesselHf[hfIdx - vsx] + vesselHf[hfIdx + vsx] + vesselHf[hfIdx - 1] + vesselHf[hfIdx + 1]) * (1.0f / 8.0f);
					float delta = localH - baseRegH;
					cornerY[vIdx] += Math.max(-0.85f, Math.min(0.85f, delta)) * fade * blendWeight;
				}
			}

			// Deposit direct 60 FPS stern wake & prop-depth churn using cached outer/prop wake emitters.
			if (!emitters.isEmpty()) {
				float velDirX = speed > 0.20f ? (float) (v.getLinVel().x / speed) : 0.0f;
				float velDirZ = speed > 0.20f ? (float) (v.getLinVel().z / speed) : 0.0f;
				float speedFrac = Math.min(1.0f, speed / 4.5f);
				Quaternionf vRot = v.getRotation();
				Vector3f vCom = v.getComLocal();
				Vector3f wp = new Vector3f();
				Vector3f fwdWorld = new Vector3f(0.0f, 0.0f, 1.0f).rotate(vRot);
				float vPosX = (float) v.getInterpolatedX(1.0f);
				float vPosY = (float) v.getInterpolatedY(1.0f);
				float vPosZ = (float) v.getInterpolatedZ(1.0f);
				Vector3f propExhaust = new Vector3f();
				for (ModPayloads.VoxelEntry ve : emitters) {
					int vFlags = ve.flags();
					boolean isActiveProp = (vFlags & (com.mcphy.block.PhysicsHelmBlock.FLAG_PROP | com.mcphy.block.PhysicsHelmBlock.FLAG_POWER_ACTIVE))
						== (com.mcphy.block.PhysicsHelmBlock.FLAG_PROP | com.mcphy.block.PhysicsHelmBlock.FLAG_POWER_ACTIVE);
					if (!isActiveProp && speed <= 0.65f) {
						continue;
					}
					wp.set(ve.lx() - vCom.x, ve.ly() - vCom.y, ve.lz() - vCom.z).rotate(vRot).add(vPosX, vPosY, vPosZ);
					float subDepth = sea - wp.y;
					if (subDepth < -0.45f || subDepth > 3.0f) {
						continue;
					}
					float depthAtten = 1.0f / (1.0f + Math.max(0.0f, subDepth) * 0.65f);
					float deposit;
					float trailDirX;
					float trailDirZ;
					float trailDist;
					if (isActiveProp) {
						int pwr = (vFlags >> 16) & 0xF;
						float pFrac = pwr > 0 ? (pwr / 15.0f) : 1.0f;
						deposit = Math.min(0.95f, (0.35f + 0.55f * pFrac) * depthAtten);
						int dirBits = (vFlags >> 10) & 0x7;
						switch (dirBits) {
							case 1 -> propExhaust.set(-1, 0, 0);
							case 2 -> propExhaust.set(0, 0, -1);
							case 3 -> propExhaust.set(1, 0, 0);
							case 4 -> propExhaust.set(0, 1, 0);
							case 5 -> propExhaust.set(0, -1, 0);
							default -> propExhaust.set(0, 0, 1);
						}
						if ((vFlags & com.mcphy.block.PhysicsHelmBlock.FLAG_EXHAUST_OPPOSITE) == 0) {
							propExhaust.negate();
						}
						propExhaust.rotate(vRot);
						float exLen = (float) Math.hypot(propExhaust.x, propExhaust.z);
						if (exLen < 0.15f) {
							continue;
						}
						trailDirX = propExhaust.x / exLen;
						trailDirZ = propExhaust.z / exLen;
						trailDist = 1.6f;
					} else {
						deposit = Math.min(0.75f, 0.22f + speedFrac * 0.52f) * depthAtten;
						trailDirX = -velDirX;
						trailDirZ = -velDirZ;
						trailDist = 0.8f;
					}
					if (deposit < 0.08f) {
						continue;
					}
					int tx = Math.round(wp.x + trailDirX * trailDist) - data.originX();
					int tz = Math.round(wp.z + trailDirZ * trailDist) - data.originZ();
					for (int ox = -1; ox <= 1; ox++) {
						for (int oz = -1; oz <= 1; oz++) {
							int gx = tx + ox;
							int gz = tz + oz;
							if (gx < 0 || gx > sx || gz < 0 || gz > sz) {
								continue;
							}
							int cIdx = gx * (sz + 1) + gz;
							if (!cornerWet[cIdx]) {
								continue;
							}
							float w = (ox == 0 && oz == 0) ? 1.0f : ((ox == 0 || oz == 0) ? 0.65f : 0.35f);
							float val = deposit * w;
							if (val > cornerWakeFoam[cIdx]) {
								cornerWakeFoam[cIdx] = Math.min(1.0f, val);
							}
						}
					}
				}
			}
		}

		cornerY = applyStokesAndPrecomputeFine(cornerY, cornerWet, cornerShore, sx, sz, sea, cornerCurv, fineTileVis, fineTileHaloVis, tilesX, tilesZ);
		long profT1 = profT0 != 0L ? System.nanoTime() : 0L;

		// Feather outer 16 blocks of Fine into Mid (fineTileVis border tiles only, zero overlap)
		if (hasCoarse) {
			int border = Math.min(16, Math.min(sx / 2, sz / 2));
			int wzBase = data.originZ();
			for (int tx = 0; tx < tilesX; tx++) {
				int vxStart = tx * FINE_TILE_SIZE;
				for (int tz = 0; tz < tilesZ; tz++) {
					if (!fineTileVis[tx * tilesZ + tz]) {
						continue;
					}
					int vxEnd = (tx == tilesX - 1) ? sx : (fineTileVis[(tx + 1) * tilesZ + tz] ? (vxStart + FINE_TILE_SIZE - 1) : (vxStart + FINE_TILE_SIZE));
					int vzStart = tz * FINE_TILE_SIZE;
					int vzEnd = (tz == tilesZ - 1) ? sz : (fineTileVis[tx * tilesZ + tz + 1] ? (vzStart + FINE_TILE_SIZE - 1) : (vzStart + FINE_TILE_SIZE));
					if (vxStart >= border && vxEnd <= sx - border && vzStart >= border && vzEnd <= sz - border) {
						continue;
					}
					for (int vx = vxStart; vx <= vxEnd; vx++) {
						int edgeX = Math.min(vx, sx - vx);
						int wx = data.originX() + vx;
						int vRow = vx * (sz + 1);
						for (int vz = vzStart; vz <= vzEnd; vz++) {
							int edgeDist = Math.min(edgeX, Math.min(vz, sz - vz));
							if (edgeDist >= border) {
								continue;
							}
							int vIdx = vRow + vz;
							if (!cornerWet[vIdx]) {
								continue;
							}
							float blend = smoothstep(0.0f, border, edgeDist);
							int wz = wzBase + vz;
							float midY = sampleCoarseCornerBilinear(wx, wz, cCornerY, data.coarseOriginX(), data.coarseOriginZ(), cs, cStep, cornerY[vIdx]);
							float midCurv = sampleCoarseCornerBilinear(wx, wz, cCornerCurv, data.coarseOriginX(), data.coarseOriginZ(), cs, cStep, cornerCurv[vIdx]);
							cornerY[vIdx] = midY + (cornerY[vIdx] - midY) * blend;
							cornerCurv[vIdx] = midCurv + (cornerCurv[vIdx] - midCurv) * blend;
							cornerWakeFoam[vIdx] *= blend;
						}
					}
				}
			}
		}

		// Feather active sim cells bordering unsimmed water (role == 0 with water) over 5 blocks
		// toward vanilla source height (block_y + 8/9) so awake/asleep seams disappear.
		// Cached per snapshot (20 Hz) with zero per-frame allocations.
		if (scratchSeamDist.length < fineCells) {
			scratchSeamDist = new int[fineCells];
			scratchSeamRestY = new float[fineCells];
		}
		int[] seamDist = scratchSeamDist;
		float[] seamRestY = scratchSeamRestY;
		int seaBlockY = (int) Math.floor(sea);
		float defaultRestY = seaBlockY + 8.0f / 9.0f;
		if (cachedSeamPayload != data) {
			cachedSeamPayload = data;
			int oxBase = data.originX();
			int ozBase = data.originZ();
			int claimedHash = Arrays.hashCode(data.claimedMask());
			if (oxBase != cachedSeamOriginX
				|| ozBase != cachedSeamOriginZ
				|| seaBlockY != cachedSeamSeaY
				|| claimedHash != cachedSeamClaimedHash) {
				cachedSeamOriginX = oxBase;
				cachedSeamOriginZ = ozBase;
				cachedSeamSeaY = seaBlockY;
				cachedSeamClaimedHash = claimedHash;
				cachedSeamHasAny = false;
				java.util.Arrays.fill(seamDist, 0, fineCells, 0);
				BlockPos.MutableBlockPos seamCursor = SEAM_CURSOR;
				int fCount = 0;
				for (int x = 0; x < sx; x++) {
					int row = x * sz;
					for (int z = 0; z < sz; z++) {
						int idx = row + z;
						if (!data.isClaimed(idx)) {
							continue;
						}
						boolean bordersUnsimmedWater =
							(x > 0 && !data.isClaimed((x - 1) * sz + z) && mc.level.getFluidState(seamCursor.set(oxBase + x - 1, seaBlockY, ozBase + z)).is(FluidTags.WATER))
							|| (x + 1 < sx && !data.isClaimed((x + 1) * sz + z) && mc.level.getFluidState(seamCursor.set(oxBase + x + 1, seaBlockY, ozBase + z)).is(FluidTags.WATER))
							|| (z > 0 && !data.isClaimed(row + z - 1) && mc.level.getFluidState(seamCursor.set(oxBase + x, seaBlockY, ozBase + z - 1)).is(FluidTags.WATER))
							|| (z + 1 < sz && !data.isClaimed(row + z + 1) && mc.level.getFluidState(seamCursor.set(oxBase + x, seaBlockY, ozBase + z + 1)).is(FluidTags.WATER));
						if (bordersUnsimmedWater) {
							seamDist[idx] = 1;
							seamRestY[idx] = defaultRestY;
							if (fCount == seamFrontierA.length) {
								seamFrontierA = Arrays.copyOf(seamFrontierA, seamFrontierA.length * 2);
							}
							seamFrontierA[fCount++] = idx;
							cachedSeamHasAny = true;
						}
					}
				}
				if (cachedSeamHasAny) {
					int[] curF = seamFrontierA;
					int[] nextF = seamFrontierB;
					for (int stepDist = 1; stepDist < 5 && fCount > 0; stepDist++) {
						int nextDist = stepDist + 1;
						int nextCount = 0;
						for (int fi = 0; fi < fCount; fi++) {
							int idx = curF[fi];
							int x = idx / sz;
							int z = idx - x * sz;
							float rest = seamRestY[idx];
							if (x > 0) {
								int n = idx - sz;
								if (seamDist[n] == 0 && data.isClaimed(n)) {
									seamDist[n] = nextDist; seamRestY[n] = rest;
									if (nextCount == nextF.length) nextF = Arrays.copyOf(nextF, nextF.length * 2);
									nextF[nextCount++] = n;
								}
							}
							if (x + 1 < sx) {
								int n = idx + sz;
								if (seamDist[n] == 0 && data.isClaimed(n)) {
									seamDist[n] = nextDist; seamRestY[n] = rest;
									if (nextCount == nextF.length) nextF = Arrays.copyOf(nextF, nextF.length * 2);
									nextF[nextCount++] = n;
								}
							}
							if (z > 0) {
								int n = idx - 1;
								if (seamDist[n] == 0 && data.isClaimed(n)) {
									seamDist[n] = nextDist; seamRestY[n] = rest;
									if (nextCount == nextF.length) nextF = Arrays.copyOf(nextF, nextF.length * 2);
									nextF[nextCount++] = n;
								}
							}
							if (z + 1 < sz) {
								int n = idx + 1;
								if (seamDist[n] == 0 && data.isClaimed(n)) {
									seamDist[n] = nextDist; seamRestY[n] = rest;
									if (nextCount == nextF.length) nextF = Arrays.copyOf(nextF, nextF.length * 2);
									nextF[nextCount++] = n;
								}
							}
						}
						int[] tmp = curF; curF = nextF; nextF = tmp;
						fCount = nextCount;
					}
					seamFrontierA = curF;
					seamFrontierB = nextF;
				}
			}
		}
		if (cachedSeamHasAny) {
			for (int tx = 0; tx < tilesX; tx++) {
				int vxStart = tx * FINE_TILE_SIZE;
				int vxEnd = (tx == tilesX - 1) ? sx : (vxStart + FINE_TILE_SIZE - 1);
				for (int tz = 0; tz < tilesZ; tz++) {
					if (!fineTileVis[tx * tilesZ + tz]) {
						continue;
					}
					int vzStart = tz * FINE_TILE_SIZE;
					int vzEnd = (tz == tilesZ - 1) ? sz : (vzStart + FINE_TILE_SIZE - 1);
					for (int vx = vxStart; vx <= vxEnd; vx++) {
						int cx0 = Math.max(0, vx - 1);
						int cx1 = Math.min(sx - 1, vx);
						int vRow = vx * (sz + 1);
						for (int vz = vzStart; vz <= vzEnd; vz++) {
							int vIdx = vRow + vz;
							if (!cornerWet[vIdx]) {
								continue;
							}
							int cz0 = Math.max(0, vz - 1);
							int cz1 = Math.min(sz - 1, vz);
							int minD = 99;
							float restY = defaultRestY;
							int c00 = cx0 * sz + cz0;
							int c01 = cx0 * sz + cz1;
							int c10 = cx1 * sz + cz0;
							int c11 = cx1 * sz + cz1;
							int d0 = seamDist[c00]; if (d0 > 0 && d0 < minD) { minD = d0; restY = seamRestY[c00]; }
							int d1 = seamDist[c01]; if (d1 > 0 && d1 < minD) { minD = d1; restY = seamRestY[c01]; }
							int d2 = seamDist[c10]; if (d2 > 0 && d2 < minD) { minD = d2; restY = seamRestY[c10]; }
							int d3 = seamDist[c11]; if (d3 > 0 && d3 < minD) { minD = d3; restY = seamRestY[c11]; }
							if (minD <= 5) {
								float feather = smoothstep(0.0f, 5.0f, minD - 0.5f);
								cornerY[vIdx] = restY + (cornerY[vIdx] - restY) * feather;
								cornerCurv[vIdx] *= feather;
								cornerWakeFoam[vIdx] *= feather;
							}
						}
					}
				}
			}
		}

		// Update persistent beach swash foam (~2.0s fade) & vessel wake trail (~2.4s fade),
		// using smooth temporal attack/decay + 5-tap spatial feathering so foam never ticks.
		int totalVerts = (sx + 1) * (sz + 1);
		if (swashFoam.length != totalVerts) {
			swashFoam = new float[totalVerts];
			swashFoamAlt = new float[totalVerts];
			swashOriginX = data.originX();
			swashOriginZ = data.originZ();
		} else if (swashOriginX != data.originX() || swashOriginZ != data.originZ()) {
			if (swashFoamAlt.length != totalVerts) {
				swashFoamAlt = new float[totalVerts];
			}
			shiftFoamBuffer(swashFoam, swashFoamAlt, data.originX() - swashOriginX, data.originZ() - swashOriginZ, sx, sz);
			float[] tmp = swashFoam;
			swashFoam = swashFoamAlt;
			swashFoamAlt = tmp;
			swashOriginX = data.originX();
			swashOriginZ = data.originZ();
		}
		if (wakeFoam.length != totalVerts) {
			wakeFoam = new float[totalVerts];
			wakeFoamAlt = new float[totalVerts];
			wakeOriginX = data.originX();
			wakeOriginZ = data.originZ();
		} else if (wakeOriginX != data.originX() || wakeOriginZ != data.originZ()) {
			if (wakeFoamAlt.length != totalVerts) {
				wakeFoamAlt = new float[totalVerts];
			}
			shiftFoamBuffer(wakeFoam, wakeFoamAlt, data.originX() - wakeOriginX, data.originZ() - wakeOriginZ, sx, sz);
			float[] tmp = wakeFoam;
			wakeFoam = wakeFoamAlt;
			wakeFoamAlt = tmp;
			wakeOriginX = data.originX();
			wakeOriginZ = data.originZ();
		}
		float swashDecay = frameDt * 0.50f;
		float wakeDecay = frameDt * 0.28f;
		float attackRate = Math.min(1.0f, frameDt * 8.0f);
		float wakeAttackRate = Math.min(1.0f, frameDt * 28.0f);
		boolean anyWakeFoam = false;
		for (int vIdx = 0; vIdx < totalVerts; vIdx++) {
			float sf = swashFoam[vIdx];
			boolean shoreActive = cornerShore[vIdx] && cornerY[vIdx] > sea + 0.03f;
			if (sf > 0.0f || shoreActive) {
				sf = Math.max(0.0f, sf - swashDecay);
				if (shoreActive) {
					float target = Math.min(1.0f, 0.42f + (cornerY[vIdx] - sea) * 1.35f);
					if (target > sf) {
						sf += (target - sf) * attackRate;
					}
				}
				swashFoam[vIdx] = sf;
			}

			float wf = wakeFoam[vIdx];
			float wakeTarget = cornerWakeFoam[vIdx];
			if (wf > 0.0f || wakeTarget > 0.0f) {
				wf = Math.max(0.0f, wf - wakeDecay);
				if (wakeTarget > wf) {
					wf = Math.min(1.0f, wf + (wakeTarget - wf) * wakeAttackRate);
				}
				wakeFoam[vIdx] = wf;
				if (wf > 0.002f) {
					anyWakeFoam = true;
				}
			}
		}
		if (anyWakeFoam) {
			for (int tx = 0; tx < tilesX; tx++) {
				int vxStart = Math.max(1, tx * FINE_TILE_SIZE);
				for (int tz = 0; tz < tilesZ; tz++) {
					if (!fineTileVis[tx * tilesZ + tz]) {
						continue;
					}
					int vxEnd = (tx == tilesX - 1) ? (sx - 1) : (fineTileVis[(tx + 1) * tilesZ + tz] ? (tx * FINE_TILE_SIZE + FINE_TILE_SIZE - 1) : Math.min(sx - 1, tx * FINE_TILE_SIZE + FINE_TILE_SIZE));
					int vzStart = Math.max(1, tz * FINE_TILE_SIZE);
					int vzEnd = (tz == tilesZ - 1) ? (sz - 1) : (fineTileVis[tx * tilesZ + tz + 1] ? (tz * FINE_TILE_SIZE + FINE_TILE_SIZE - 1) : Math.min(sz - 1, tz * FINE_TILE_SIZE + FINE_TILE_SIZE));
					for (int vx = vxStart; vx <= vxEnd; vx++) {
						int r0 = (vx - 1) * (sz + 1);
						int r1 = vx * (sz + 1);
						int r2 = (vx + 1) * (sz + 1);
						for (int vz = vzStart; vz <= vzEnd; vz++) {
							int vIdx = r1 + vz;
							if (wakeFoam[vIdx] <= 0.002f
								&& wakeFoam[r0 + vz] <= 0.002f
								&& wakeFoam[r2 + vz] <= 0.002f
								&& wakeFoam[r1 + (vz - 1)] <= 0.002f
								&& wakeFoam[r1 + (vz + 1)] <= 0.002f) {
								cornerWakeFoam[vIdx] = 0.0f;
								continue;
							}
							cornerWakeFoam[vIdx] = (wakeFoam[vIdx] * 2.0f
								+ wakeFoam[r0 + vz]
								+ wakeFoam[r2 + vz]
								+ wakeFoam[r1 + (vz - 1)]
								+ wakeFoam[r1 + (vz + 1)]) * (1.0f / 6.0f);
						}
					}
				}
			}
		}

		// Coarse 8x8 tile frustum/backface culling (reusing fineTileVis computed before fInterp)
		long profT2 = profT0 != 0L ? System.nanoTime() : 0L;
		boolean renderUnderside = camY < sea + 0.65f;
		float[] vesselPosX = new float[vesselCount];
		float[] vesselPosZ = new float[vesselCount];
		float[] vesselNearRSq = new float[vesselCount];
		for (int vi = 0; vi < vesselCount; vi++) {
			vesselPosX[vi] = (float) activeVessels[vi].getInterpolatedX(1.0f);
			vesselPosZ[vi] = (float) activeVessels[vi].getInterpolatedZ(1.0f);
			float r = (float) Math.sqrt(vesselRadiusSq[vi]) + 6.5f;
			vesselNearRSq[vi] = r * r;
		}
		for (int tx = 0; tx < tilesX; tx++) {
			int xStart = tx * FINE_TILE_SIZE;
			int txEnd = Math.min(sx, xStart + FINE_TILE_SIZE);
			float tileCx = data.originX() + (xStart + txEnd) * 0.5f;
			for (int tz = 0; tz < tilesZ; tz++) {
				if (!fineTileVis[tx * tilesZ + tz]) {
					continue;
				}
				int zStart = tz * FINE_TILE_SIZE;
				int tzEnd = Math.min(sz, zStart + FINE_TILE_SIZE);
				boolean tileNearVessel = false;
				if (vesselCount > 0) {
					float tileCz = data.originZ() + (zStart + tzEnd) * 0.5f;
					for (int vi = 0; vi < vesselCount; vi++) {
						float dx = tileCx - vesselPosX[vi];
						float dz = tileCz - vesselPosZ[vi];
						if (dx * dx + dz * dz <= vesselNearRSq[vi]) {
							tileNearVessel = true;
							break;
						}
					}
				}
				for (int x = xStart; x < txEnd; x++) {
					int wx = data.originX() + x;
					float cxSample = (x + 0.5f) / step;
					int cRow0 = Math.max(0, Math.min(csx - 2, (int) cxSample));
					int lx = Math.min(csx - 1, (x + step / 2) / step) * csz;
					int xRow = x * sz;
					int vRow0 = x * (sz + 1);
					int vRow1 = (x + 1) * (sz + 1);
					for (int z = zStart; z < tzEnd; z++) {
						int idx = xRow + z;
						if (!interpCellWet[idx]) {
							continue;
						}
						int wz = data.originZ() + z;
						int i00 = vRow0 + z;
						int i01 = i00 + 1;
						int i10 = vRow1 + z;
						int i11 = i10 + 1;

						int overlap = tileNearVessel ? classifyDryVesselOverlap(
							wx, wz,
							cornerY[i00], cornerY[i01], cornerY[i11], cornerY[i10],
							activeVessels, vesselRadiusSq, vesselCount, probe, invRot
						) : 0;
						if (overlap == 2) {
							continue;
						}

						float czSample = (z + 0.5f) / step;
						int cCol0 = Math.max(0, Math.min(csz - 2, (int) czSample));
						int waterRgb = cachedCoarseUniformColor[cRow0 * (csz - 1) + cCol0]
							? coarseColor[cRow0 * csz + cCol0]
							: sampleBilerpColor(coarseColor, csx, csz, cxSample, czSample);
						int baseR = (waterRgb >> 16) & 0xFF;
						int baseG = (waterRgb >> 8) & 0xFF;
						int baseB = waterRgb & 0xFF;
						int light = coarseLight[lx + Math.min(csz - 1, (z + step / 2) / step)];

						if (overlap == 1) {
							emitClippedStraddlingQuad(
								vc, mat, pose, wx, wz,
								cornerY[i00], cornerY[i01], cornerY[i11], cornerY[i10],
								u0, u1, v0, v1, baseR, baseG, baseB, light,
								cornerY, x, z, sx, sz, sea, renderUnderside,
								activeVessels, vesselRadiusSq, vesselCount, probe, invRot
							);
							continue;
						}

						float f00 = Math.min(1.0f, cornerWakeFoam[i00] + swashFoam[i00]);
						float f01 = Math.min(1.0f, cornerWakeFoam[i01] + swashFoam[i01]);
						float f11 = Math.min(1.0f, cornerWakeFoam[i11] + swashFoam[i11]);
						float f10 = Math.min(1.0f, cornerWakeFoam[i10] + swashFoam[i10]);

						emitWaveVertexPrecomp(vc, mat, pose, wx, cornerY[i00], wz, u0, v0, baseR, baseG, baseB, 255, light, i00, f00, true);
						emitWaveVertexPrecomp(vc, mat, pose, wx, cornerY[i01], wz + 1.0f, u0, v1, baseR, baseG, baseB, 255, light, i01, f01, true);
						emitWaveVertexPrecomp(vc, mat, pose, wx + 1.0f, cornerY[i11], wz + 1.0f, u1, v1, baseR, baseG, baseB, 255, light, i11, f11, true);
						emitWaveVertexPrecomp(vc, mat, pose, wx + 1.0f, cornerY[i10], wz, u1, v0, baseR, baseG, baseB, 255, light, i10, f10, true);

						// Render underside face when camera is near or below the wave surface
						if (renderUnderside) {
							emitWaveVertexPrecomp(vc, mat, pose, wx, cornerY[i00], wz, u0, v0, baseR, baseG, baseB, 255, light, i00, 0.0f, false);
							emitWaveVertexPrecomp(vc, mat, pose, wx + 1.0f, cornerY[i10], wz, u1, v0, baseR, baseG, baseB, 255, light, i10, 0.0f, false);
							emitWaveVertexPrecomp(vc, mat, pose, wx + 1.0f, cornerY[i11], wz + 1.0f, u1, v1, baseR, baseG, baseB, 255, light, i11, 0.0f, false);
							emitWaveVertexPrecomp(vc, mat, pose, wx, cornerY[i01], wz + 1.0f, u0, v1, baseR, baseG, baseB, 255, light, i01, 0.0f, false);
						}
					}
				}
			}
		}

		// 2. Tier-1 Mid 4x4 skirt (exact chunk-aligned ring outside Fine 96x96 -> 256x256)
		long profT3 = profT0 != 0L ? System.nanoTime() : 0L;
		int fineMinX = data.originX();
		int fineMaxX = data.originX() + sx;
		int fineMinZ = data.originZ();
		int fineMaxZ = data.originZ() + sz;
		int centerColor = coarseColor[(csx / 2) * csz + (csz / 2)];
		int centerLight = coarseLight[(csx / 2) * csz + (csz / 2)];
		int cr = (centerColor >> 16) & 0xFF;
		int cg = (centerColor >> 8) & 0xFF;
		int cb = centerColor & 0xFF;

		if (hasCoarse) {
			precomputeVertexAttributes(cCornerY, cCornerCurv, null, cs, cs, data.coarseOriginX(), data.coarseOriginZ(), cStep, sea);
			for (int x = 0; x < cs; x++) {
				int wx = data.coarseOriginX() + x * cStep;
				for (int z = 0; z < cs; z++) {
					int idx = x * cs + z;
					if (!data.isCoarseWet(idx)) {
						continue;
					}
					int wz = data.coarseOriginZ() + z * cStep;
					// Exact non-overlapping boundary: both fineMin/Max and wx are multiples of 4
					if (wx >= fineMinX && wx < fineMaxX && wz >= fineMinZ && wz < fineMaxZ) {
						continue;
					}
					float cRelX = wx + cStep * 0.5f - camX;
					float cRelZ = wz + cStep * 0.5f - camZ;
					float cFwd = cRelX * lookX + cRelZ * lookZ;
					if (cFwd < -(12.0f + heightMargin)
						|| (cFwd > 16.0f && Math.abs(cRelX * rightX + cRelZ * rightZ) > cFwd * 1.35f + 16.0f + heightMargin)) {
						continue;
					}
					int i00 = x * (cs + 1) + z;
					int i01 = x * (cs + 1) + (z + 1);
					int i11 = (x + 1) * (cs + 1) + (z + 1);
					int i10 = (x + 1) * (cs + 1) + z;

					int midRgb = sampleBilerpColor(coarseColor, csx, csz, (wx + cStep * 0.5f - data.originX()) / step, (wz + cStep * 0.5f - data.originZ()) / step);
					int mr = (midRgb >> 16) & 0xFF;
					int mg = (midRgb >> 8) & 0xFF;
					int mb = midRgb & 0xFF;
					int lx = Math.max(0, Math.min(csx - 1, Math.round((wx + cStep * 0.5f - data.originX()) / step)));
					int lz = Math.max(0, Math.min(csz - 1, Math.round((wz + cStep * 0.5f - data.originZ()) / step)));
					int midLight = coarseLight[lx * csz + lz];
					float cDistSq = cRelX * cRelX + cRelZ * cRelZ;
					int subStep = Math.max(1, Math.min(cStep, cDistSq > 88.0f * 88.0f ? 4 : (cDistSq > 56.0f * 56.0f ? 2 : 1)));
					emitTiledCoarseQuad(vc, mat, pose, wx, wz, cStep, subStep, cCornerY[i00], cCornerY[i01], cCornerY[i11], cCornerY[i10], i00, i01, i11, i10, u0, u1, v0, v1, mr, mg, mb, midLight);
				}
			}
		}

		// 3. Tier-0 Macro 16x16 horizon ring (strictly outside Mid 256x256, culled to visual render distance)
		if (hasMacro) {
			int mColorGrid = 16;
			int mColorStep = Math.max(1, (ms * mStep) / mColorGrid);
			if (cachedMacroColor.length != (mColorGrid + 1) * (mColorGrid + 1)
				|| cachedMacroColorOriginX != data.macroOriginX()
				|| cachedMacroColorOriginZ != data.macroOriginZ()
				|| (nowNanos - lastMacroColorSampleNanos) > 500_000_000L) {
				if (cachedMacroColor.length != (mColorGrid + 1) * (mColorGrid + 1)) {
					cachedMacroColor = new int[(mColorGrid + 1) * (mColorGrid + 1)];
				}
				BlockPos.MutableBlockPos mCursor = new BlockPos.MutableBlockPos();
				for (int mx = 0; mx <= mColorGrid; mx++) {
					int mwx = data.macroOriginX() + mx * mColorStep;
					for (int mz = 0; mz <= mColorGrid; mz++) {
						int mwz = data.macroOriginZ() + mz * mColorStep;
						mCursor.set(mwx, sampleY, mwz);
						cachedMacroColor[mx * (mColorGrid + 1) + mz] = BiomeColors.getAverageWaterColor(mc.level, mCursor);
					}
				}
				cachedMacroColorOriginX = data.macroOriginX();
				cachedMacroColorOriginZ = data.macroOriginZ();
				lastMacroColorSampleNanos = nowNanos;
			}

			int midMinX = data.coarseOriginX();
			int midMaxX = data.coarseOriginX() + cs * cStep;
			int midMinZ = data.coarseOriginZ();
			int midMaxZ = data.coarseOriginZ() + cs * cStep;
			float maxDist = (mc.options.renderDistance().get() + 1.5f) * 16.0f;
			float maxDistSq = maxDist * maxDist;

			precomputeVertexAttributes(mCornerY, mCornerCurv, null, ms, ms, data.macroOriginX(), data.macroOriginZ(), mStep, sea);
			for (int x = 0; x < ms; x++) {
				int wx = data.macroOriginX() + x * mStep;
				for (int z = 0; z < ms; z++) {
					int idx = x * ms + z;
					if (!data.isMacroWet(idx)) {
						continue;
					}
					int wz = data.macroOriginZ() + z * mStep;
					if (wx >= midMinX && wx < midMaxX && wz >= midMinZ && wz < midMaxZ) {
						continue;
					}
					float dx = (wx + 8.0f) - camX;
					float dz = (wz + 8.0f) - camZ;
					float mDistSq = dx * dx + dz * dz;
					float mFwd = dx * lookX + dz * lookZ;
					if (mDistSq > maxDistSq
						|| mFwd < -(24.0f + heightMargin)
						|| (mFwd > 24.0f && Math.abs(dx * rightX + dz * rightZ) > mFwd * 1.35f + 24.0f + heightMargin)) {
						continue;
					}
					int i00 = x * (ms + 1) + z;
					int i01 = x * (ms + 1) + (z + 1);
					int i11 = (x + 1) * (ms + 1) + (z + 1);
					int i10 = (x + 1) * (ms + 1) + z;
					if (mFade[i00] <= 0.001f && mFade[i01] <= 0.001f && mFade[i11] <= 0.001f && mFade[i10] <= 0.001f) {
						continue;
					}

					int macroRgb = sampleBilerpColor(
						cachedMacroColor, mColorGrid + 1, mColorGrid + 1,
						(float) (wx + 8 - data.macroOriginX()) / mColorStep,
						(float) (wz + 8 - data.macroOriginZ()) / mColorStep
					);
					int mr = (macroRgb >> 16) & 0xFF;
					int mg = (macroRgb >> 8) & 0xFF;
					int mb = macroRgb & 0xFF;

					int subStep = Math.max(1, Math.min(mStep, mDistSq > 160.0f * 160.0f ? mStep : 8));
					emitTiledCoarseQuad(vc, mat, pose, wx, wz, mStep, subStep, mCornerY[i00], mCornerY[i01], mCornerY[i11], mCornerY[i10], i00, i01, i11, i10, u0, u1, v0, v1, mr, mg, mb, centerLight);
				}
			}
		}
		if (profT0 != 0L) {
			long profT4 = System.nanoTime();
			PerfProfiler.recordWave(
				profT4 - profT0,
				profT1 - profT0,
				profT2 - profT1,
				profT3 - profT2,
				profT4 - profT3
			);
		}
	}

	/**
	 * Smooth Catmull-Rom cubic interpolation across snapshot boundaries: preserves non-zero
	 * wave-crest velocity through peaks and troughs (avoiding zero-slope flattening stalls),
	 * with a gentle bound against sharp wake overshoot.
	 */
	private static float monotoneHermite(float p0, float p1, float p2, float p3, float t) {
		float m1 = 0.45f * (p2 - p0);
		float m2 = 0.45f * (p3 - p1);
		float t2 = t * t;
		float t3 = t2 * t;
		float h00 = 2.0f * t3 - 3.0f * t2 + 1.0f;
		float h10 = t3 - 2.0f * t2 + t;
		float h01 = -2.0f * t3 + 3.0f * t2;
		float h11 = t3 - t2;
		float val = h00 * p1 + h10 * m1 + h01 * p2 + h11 * m2;
		float lo = Math.min(Math.min(p0, p1), Math.min(p2, p3)) - 0.12f;
		float hi = Math.max(Math.max(p0, p1), Math.max(p2, p3)) + 0.12f;
		return Math.max(lo, Math.min(hi, val));
	}

	private static float hashNoise(int x, int z) {
		int h = x * 374761393 + z * 668265263;
		h = (h ^ (h >>> 13)) * 1274126177;
		h ^= h >>> 16;
		return (h & 0xFFFF) / 65535.0f;
	}

	/** Smooth value noise in [0,1] used to break distant whitecaps into patches. */
	private static float worldPatchNoise(float x, float z) {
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

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.max(0.0f, Math.min(1.0f, (x - edge0) / (edge1 - edge0)));
		return t * t * (3.0f - 2.0f * t);
	}

	/**
	 * Applies gentle, C1-continuous Stokes crest sharpening and trough broadening uniformly
	 * across any LOD tier without single-vertex Laplacian jitter, plus smoothed curvature for whitecaps.
	 */
	private static float[] applyStokesWaveShaping(
		float[] rawY,
		boolean[] wet,
		int sx,
		int sz,
		float cellStep,
		float sea,
		float[] outCurv
	) {
		int len = (sx + 1) * (sz + 1);
		if (stokesSmoothY.length < len) {
			stokesSmoothY = new float[len];
			stokesRawCurv = new float[len];
		}
		float[] smoothY = stokesSmoothY;
		System.arraycopy(rawY, 0, smoothY, 0, len);
		int stride = sz + 1;
		for (int vx = 1; vx < sx; vx++) {
			for (int vz = 1; vz < sz; vz++) {
				int vIdx = vx * stride + vz;
				if (wet != null && !wet[vIdx]) {
					continue;
				}
				// 9-tap isotropic Gaussian-like filter eliminates diagonal diamond faceting
				smoothY[vIdx] = (rawY[vIdx] * 4.0f
					+ (rawY[(vx - 1) * stride + vz] + rawY[(vx + 1) * stride + vz]
						+ rawY[vx * stride + (vz - 1)] + rawY[vx * stride + (vz + 1)]) * 2.0f
					+ rawY[(vx - 1) * stride + (vz - 1)] + rawY[(vx - 1) * stride + (vz + 1)]
					+ rawY[(vx + 1) * stride + (vz - 1)] + rawY[(vx + 1) * stride + (vz + 1)]) / 16.0f;
			}
		}

		float[] shapedY = rawY;
		System.arraycopy(smoothY, 0, shapedY, 0, len);
		float[] rawCurv = stokesRawCurv;
		java.util.Arrays.fill(rawCurv, 0, len, 0.0f);
		float invSqrtStep = 1.0f / (float) Math.sqrt(cellStep);
		for (int vx = 1; vx < sx; vx++) {
			for (int vz = 1; vz < sz; vz++) {
				int vIdx = vx * (sz + 1) + vz;
				if (wet != null && !wet[vIdx]) {
					continue;
				}
				float hc = smoothY[vIdx];
				float hx0 = smoothY[(vx - 1) * (sz + 1) + vz];
				float hx1 = smoothY[(vx + 1) * (sz + 1) + vz];
				float hz0 = smoothY[vx * (sz + 1) + (vz - 1)];
				float hz1 = smoothY[vx * (sz + 1) + (vz + 1)];
				rawCurv[vIdx] = Math.max(0.0f, 4.0f * hc - hx0 - hx1 - hz0 - hz1) * invSqrtStep;
			}
		}

		// Blur curvature first so both whitecaps and occasional collision peaks stay smooth
		// (skip the blur on Macro: a 16-block grid is already heavily low-passed)
		boolean lightBlur = cellStep >= 8.0f;
		for (int vx = 1; vx < sx; vx++) {
			for (int vz = 1; vz < sz; vz++) {
				int vIdx = vx * (sz + 1) + vz;
				if (lightBlur) {
					outCurv[vIdx] = rawCurv[vIdx];
				} else {
					outCurv[vIdx] = (rawCurv[vIdx] * 2.0f
					+ rawCurv[(vx - 1) * (sz + 1) + vz]
					+ rawCurv[(vx + 1) * (sz + 1) + vz]
					+ rawCurv[vx * (sz + 1) + (vz - 1)]
					+ rawCurv[vx * (sz + 1) + (vz + 1)]) / 6.0f;
				}

				if (wet != null && !wet[vIdx]) {
					continue;
				}
				float d = smoothY[vIdx] - sea;
				if (d > 0.25f) {
					float peakGate = smoothstep(0.25f, 1.15f, d) * smoothstep(0.14f, 0.42f, outCurv[vIdx]);
					shapedY[vIdx] = sea + d + 0.045f * peakGate * Math.min(1.0f, d);
				} else {
					shapedY[vIdx] = smoothY[vIdx];
				}
			}
		}
		return shapedY;
	}

	/**
	 * Fused Fine-tier pass: 9-tap isotropic smoothing + curvature + Stokes crest lift +
	 * vertex normals/shading/whitecaps in 3 tight passes (eliminates extra L1-cache traversals).
	 */
	private static float[] applyStokesAndPrecomputeFine(
		float[] rawY,
		boolean[] wet,
		boolean[] shore,
		int sx,
		int sz,
		float sea,
		float[] outCurv,
		boolean[] tileVis,
		boolean[] tileHaloVis,
		int tilesX,
		int tilesZ
	) {
		int stride = sz + 1;
		int len = (sx + 1) * stride;
		if (stokesSmoothY.length < len) {
			stokesSmoothY = new float[len];
			stokesRawCurv = new float[len];
		}
		if (vtxNx.length < len) {
			vtxNx = new float[len];
			vtxNy = new float[len];
			vtxNz = new float[len];
			vtxShade = new float[len];
			vtxWhitecap = new float[len];
			vtxShoreInstant = new float[len];
		}

		float[] smoothY = stokesSmoothY;
		System.arraycopy(rawY, 0, smoothY, 0, len);
		float[] rawCurv = stokesRawCurv;
		java.util.Arrays.fill(rawCurv, 0, len, 0.0f);

		// Pass 1: 9-tap isotropic smoothing (fineTileHaloVis, zero tile overlap)
		for (int tx = 0; tx < tilesX; tx++) {
			int vxStart = Math.max(1, tx * FINE_TILE_SIZE);
			int vxEnd = (tx == tilesX - 1) ? (sx - 1) : (tx * FINE_TILE_SIZE + FINE_TILE_SIZE - 1);
			for (int tz = 0; tz < tilesZ; tz++) {
				if (!tileHaloVis[tx * tilesZ + tz]) {
					continue;
				}
				int vzStart = Math.max(1, tz * FINE_TILE_SIZE);
				int vzEnd = (tz == tilesZ - 1) ? (sz - 1) : (tz * FINE_TILE_SIZE + FINE_TILE_SIZE - 1);
				for (int vx = vxStart; vx <= vxEnd; vx++) {
					int r0 = (vx - 1) * stride;
					int r1 = vx * stride;
					int r2 = (vx + 1) * stride;
					for (int vz = vzStart; vz <= vzEnd; vz++) {
						int vIdx = r1 + vz;
						if (!wet[vIdx]) {
							continue;
						}
						smoothY[vIdx] = (rawY[vIdx] * 4.0f
							+ (rawY[r0 + vz] + rawY[r2 + vz] + rawY[r1 + vz - 1] + rawY[r1 + vz + 1]) * 2.0f
							+ rawY[r0 + vz - 1] + rawY[r0 + vz + 1] + rawY[r2 + vz - 1] + rawY[r2 + vz + 1]) * 0.0625f;
					}
				}
			}
		}

		// Pass 2: raw curvature on smoothed surface (fineTileHaloVis, zero tile overlap)
		for (int tx = 0; tx < tilesX; tx++) {
			int vxStart = Math.max(1, tx * FINE_TILE_SIZE);
			int vxEnd = (tx == tilesX - 1) ? (sx - 1) : (tx * FINE_TILE_SIZE + FINE_TILE_SIZE - 1);
			for (int tz = 0; tz < tilesZ; tz++) {
				if (!tileHaloVis[tx * tilesZ + tz]) {
					continue;
				}
				int vzStart = Math.max(1, tz * FINE_TILE_SIZE);
				int vzEnd = (tz == tilesZ - 1) ? (sz - 1) : (tz * FINE_TILE_SIZE + FINE_TILE_SIZE - 1);
				for (int vx = vxStart; vx <= vxEnd; vx++) {
					int r0 = (vx - 1) * stride;
					int r1 = vx * stride;
					int r2 = (vx + 1) * stride;
					for (int vz = vzStart; vz <= vzEnd; vz++) {
						int vIdx = r1 + vz;
						if (!wet[vIdx]) {
							continue;
						}
						float hc = smoothY[vIdx];
						rawCurv[vIdx] = Math.max(0.0f, 4.0f * hc - smoothY[r0 + vz] - smoothY[r2 + vz] - smoothY[r1 + vz - 1] - smoothY[r1 + vz + 1]);
					}
				}
			}
		}

		// Pass 3: fused curvature blur + Stokes lift + vertex normals + shading + whitecaps/shore foam (strict fineTileVis + wet only, zero tile overlap)
		float windSpeed = frameWindSpeed;
		float whitecapScale = Math.max(0.0f, Math.min(1.55f, (windSpeed - 3.2f) / 8.0f));
		for (int tx = 0; tx < tilesX; tx++) {
			int vxStart = tx * FINE_TILE_SIZE;
			for (int tz = 0; tz < tilesZ; tz++) {
				if (!tileVis[tx * tilesZ + tz]) {
					continue;
				}
				int vxEnd = (tx == tilesX - 1) ? sx : (tileVis[(tx + 1) * tilesZ + tz] ? (vxStart + FINE_TILE_SIZE - 1) : (vxStart + FINE_TILE_SIZE));
				int vzStart = tz * FINE_TILE_SIZE;
				int vzEnd = (tz == tilesZ - 1) ? sz : (tileVis[tx * tilesZ + tz + 1] ? (vzStart + FINE_TILE_SIZE - 1) : (vzStart + FINE_TILE_SIZE));
				for (int vx = vxStart; vx <= vxEnd; vx++) {
					int vx0 = Math.max(0, vx - 1);
					int vx1 = Math.min(sx, vx + 1);
					float invSpanX = vx1 == vx0 ? 1.0f : (1.0f / (vx1 - vx0));
					int r0 = vx0 * stride;
					int r1 = vx * stride;
					int r2 = vx1 * stride;
					boolean innerX = vx > 0 && vx < sx;
					for (int vz = vzStart; vz <= vzEnd; vz++) {
						int vIdx = r1 + vz;
						if (!wet[vIdx]) {
							continue;
						}
						float wy;
						float curv = 0.0f;
						if (innerX && vz > 0 && vz < sz) {
							curv = (rawCurv[vIdx] * 2.0f + rawCurv[r0 + vz] + rawCurv[r2 + vz] + rawCurv[r1 + vz - 1] + rawCurv[r1 + vz + 1]) * (1.0f / 6.0f);
							outCurv[vIdx] = curv;
							float d = smoothY[vIdx] - sea;
							if (d > 0.25f) {
								float peakGate = smoothstep(0.25f, 1.15f, d) * smoothstep(0.14f, 0.42f, curv);
								wy = sea + d + 0.045f * peakGate * Math.min(1.0f, d);
							} else {
								wy = smoothY[vIdx];
							}
							rawY[vIdx] = wy;
						} else {
							wy = smoothY[vIdx];
							rawY[vIdx] = wy;
						}

						int vz0 = Math.max(0, vz - 1);
						int vz1 = Math.min(sz, vz + 1);
						float invSpanZ = vz1 == vz0 ? 1.0f : (1.0f / (vz1 - vz0));
						float dhdx = (smoothY[r2 + vz] - smoothY[r0 + vz]) * invSpanX;
						float dhdz = (smoothY[r1 + vz1] - smoothY[r1 + vz0]) * invSpanZ;
						float slopeSq = dhdx * dhdx + dhdz * dhdz;
						float slope = (shore[vIdx] || slopeSq > 0.1296f) ? (float) Math.sqrt(slopeSq) : 0.0f;
						float invLen = 1.0f / (float) Math.sqrt(slopeSq + 1.0f);
						float nx = -dhdx * invLen;
						float ny = invLen;
						float nz = -dhdz * invLen;
						vtxNx[vIdx] = nx;
						vtxNy[vIdx] = ny;
						vtxNz[vIdx] = nz;
						float ndotl = Math.max(0.0f, Math.min(1.0f, nx * 0.45f + ny * 0.85f + nz * 0.25f));
						vtxShade[vIdx] = 0.88f + 0.16f * ndotl;

						float collisionPeak = smoothstep(0.12f, 0.24f, curv) * Math.max(0.0f, curv - 0.12f) * 1.45f
							+ smoothstep(0.36f, 0.52f, slope) * Math.max(0.0f, slope - 0.36f) * 0.45f;
						vtxWhitecap[vIdx] = Math.min(0.62f, collisionPeak * whitecapScale);
						if (shore[vIdx]) {
							float shoreEnergy = Math.min(1.0f, slope * 2.5f + Math.max(0.0f, wy - sea) * 1.4f + 0.15f);
							vtxShoreInstant[vIdx] = 0.40f * shoreEnergy;
						} else {
							vtxShoreInstant[vIdx] = 0.0f;
						}
					}
				}
			}
		}
		return rawY;
	}

	private static float sampleCoarseCornerBilinear(
		float wx,
		float wz,
		float[] cCornerY,
		int coarseOriginX,
		int coarseOriginZ,
		int cs,
		int cStep,
		float fallback
	) {
		float fx = (wx - coarseOriginX) / cStep;
		float fz = (wz - coarseOriginZ) / cStep;
		if (fx < 0.0f || fz < 0.0f || fx >= cs || fz >= cs) {
			return fallback;
		}
		int x0 = Math.max(0, Math.min(cs - 1, (int) Math.floor(fx)));
		int z0 = Math.max(0, Math.min(cs - 1, (int) Math.floor(fz)));
		float tx = fx - x0;
		float tz = fz - z0;
		int stride = cs + 1;
		float y00 = cCornerY[x0 * stride + z0];
		float y10 = cCornerY[(x0 + 1) * stride + z0];
		float y01 = cCornerY[x0 * stride + (z0 + 1)];
		float y11 = cCornerY[(x0 + 1) * stride + (z0 + 1)];
		float yx0 = y00 + (y10 - y00) * tx;
		float yx1 = y01 + (y11 - y01) * tx;
		return yx0 + (yx1 - yx0) * tz;
	}

	private static float radialFade(int vx, int vz, float halfX, float halfZ) {
		float rx = (vx - halfX) / halfX;
		float rz = (vz - halfZ) / halfZ;
		float r = (float) Math.sqrt(rx * rx + rz * rz);
		if (r <= 0.65f) {
			return 1.0f;
		}
		if (r >= 0.96f) {
			return 0.0f;
		}
		float t = (r - 0.65f) / (0.96f - 0.65f);
		return 1.0f - (t * t * (3.0f - 2.0f * t));
	}

	private static int sampleBilerpColor(int[] coarseColor, int csx, int csz, float fx, float fz) {
		float cx = Math.max(0.0f, Math.min(csx - 1.001f, fx));
		float cz = Math.max(0.0f, Math.min(csz - 1.001f, fz));
		int x0 = (int) cx;
		int z0 = (int) cz;
		int x1 = Math.min(csx - 1, x0 + 1);
		int z1 = Math.min(csz - 1, z0 + 1);
		float tx = cx - x0;
		float tz = cz - z0;
		int c00 = coarseColor[x0 * csz + z0];
		int c01 = coarseColor[x0 * csz + z1];
		int c10 = coarseColor[x1 * csz + z0];
		int c11 = coarseColor[x1 * csz + z1];
		int r = Math.round(bilerp((c00 >> 16) & 0xFF, (c10 >> 16) & 0xFF, (c01 >> 16) & 0xFF, (c11 >> 16) & 0xFF, tx, tz));
		int g = Math.round(bilerp((c00 >> 8) & 0xFF, (c10 >> 8) & 0xFF, (c01 >> 8) & 0xFF, (c11 >> 8) & 0xFF, tx, tz));
		int b = Math.round(bilerp(c00 & 0xFF, c10 & 0xFF, c01 & 0xFF, c11 & 0xFF, tx, tz));
		return (r << 16) | (g << 8) | b;
	}

	private static void emitWaveVertex(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float wx,
		float wy,
		float wz,
		float u,
		float v,
		int baseR,
		int baseG,
		int baseB,
		int alpha,
		int light,
		float[] cornerY,
		int vx,
		int vz,
		int sx,
		int sz,
		float cellStep,
		float sea,
		boolean shoreEdge
	) {
		emitWaveVertex(vc, mat, pose, wx, wy, wz, u, v, baseR, baseG, baseB, alpha, light, cornerY, vx, vz, sx, sz, cellStep, sea, shoreEdge, 0.0f, 0.0f);
	}

	private static void emitWaveVertex(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float wx,
		float wy,
		float wz,
		float u,
		float v,
		int baseR,
		int baseG,
		int baseB,
		int alpha,
		int light,
		float[] cornerY,
		int vx,
		int vz,
		int sx,
		int sz,
		float cellStep,
		float sea,
		boolean shoreEdge,
		float curv,
		float extraFoam
	) {
		int vx0 = Math.max(0, vx - 1);
		int vx1 = Math.min(sx, vx + 1);
		int vz0 = Math.max(0, vz - 1);
		int vz1 = Math.min(sz, vz + 1);
		float dhdx = (cornerY[vx1 * (sz + 1) + vz] - cornerY[vx0 * (sz + 1) + vz]) / (Math.max(1, vx1 - vx0) * cellStep);
		float dhdz = (cornerY[vx * (sz + 1) + vz1] - cornerY[vx * (sz + 1) + vz0]) / (Math.max(1, vz1 - vz0) * cellStep);
		float slopeSq = dhdx * dhdx + dhdz * dhdz;
		float slope = (float) Math.sqrt(slopeSq);
		float invLen = 1.0f / (float) Math.sqrt(slopeSq + 1.0f);
		float nx = -dhdx * invLen;
		float ny = invLen;
		float nz = -dhdz * invLen;

		// Directional slope shading makes rolling wave faces & troughs read as 3D
		float ndotl = Math.max(0.0f, Math.min(1.0f, nx * 0.45f + ny * 0.85f + nz * 0.25f));
		float shade = 0.88f + 0.16f * ndotl;
		int sr = Math.min(255, (int) (baseR * shade));
		int sg = Math.min(255, (int) (baseG * shade));
		int sb = Math.min(255, (int) (baseB * shade));

		// Curvature-gated deep-ocean collision whitecaps (extended across Fine/Mid/Macro LODs)
		float windSpeed = frameWindSpeed;
		float whitecapScale = Math.max(0.0f, Math.min(1.55f, (windSpeed - 3.2f) / 8.0f));
		float lodSlope = cellStep > 1.5f ? slope * (1.0f + 0.55f * (float) Math.sqrt(cellStep)) : slope;
		float collisionPeak = smoothstep(0.12f, 0.24f, curv) * Math.max(0.0f, curv - 0.12f) * 1.45f
			+ smoothstep(0.36f, 0.52f, lodSlope) * Math.max(0.0f, lodSlope - 0.36f) * 0.45f;
		float whitecap = Math.min(0.62f, collisionPeak * whitecapScale);
		if (cellStep > 1.5f) {
			// Sub-grid chop proxy: Mid/Macro grids cannot resolve 4-24 block chop, so blend a
			// wind-energy x crest-elevation whitecap broken into drifting world-space patches.
			float windEnergy = smoothstep(4.5f, 12.0f, windSpeed);
			float crestMask = smoothstep(0.20f, 0.80f, wy - sea);
			float t = frameTimeSec;
			float patch = worldPatchNoise(wx * 0.07f + t * 0.05f, wz * 0.07f - t * 0.03f);
			float proxy = windEnergy * crestMask * smoothstep(0.42f, 0.78f, patch) * 0.55f;
			whitecap = Math.max(whitecap, proxy);
		}
		float shoreEnergy = Math.min(1.0f, slope * 2.5f + Math.max(0.0f, wy - sea) * 1.4f + (shoreEdge ? 0.15f : 0.0f));
		float shoreInstant = shoreEdge ? (0.40f * shoreEnergy) : 0.0f;
		float foam = Math.min(0.88f, whitecap + Math.max(shoreInstant, extraFoam * 0.88f));
		int r = (int) (sr + (225 - sr) * foam);
		int g = (int) (sg + (236 - sg) * foam);
		int b = (int) (sb + (248 - sb) * foam);

		vc.addVertex(mat, wx, wy, wz)
			.setColor(r, g, b, alpha)
			.setUv(u, v)
			.setOverlay(OverlayTexture.NO_OVERLAY)
			.setLight(light)
			.setNormal(pose, nx, ny, nz);
	}

	private static void precomputeVertexAttributes(
		float[] cornerY,
		float[] cornerCurv,
		boolean[] cornerShore,
		int sx,
		int sz,
		int originX,
		int originZ,
		float cellStep,
		float sea
	) {
		int verts = (sx + 1) * (sz + 1);
		if (vtxNx.length < verts) {
			vtxNx = new float[verts];
			vtxNy = new float[verts];
			vtxNz = new float[verts];
			vtxShade = new float[verts];
			vtxWhitecap = new float[verts];
			vtxShoreInstant = new float[verts];
		}
		float windSpeed = frameWindSpeed;
		float whitecapScale = Math.max(0.0f, Math.min(1.55f, (windSpeed - 3.2f) / 8.0f));
		boolean isCoarseOrMacro = cellStep > 1.5f;
		float lodSlopeScale = isCoarseOrMacro ? (1.0f + 0.55f * (float) Math.sqrt(cellStep)) : 1.0f;
		float slopeThreshSq = 0.1296f / (lodSlopeScale * lodSlopeScale);
		float windEnergy = isCoarseOrMacro ? smoothstep(4.5f, 12.0f, windSpeed) : 0.0f;
		float t = frameTimeSec;
		int rowStride = sz + 1;

		for (int vx = 0; vx <= sx; vx++) {
			int vx0 = Math.max(0, vx - 1);
			int vx1 = Math.min(sx, vx + 1);
			float invSpanX = 1.0f / (Math.max(1, vx1 - vx0) * cellStep);
			float wx = originX + vx * cellStep;
			for (int vz = 0; vz <= sz; vz++) {
				int vz0 = Math.max(0, vz - 1);
				int vz1 = Math.min(sz, vz + 1);
				float invSpanZ = 1.0f / (Math.max(1, vz1 - vz0) * cellStep);
				int vIdx = vx * rowStride + vz;
				float wy = cornerY[vIdx];

				float dhdx = (cornerY[vx1 * rowStride + vz] - cornerY[vx0 * rowStride + vz]) * invSpanX;
				float dhdz = (cornerY[vx * rowStride + vz1] - cornerY[vx * rowStride + vz0]) * invSpanZ;
				float slopeSq = dhdx * dhdx + dhdz * dhdz;
				boolean needSlope = (cornerShore != null && cornerShore[vIdx]) || slopeSq > slopeThreshSq;
				float slope = needSlope ? (float) Math.sqrt(slopeSq) : 0.0f;
				float invLen = 1.0f / (float) Math.sqrt(slopeSq + 1.0f);
				float nx = -dhdx * invLen;
				float ny = invLen;
				float nz = -dhdz * invLen;
				vtxNx[vIdx] = nx;
				vtxNy[vIdx] = ny;
				vtxNz[vIdx] = nz;

				float ndotl = Math.max(0.0f, Math.min(1.0f, nx * 0.45f + ny * 0.85f + nz * 0.25f));
				vtxShade[vIdx] = 0.88f + 0.16f * ndotl;

				float curv = cornerCurv[vIdx];
				float lodSlope = isCoarseOrMacro ? slope * lodSlopeScale : slope;
				float collisionPeak = smoothstep(0.12f, 0.24f, curv) * Math.max(0.0f, curv - 0.12f) * 1.45f
					+ smoothstep(0.36f, 0.52f, lodSlope) * Math.max(0.0f, lodSlope - 0.36f) * 0.45f;
				float whitecap = Math.min(0.62f, collisionPeak * whitecapScale);
				if (isCoarseOrMacro) {
					float wz = originZ + vz * cellStep;
					float crestMask = smoothstep(0.20f, 0.80f, wy - sea);
					float patch = worldPatchNoise(wx * 0.07f + t * 0.05f, wz * 0.07f - t * 0.03f);
					float proxy = windEnergy * crestMask * smoothstep(0.42f, 0.78f, patch) * 0.55f;
					whitecap = Math.max(whitecap, proxy);
				}
				vtxWhitecap[vIdx] = whitecap;
				if (cornerShore != null && cornerShore[vIdx]) {
					float shoreEnergy = Math.min(1.0f, slope * 2.5f + Math.max(0.0f, wy - sea) * 1.4f + 0.15f);
					vtxShoreInstant[vIdx] = 0.40f * shoreEnergy;
				} else {
					vtxShoreInstant[vIdx] = 0.0f;
				}
			}
		}

		// 9-tap smoothY already smooths diamond facets, so skip the redundant 5th vtxTmp normal-easing pass
	}

	private static void shiftFoamBuffer(float[] src, float[] dst, int shiftX, int shiftZ, int sx, int sz) {
		Arrays.fill(dst, 0.0f);
		int stride = sz + 1;
		int vxStart = Math.max(0, -shiftX);
		int vxEnd = Math.min(sx, sx - shiftX);
		int vzStart = Math.max(0, -shiftZ);
		int vzEnd = Math.min(sz, sz - shiftZ);
		int count = vzEnd - vzStart + 1;
		if (vxStart > vxEnd || count <= 0) {
			return;
		}
		for (int vx = vxStart; vx <= vxEnd; vx++) {
			System.arraycopy(src, (vx + shiftX) * stride + vzStart + shiftZ, dst, vx * stride + vzStart, count);
		}
	}

	private static void emitWaveVertexPrecomp(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float wx,
		float wy,
		float wz,
		float u,
		float v,
		int baseR,
		int baseG,
		int baseB,
		int alpha,
		int light,
		int vIdx,
		float extraFoam,
		boolean includeShore
	) {
		float shade = vtxShade[vIdx];
		int r = Math.min(255, (int) (baseR * shade));
		int g = Math.min(255, (int) (baseG * shade));
		int b = Math.min(255, (int) (baseB * shade));
		float shoreFoam = includeShore ? vtxShoreInstant[vIdx] : 0.0f;
		float wc = vtxWhitecap[vIdx];
		if (wc > 0.0f || shoreFoam > 0.0f || extraFoam > 0.0f) {
			float foam = Math.min(0.88f, wc + Math.max(shoreFoam, extraFoam * 0.88f));
			r = (int) (r + (225 - r) * foam);
			g = (int) (g + (236 - g) * foam);
			b = (int) (b + (248 - b) * foam);
		}

		vc.addVertex(mat, wx, wy, wz)
			.setColor(r, g, b, alpha)
			.setUv(u, v)
			.setOverlay(OverlayTexture.NO_OVERLAY)
			.setLight(light)
			.setNormal(pose, vtxNx[vIdx], vtxNy[vIdx], vtxNz[vIdx]);
	}

	private static void emitTiledCoarseQuad(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		int wx,
		int wz,
		int step,
		int subStep,
		float y00,
		float y01,
		float y11,
		float y10,
		int i00,
		int i01,
		int i11,
		int i10,
		float u0,
		float u1,
		float v0,
		float v1,
		int baseR,
		int baseG,
		int baseB,
		int light
	) {
		float invStep = 1.0f / step;
		float sh00 = vtxShade[i00], sh01 = vtxShade[i01], sh11 = vtxShade[i11], sh10 = vtxShade[i10];
		float f00 = Math.min(0.88f, vtxWhitecap[i00]), f01 = Math.min(0.88f, vtxWhitecap[i01]);
		float f11 = Math.min(0.88f, vtxWhitecap[i11]), f10 = Math.min(0.88f, vtxWhitecap[i10]);
		float nx00 = vtxNx[i00], nx01 = vtxNx[i01], nx11 = vtxNx[i11], nx10 = vtxNx[i10];
		float ny00 = vtxNy[i00], ny01 = vtxNy[i01], ny11 = vtxNy[i11], ny10 = vtxNy[i10];
		float nz00 = vtxNz[i00], nz01 = vtxNz[i01], nz11 = vtxNz[i11], nz10 = vtxNz[i10];

		for (int dx = 0; dx < step; dx += subStep) {
			float tx0 = dx * invStep;
			float tx1 = (dx + subStep) * invStep;
			float bx0 = wx + dx;
			float bx1 = bx0 + subStep;
			// Hoist X-interpolation for rows dx (A) and dx+1 (B)
			float yA0 = y00 + (y10 - y00) * tx0, yA1 = y01 + (y11 - y01) * tx0;
			float yB0 = y00 + (y10 - y00) * tx1, yB1 = y01 + (y11 - y01) * tx1;
			float shA0 = sh00 + (sh10 - sh00) * tx0, shA1 = sh01 + (sh11 - sh01) * tx0;
			float shB0 = sh00 + (sh10 - sh00) * tx1, shB1 = sh01 + (sh11 - sh01) * tx1;
			float fA0 = f00 + (f10 - f00) * tx0, fA1 = f01 + (f11 - f01) * tx0;
			float fB0 = f00 + (f10 - f00) * tx1, fB1 = f01 + (f11 - f01) * tx1;
			float nxA0 = nx00 + (nx10 - nx00) * tx0, nxA1 = nx01 + (nx11 - nx01) * tx0;
			float nxB0 = nx00 + (nx10 - nx00) * tx1, nxB1 = nx01 + (nx11 - nx01) * tx1;
			float nyA0 = ny00 + (ny10 - ny00) * tx0, nyA1 = ny01 + (ny11 - ny01) * tx0;
			float nyB0 = ny00 + (ny10 - ny00) * tx1, nyB1 = ny01 + (ny11 - ny01) * tx1;
			float nzA0 = nz00 + (nz10 - nz00) * tx0, nzA1 = nz01 + (nz11 - nz01) * tx0;
			float nzB0 = nz00 + (nz10 - nz00) * tx1, nzB1 = nz01 + (nz11 - nz01) * tx1;

			for (int dz = 0; dz < step; dz += subStep) {
				float tz0 = dz * invStep;
				float tz1 = (dz + subStep) * invStep;
				float bz0 = wz + dz;
				float bz1 = bz0 + subStep;
				emitRowCoarseVtx(vc, mat, pose, bx0, bz0, u0, v0, baseR, baseG, baseB, light,
					yA0 + (yA1 - yA0) * tz0, shA0 + (shA1 - shA0) * tz0, fA0 + (fA1 - fA0) * tz0,
					nxA0 + (nxA1 - nxA0) * tz0, nyA0 + (nyA1 - nyA0) * tz0, nzA0 + (nzA1 - nzA0) * tz0);
				emitRowCoarseVtx(vc, mat, pose, bx0, bz1, u0, v1, baseR, baseG, baseB, light,
					yA0 + (yA1 - yA0) * tz1, shA0 + (shA1 - shA0) * tz1, fA0 + (fA1 - fA0) * tz1,
					nxA0 + (nxA1 - nxA0) * tz1, nyA0 + (nyA1 - nyA0) * tz1, nzA0 + (nzA1 - nzA0) * tz1);
				emitRowCoarseVtx(vc, mat, pose, bx1, bz1, u1, v1, baseR, baseG, baseB, light,
					yB0 + (yB1 - yB0) * tz1, shB0 + (shB1 - shB0) * tz1, fB0 + (fB1 - fB0) * tz1,
					nxB0 + (nxB1 - nxB0) * tz1, nyB0 + (nyB1 - nyB0) * tz1, nzB0 + (nzB1 - nzB0) * tz1);
				emitRowCoarseVtx(vc, mat, pose, bx1, bz0, u1, v0, baseR, baseG, baseB, light,
					yB0 + (yB1 - yB0) * tz0, shB0 + (shB1 - shB0) * tz0, fB0 + (fB1 - fB0) * tz0,
					nxB0 + (nxB1 - nxB0) * tz0, nyB0 + (nyB1 - nyB0) * tz0, nzB0 + (nzB1 - nzB0) * tz0);
			}
		}
	}

	private static void emitRowCoarseVtx(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float wx,
		float wz,
		float u,
		float v,
		int baseR,
		int baseG,
		int baseB,
		int light,
		float wy,
		float shade,
		float foam,
		float nx,
		float ny,
		float nz
	) {
		int sr = Math.min(255, (int) (baseR * shade));
		int sg = Math.min(255, (int) (baseG * shade));
		int sb = Math.min(255, (int) (baseB * shade));
		int r = (int) (sr + (225 - sr) * foam);
		int g = (int) (sg + (236 - sg) * foam);
		int b = (int) (sb + (248 - sb) * foam);
		vc.addVertex(mat, wx, wy, wz)
			.setColor(r, g, b, 255)
			.setUv(u, v)
			.setOverlay(OverlayTexture.NO_OVERLAY)
			.setLight(light)
			.setNormal(pose, nx, ny, nz);
	}

	private static boolean isPointInDryPocket(
		float wx,
		float wy,
		float wz,
		PhysicsVesselEntity[] vessels,
		float[] radiusSq,
		int vesselCount,
		Vector3f probe,
		Quaternionf invRot
	) {
		for (int i = 0; i < vesselCount; i++) {
			PhysicsVesselEntity v = vessels[i];
			float vx = (float) v.getInterpolatedX(1.0f);
			float vy = (float) v.getInterpolatedY(1.0f);
			float vz = (float) v.getInterpolatedZ(1.0f);
			float dx = wx - vx;
			float dy = wy - vy;
			float dz = wz - vz;
			if (dx * dx + dz * dz > radiusSq[i] || Math.abs(dy) > 26.0f) {
				continue;
			}
			var dryCols = v.getDryPockets().dryColumns();
			if (dryCols.isEmpty()) {
				continue;
			}
			invRot.set(v.getRotation()).invert();
			probe.set(dx, dy, dz)
				.rotate(invRot)
				.add(v.getComLocal().x + 0.5f, v.getComLocal().y + 0.5f, v.getComLocal().z + 0.5f);
			for (HullPocketHelper.DryColumn col : dryCols) {
				// Clip dry pocket plus inner 0.40m of surrounding hull walls and 0.35m into overhead deck
				if (Math.abs(probe.x - (col.lx() + 0.5f)) <= 0.90f
					&& Math.abs(probe.z - (col.lz() + 0.5f)) <= 0.90f
					&& probe.y >= col.minDryY() - 0.15f && probe.y <= col.maxDryY() + 1.35f) {
					return true;
				}
			}
		}
		return false;
	}

	private static void emitClippedStraddlingQuad(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		int wx,
		int wz,
		float y00,
		float y01,
		float y11,
		float y10,
		float u0,
		float u1,
		float v0,
		float v1,
		int baseR,
		int baseG,
		int baseB,
		int light,
		float[] cornerY,
		int x,
		int z,
		int sx,
		int sz,
		float sea,
		boolean underside,
		PhysicsVesselEntity[] vessels,
		float[] radiusSq,
		int vesselCount,
		Vector3f probe,
		Quaternionf invRot
	) {
		final int sub = 4;
		final float step = 1.0f / sub;
		for (int sxIdx = 0; sxIdx < sub; sxIdx++) {
			float tx0 = sxIdx * step;
			float tx1 = (sxIdx + 1) * step;
			for (int szIdx = 0; szIdx < sub; szIdx++) {
				float tz0 = szIdx * step;
				float tz1 = (szIdx + 1) * step;

				float sy00 = bilerp(y00, y10, y01, y11, tx0, tz0);
				float sy01 = bilerp(y00, y10, y01, y11, tx0, tz1);
				float sy11 = bilerp(y00, y10, y01, y11, tx1, tz1);
				float sy10 = bilerp(y00, y10, y01, y11, tx1, tz0);

				boolean in00 = isPointInDryPocket(wx + tx0, sy00, wz + tz0, vessels, radiusSq, vesselCount, probe, invRot);
				boolean in01 = isPointInDryPocket(wx + tx0, sy01, wz + tz1, vessels, radiusSq, vesselCount, probe, invRot);
				boolean in11 = isPointInDryPocket(wx + tx1, sy11, wz + tz1, vessels, radiusSq, vesselCount, probe, invRot);
				boolean in10 = isPointInDryPocket(wx + tx1, sy10, wz + tz0, vessels, radiusSq, vesselCount, probe, invRot);

				if (in00 && in01 && in11 && in10) {
					continue;
				}

				float su0 = u0 + (u1 - u0) * tx0;
				float su1 = u0 + (u1 - u0) * tx1;
				float sv0 = v0 + (v1 - v0) * tz0;
				float sv1 = v0 + (v1 - v0) * tz1;

				if (!in00 && !in01 && !in11 && !in10) {
					float cx = wx + (tx0 + tx1) * 0.5f;
					float cz = wz + (tz0 + tz1) * 0.5f;
					float cy = (sy00 + sy01 + sy11 + sy10) * 0.25f;
					if (isPointInDryPocket(cx, cy, cz, vessels, radiusSq, vesselCount, probe, invRot)) {
						continue;
					}
					emitWaveVertex(vc, mat, pose, wx + tx0, sy00, wz + tz0, su0, sv0, baseR, baseG, baseB, 255, light, cornerY, x, z, sx, sz, 1.0f, sea, false);
					emitWaveVertex(vc, mat, pose, wx + tx0, sy01, wz + tz1, su0, sv1, baseR, baseG, baseB, 255, light, cornerY, x, z + 1, sx, sz, 1.0f, sea, false);
					emitWaveVertex(vc, mat, pose, wx + tx1, sy11, wz + tz1, su1, sv1, baseR, baseG, baseB, 255, light, cornerY, x + 1, z + 1, sx, sz, 1.0f, sea, false);
					emitWaveVertex(vc, mat, pose, wx + tx1, sy10, wz + tz0, su1, sv0, baseR, baseG, baseB, 255, light, cornerY, x + 1, z, sx, sz, 1.0f, sea, false);
					if (underside) {
						emitWaveVertex(vc, mat, pose, wx + tx0, sy00, wz + tz0, su0, sv0, baseR, baseG, baseB, 255, light, cornerY, x, z, sx, sz, 1.0f, sea, false);
						emitWaveVertex(vc, mat, pose, wx + tx1, sy10, wz + tz0, su1, sv0, baseR, baseG, baseB, 255, light, cornerY, x + 1, z, sx, sz, 1.0f, sea, false);
						emitWaveVertex(vc, mat, pose, wx + tx1, sy11, wz + tz1, su1, sv1, baseR, baseG, baseB, 255, light, cornerY, x + 1, z + 1, sx, sz, 1.0f, sea, false);
						emitWaveVertex(vc, mat, pose, wx + tx0, sy01, wz + tz1, su0, sv1, baseR, baseG, baseB, 255, light, cornerY, x, z + 1, sx, sz, 1.0f, sea, false);
					}
					continue;
				}

				// Mixed corners: dice the 0.25m sub-quad into 2 triangles along the separating diagonal
				// and emit only triangles with all 3 vertices outside the hull's dry pocket.
				boolean useDiag01_10 = (in00 != in11) && (in01 == in10);
				if (useDiag01_10) {
					if (!in00 && !in01 && !in10) {
						emitClippedTri(vc, mat, pose,
							wx + tx0, sy00, wz + tz0, su0, sv0, x, z,
							wx + tx0, sy01, wz + tz1, su0, sv1, x, z + 1,
							wx + tx1, sy10, wz + tz0, su1, sv0, x + 1, z,
							baseR, baseG, baseB, light, cornerY, sx, sz, sea, underside);
					}
					if (!in01 && !in11 && !in10) {
						emitClippedTri(vc, mat, pose,
							wx + tx0, sy01, wz + tz1, su0, sv1, x, z + 1,
							wx + tx1, sy11, wz + tz1, su1, sv1, x + 1, z + 1,
							wx + tx1, sy10, wz + tz0, su1, sv0, x + 1, z,
							baseR, baseG, baseB, light, cornerY, sx, sz, sea, underside);
					}
				} else {
					if (!in00 && !in01 && !in11) {
						emitClippedTri(vc, mat, pose,
							wx + tx0, sy00, wz + tz0, su0, sv0, x, z,
							wx + tx0, sy01, wz + tz1, su0, sv1, x, z + 1,
							wx + tx1, sy11, wz + tz1, su1, sv1, x + 1, z + 1,
							baseR, baseG, baseB, light, cornerY, sx, sz, sea, underside);
					}
					if (!in00 && !in11 && !in10) {
						emitClippedTri(vc, mat, pose,
							wx + tx0, sy00, wz + tz0, su0, sv0, x, z,
							wx + tx1, sy11, wz + tz1, su1, sv1, x + 1, z + 1,
							wx + tx1, sy10, wz + tz0, su1, sv0, x + 1, z,
							baseR, baseG, baseB, light, cornerY, sx, sz, sea, underside);
					}
				}
			}
		}
	}

	private static void emitClippedTri(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float x0, float y0, float z0, float u0, float v0, int gx0, int gz0,
		float x1, float y1, float z1, float u1, float v1, int gx1, int gz1,
		float x2, float y2, float z2, float u2, float v2, int gx2, int gz2,
		int baseR, int baseG, int baseB, int light,
		float[] cornerY, int sx, int sz, float sea, boolean underside
	) {
		emitWaveVertex(vc, mat, pose, x0, y0, z0, u0, v0, baseR, baseG, baseB, 255, light, cornerY, gx0, gz0, sx, sz, 1.0f, sea, false);
		emitWaveVertex(vc, mat, pose, x1, y1, z1, u1, v1, baseR, baseG, baseB, 255, light, cornerY, gx1, gz1, sx, sz, 1.0f, sea, false);
		emitWaveVertex(vc, mat, pose, x2, y2, z2, u2, v2, baseR, baseG, baseB, 255, light, cornerY, gx2, gz2, sx, sz, 1.0f, sea, false);
		emitWaveVertex(vc, mat, pose, x2, y2, z2, u2, v2, baseR, baseG, baseB, 255, light, cornerY, gx2, gz2, sx, sz, 1.0f, sea, false);
		if (underside) {
			emitWaveVertex(vc, mat, pose, x0, y0, z0, u0, v0, baseR, baseG, baseB, 255, light, cornerY, gx0, gz0, sx, sz, 1.0f, sea, false);
			emitWaveVertex(vc, mat, pose, x2, y2, z2, u2, v2, baseR, baseG, baseB, 255, light, cornerY, gx2, gz2, sx, sz, 1.0f, sea, false);
			emitWaveVertex(vc, mat, pose, x1, y1, z1, u1, v1, baseR, baseG, baseB, 255, light, cornerY, gx1, gz1, sx, sz, 1.0f, sea, false);
			emitWaveVertex(vc, mat, pose, x1, y1, z1, u1, v1, baseR, baseG, baseB, 255, light, cornerY, gx1, gz1, sx, sz, 1.0f, sea, false);
		}
	}

	private static float bilerp(float v00, float v10, float v01, float v11, float tx, float tz) {
		float a = v00 + (v10 - v00) * tx;
		float b = v01 + (v11 - v01) * tx;
		return a + (b - a) * tz;
	}

	private static int classifyDryVesselOverlap(
		int wx,
		int wz,
		float y00,
		float y01,
		float y11,
		float y10,
		PhysicsVesselEntity[] vessels,
		float[] radiusSq,
		int vesselCount,
		Vector3f probe,
		Quaternionf invRot
	) {
		int result = 0;
		for (int i = 0; i < vesselCount; i++) {
			PhysicsVesselEntity v = vessels[i];
			float vx = (float) v.getInterpolatedX(1.0f);
			float vy = (float) v.getInterpolatedY(1.0f);
			float vz = (float) v.getInterpolatedZ(1.0f);
			float dx = (wx + 0.5f) - vx;
			float dz = (wz + 0.5f) - vz;
			if (dx * dx + dz * dz > radiusSq[i]) {
				continue;
			}
			var dryCols = v.getDryPockets().dryColumns();
			if (dryCols.isEmpty()) {
				continue;
			}
			invRot.set(v.getRotation()).invert();
			float comX = v.getComLocal().x + 0.5f;
			float comY = v.getComLocal().y + 0.5f;
			float comZ = v.getComLocal().z + 0.5f;

			int cornersDry = 0;
			boolean anyInside = false;
			for (int sx = 0; sx <= 2; sx++) {
				float tx = sx * 0.5f;
				for (int sz = 0; sz <= 2; sz++) {
					float tz = sz * 0.5f;
					float wy = bilerp(y00, y10, y01, y11, tx, tz);
					probe.set((wx + tx) - vx, wy - vy, (wz + tz) - vz)
						.rotate(invRot)
						.add(comX, comY, comZ);
					boolean isDry = false;
					for (HullPocketHelper.DryColumn col : dryCols) {
						if (Math.abs(probe.x - (col.lx() + 0.5f)) <= 0.90f
							&& Math.abs(probe.z - (col.lz() + 0.5f)) <= 0.90f
							&& probe.y >= col.minDryY() - 0.15f && probe.y <= col.maxDryY() + 1.35f) {
							isDry = true;
							break;
						}
					}
					if (isDry) {
						anyInside = true;
						if ((sx == 0 || sx == 2) && (sz == 0 || sz == 2)) {
							cornersDry++;
						}
					}
				}
			}
			if (cornersDry == 4 && anyInside) {
				return 2;
			}
			if (anyInside) {
				result = 1;
			}
		}
		return result;
	}
}
