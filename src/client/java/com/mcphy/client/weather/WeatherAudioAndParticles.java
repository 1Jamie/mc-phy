package com.mcphy.client.weather;

import com.mcphy.client.render.RegionalWaveRenderer;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.DeckCollisionHandler;
import com.mcphy.physics.HullPocketHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Spawns storm-type-specific particles (squall curtains, cyclone spray/streaks, aloft scud)
 * and plays layered local storm, wind, thunder, and hull-creak audio driven by WeatherClientState.
 */
public final class WeatherAudioAndParticles {
	private static int rainSoundCooldown = 0;
	private static int windSoundCooldown = 0;
	private static int thunderCooldownTicks = 120;
	private static int hullCreakCooldown = 0;
	private static float cachedMuffleVol = 1.0f;
	private static float cachedMufflePitch = 1.0f;
	private static boolean cachedSealedCabin = false;
	private static final List<ShipRainSplat> ACTIVE_SPLATS = new ArrayList<>();

	public static float getCachedMuffleVol() {
		return cachedMuffleVol;
	}

	public static float getCachedMufflePitch() {
		return cachedMufflePitch;
	}

	public static boolean isCachedSealedCabin() {
		return cachedSealedCabin;
	}
	private static final List<FallingDrop> FALLING_DROPS = new ArrayList<>();

	private static final class FallingDrop {
		final Particle particle;
		final Vector3f prevPos = new Vector3f();

		FallingDrop(Particle particle, double x, double y, double z) {
			this.particle = particle;
			this.prevPos.set((float) x, (float) y, (float) z);
		}
	}

	private static final class ShipRainSplat {
		final Particle particle;
		final long bodyId;
		final Vector3f localOffset;
		float bounceY;
		float bounceVy;

		ShipRainSplat(Particle particle, long bodyId, Vector3f localOffset, float bounceVy) {
			this.particle = particle;
			this.bodyId = bodyId;
			this.localOffset = localOffset;
			this.bounceY = 0.04f;
			this.bounceVy = bounceVy;
		}
	}

	private WeatherAudioAndParticles() {
	}

	public static void tick(Minecraft mc) {
		if (mc.level == null || mc.player == null || mc.isPaused() || !WeatherClientState.hasData()) {
			return;
		}
		RandomSource rng = mc.level.getRandom();
		float wx = WeatherClientState.getWindX();
		float wy = WeatherClientState.getWindY();
		float wz = WeatherClientState.getWindZ();
		float windSpeed = WeatherClientState.getWindSpeedHoriz();
		float rain = WeatherClientState.getNormalizedRain();
		float thunder = WeatherClientState.getNormalizedThunder();

		float pxPlayer = (float) mc.player.getX();
		float pzPlayer = (float) mc.player.getZ();
		int domKind = WeatherClientState.getDominantCellKind(pxPlayer, pzPlayer);
		float maxIntensity = WeatherClientState.getMaxNearbyIntensity(pxPlayer, pzPlayer);
		float localTemp = WeatherClientState.getLocalTemp();
		boolean isSnowTemp = localTemp < 0.15f;
		WeatherClientState.updateAridFactor(mc.level, mc.player.blockPosition());
		float aridFactor = WeatherClientState.getAridFactor();
		boolean isDustWind = !isSnowTemp && aridFactor > 0.10f && localTemp > 1.20f && windSpeed > 7.5f && rain < 0.35f;

		// 1. Dust-wind particles scaled smoothly across arid coastlines
		if (isDustWind && rng.nextFloat() < 0.50f * aridFactor) {
			double px = mc.player.getX() + (rng.nextDouble() - 0.5) * 26.0 - wx * 0.6;
			double py = mc.player.getY() + 0.3 + (rng.nextDouble() - 0.3) * 4.0;
			double pz = mc.player.getZ() + (rng.nextDouble() - 0.5) * 26.0 - wz * 0.6;
			mc.level.addParticle(ParticleTypes.CLOUD, px, py, pz, wx * 0.055, wy * 0.035, wz * 0.055);
		}

		// 2. Wind-slanted rain / snow curtains & cyclone sea-spray streaks + broadphase/voxel hull impact
		List<PhysicsVesselEntity> nearbyVessels = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			mc.player.getBoundingBox().inflate(24.0)
		);
		updateFallingDropsAgainstHulls(mc, nearbyVessels, rng, wx, wz);

		float rainNorm = rain * (1.0f - aridFactor * 0.75f);
		if (rainNorm > 0.0f && !mc.player.isUnderWater() && !isDustWind) {
			float desiredDrops = rainNorm * (domKind == 1 ? 12.0f : 10.0f);
			int drops = Math.min(12, (int) desiredDrops + (rng.nextFloat() < (desiredDrops - (int) desiredDrops) ? 1 : 0));
			Vector3f dropProbe = new Vector3f();
			Quaternionf dropInvRot = new Quaternionf();
			for (int i = 0; i < drops; i++) {
				double px = mc.player.getX() + (rng.nextDouble() - 0.5) * 20.0;
				double py = mc.player.getY() + 4.0 + rng.nextDouble() * 8.0;
				double pz = mc.player.getZ() + (rng.nextDouble() - 0.5) * 20.0;
				if (RegionalWaveRenderer.isPointInDryHullList(nearbyVessels, (float) px, (float) py, (float) pz, dropProbe, dropInvRot)) {
					continue;
				}
				Particle drop = mc.particleEngine.createParticle(
					isSnowTemp ? ParticleTypes.SNOWFLAKE : ParticleTypes.RAIN,
					px, py, pz,
					wx * (isSnowTemp ? 0.05 : 0.09), (isSnowTemp ? -0.18 : -0.55) + wy * 0.04, wz * (isSnowTemp ? 0.05 : 0.09)
				);
				if (drop != null && FALLING_DROPS.size() < 96) {
					FALLING_DROPS.add(new FallingDrop(drop, px, py, pz));
				}
			}
		}

		// 2b. Carry existing hull rain splats in the vessel's reference frame & spawn surface splats
		updateActiveHullSplats(nearbyVessels);
		float effectiveRainNorm = Math.max(rainNorm, mc.level.isRaining() ? mc.level.getRainLevel(1.0f) : 0.0f);
		if (effectiveRainNorm > 0.0f && !mc.player.isUnderWater() && !nearbyVessels.isEmpty()) {
			spawnHullRainSplats(mc, nearbyVessels, rng, effectiveRainNorm, wx, wz);
		}

		// 2b-ii. Wind-driven sea spray (water + wind) and diffuse ground mist (heavy rain + exposed surfaces)
		if (!mc.player.isUnderWater() && !isDustWind && !isSnowTemp) {
			spawnMistAndSeaSpray(mc, nearbyVessels, rng, wx, wz, windSpeed, rainNorm);
		}

		// 2c. Emit wind-blown campfire smoke plumes from lit campfires on nearby vessels
		if (!nearbyVessels.isEmpty()) {
			spawnVesselCampfireSmoke(mc, nearbyVessels, rng, wx, wz, windSpeed);
		}

		// 3. Cache cabin/hatch muffling (applied uniformly in WeatherSoundMuffleMixin to vanilla + MC-Phy weather)
		float[] muffle = computeCabinAudioMuffle(mc, nearbyVessels);
		cachedMuffleVol = muffle[0];
		cachedMufflePitch = muffle[1];
		cachedSealedCabin = muffle[2] > 0.5f;

		if (rainSoundCooldown > 0) {
			rainSoundCooldown--;
		} else if (!mc.player.isUnderWater()) {
			// Vanilla plays no rain sound in Savanna (hasPrecipitation=false), so always drive our rain ambience there
			boolean inSavanna = mc.level.getBiome(mc.player.blockPosition()).is(net.minecraft.tags.BiomeTags.IS_SAVANNA);
			if (rainNorm > 0.10f && (inSavanna || mc.level.getRainLevel(1.0f) < 0.35f)) {
				float vol = rainNorm * rainNorm * 0.36f;
				// Lighter squalls sound brisker (higher pitch); heavy cyclones sound deeper
				float pitch = maxIntensity > 1.0f ? 0.84f : (maxIntensity < 0.7f ? 1.08f : 0.96f);
				mc.getSoundManager().play(
					SimpleSoundInstance.forLocalAmbience(SoundEvents.WEATHER_RAIN, pitch + rng.nextFloat() * 0.06f, vol)
				);
				if (!cachedSealedCabin && maxIntensity > 1.0f && rainNorm > 0.55f) {
					mc.getSoundManager().play(
						SimpleSoundInstance.forLocalAmbience(SoundEvents.WEATHER_RAIN_ABOVE, 0.80f, vol * 0.6f)
					);
				}
				rainSoundCooldown = 34;
			}
		}

		if (windSoundCooldown > 0) {
			windSoundCooldown--;
		} else if (!mc.player.isUnderWater()) {
			float windNorm = Math.max(0.0f, Math.min(1.0f, (windSpeed - 7.0f) / 13.0f));
			if (windNorm > 0.12f) {
				float vol = windNorm * windNorm * 0.30f;
				// Severe cyclones add a deep bass howl (pitch ~0.48)
				float pitch = (domKind == 2 || maxIntensity > 1.0f) ? 0.50f : 0.72f;
				mc.getSoundManager().play(
					SimpleSoundInstance.forLocalAmbience(SoundEvents.ELYTRA_FLYING, pitch + rng.nextFloat() * 0.08f, vol)
				);
				windSoundCooldown = 44;
			}
		}

		// 4. Distant rumbles vs. sharp overhead core thunder + brief sky flash
		if (thunder > 0.45f) {
			if (thunderCooldownTicks > 0) {
				thunderCooldownTicks--;
			} else {
				float tNorm = Math.min(1.0f, (thunder - 0.45f) / 0.55f);
				boolean overhead = thunder > 0.85f;
				float vol = overhead ? (0.40f + tNorm * 0.45f) : (0.10f + tNorm * tNorm * 0.30f);
				float pitch = overhead ? (0.95f + rng.nextFloat() * 0.18f) : (0.62f + rng.nextFloat() * 0.15f);
				mc.level.playLocalSound(
					mc.player.getX() + (rng.nextDouble() - 0.5) * (overhead ? 35.0 : 90.0),
					mc.player.getY() + 24.0,
					mc.player.getZ() + (rng.nextDouble() - 0.5) * (overhead ? 35.0 : 90.0),
					SoundEvents.LIGHTNING_BOLT_THUNDER,
					SoundSource.WEATHER,
					vol,
					pitch,
					false
				);
				if (overhead) {
					WeatherClientState.triggerFlash(0.85f);
				}
				thunderCooldownTicks = overhead ? (120 + rng.nextInt(160)) : (200 + rng.nextInt(260));
			}
		} else {
			thunderCooldownTicks = Math.min(thunderCooldownTicks, 80);
		}

		// 5. Hull creak & wave slap when aboard a vessel rolling in rough seas
		if (hullCreakCooldown > 0) {
			hullCreakCooldown--;
		} else if (windSpeed > 7.5f || rain > 0.45f) {
			PhysicsVesselEntity aboard = findAboardVessel(mc);
			if (aboard != null && aboard.getAngVel().length() > 0.10f) {
				float rollIntensity = Math.min(1.0f, aboard.getAngVel().length() * 2.5f);
				mc.level.playLocalSound(
					mc.player.getX(), mc.player.getY(), mc.player.getZ(),
					SoundEvents.BOAT_PADDLE_WATER,
					SoundSource.AMBIENT,
					0.18f * rollIntensity,
					0.75f + rng.nextFloat() * 0.25f,
					false
				);
				if (rollIntensity > 0.45f) {
					mc.level.playLocalSound(
						mc.player.getX(), mc.player.getY(), mc.player.getZ(),
						SoundEvents.WOODEN_TRAPDOOR_CLOSE,
						SoundSource.AMBIENT,
						0.12f * rollIntensity,
						0.55f + rng.nextFloat() * 0.15f,
						false
					);
				}
				hullCreakCooldown = 45 + rng.nextInt(55);
			}
		}
	}

	private static PhysicsVesselEntity findAboardVessel(Minecraft mc) {
		if (mc.player.getVehicle() instanceof PhysicsVesselEntity v) {
			return v;
		}
		long anchoredId = DeckCollisionHandler.getClientAnchoredBodyId(mc.player);
		if (anchoredId == 0L) {
			return null;
		}
		List<PhysicsVesselEntity> nearby = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new AABB(
				mc.player.getX() - 24.0, mc.player.getY() - 24.0, mc.player.getZ() - 24.0,
				mc.player.getX() + 24.0, mc.player.getY() + 24.0, mc.player.getZ() + 24.0
			)
		);
		for (PhysicsVesselEntity v : nearby) {
			if (v.getBodyId() == anchoredId) {
				return v;
			}
		}
		return null;
	}

	private static void updateFallingDropsAgainstHulls(
		Minecraft mc,
		List<PhysicsVesselEntity> vessels,
		RandomSource rng,
		float windX,
		float windZ
	) {
		if (FALLING_DROPS.isEmpty()) {
			return;
		}
		int vc = vessels.size();
		float[] radiusSq = new float[vc];
		Quaternionf[] invRots = new Quaternionf[vc];
		Quaternionf[] rots = new Quaternionf[vc];
		for (int i = 0; i < vc; i++) {
			PhysicsVesselEntity v = vessels.get(i);
			AABB bb = v.getBoundingBox();
			float hx = (float) (bb.getXsize() * 0.5 + 1.0);
			float hy = (float) (bb.getYsize() * 0.5 + 1.0);
			float hz = (float) (bb.getZsize() * 0.5 + 1.0);
			radiusSq[i] = hx * hx + hy * hy + hz * hz;
			rots[i] = new Quaternionf(v.getRotation());
			invRots[i] = new Quaternionf(rots[i]).invert();
		}

		Vector3f pPrevL = new Vector3f();
		Vector3f pCurL = new Vector3f();
		Vector3f hitL = new Vector3f();
		Vector3f hitW = new Vector3f();

		Iterator<FallingDrop> it = FALLING_DROPS.iterator();
		while (it.hasNext()) {
			FallingDrop fd = it.next();
			if (!fd.particle.isAlive()) {
				it.remove();
				continue;
			}
			var center = fd.particle.getBoundingBox().getCenter();
			float cx = (float) center.x;
			float cy = (float) center.y;
			float cz = (float) center.z;

			if (RegionalWaveRenderer.isPointInDryHullList(vessels, cx, cy, cz, pPrevL, new Quaternionf())) {
				fd.particle.remove();
				it.remove();
				continue;
			}

			boolean hitHull = false;
			for (int i = 0; i < vc && !hitHull; i++) {
				PhysicsVesselEntity v = vessels.get(i);
				if (v.getVoxels().isEmpty()) {
					continue;
				}
				float vx = (float) v.getX();
				float vy = (float) v.getY();
				float vz = (float) v.getZ();
				float dx = cx - vx;
				float dy = cy - vy;
				float dz = cz - vz;
				// Coarse broadphase rejection in one dot product before touching quaternion inverse
				if (dx * dx + dy * dy + dz * dz > radiusSq[i]) {
					continue;
				}
				Vector3f com = v.getComLocal();
				pPrevL.set(fd.prevPos.x - vx, fd.prevPos.y - vy, fd.prevPos.z - vz).rotate(invRots[i]).add(com);
				pCurL.set(dx, dy, dz).rotate(invRots[i]).add(com);

				// Test short segment pPrevL -> pCurL against solid hull voxels
				for (int step = 0; step <= 3 && !hitHull; step++) {
					float t = step / 3.0f;
					float sx = pPrevL.x + (pCurL.x - pPrevL.x) * t;
					float sy = pPrevL.y + (pCurL.y - pPrevL.y) * t;
					float sz = pPrevL.z + (pCurL.z - pPrevL.z) * t;
					int lx = Math.round(sx);
					int ly = Math.round(sy);
					int lz = Math.round(sz);
					for (ModPayloads.VoxelEntry ve : v.getVoxels()) {
						if ((ve.flags() & 1) == 0 || ve.lx() != lx || ve.ly() != ly || ve.lz() != lz) {
							continue;
						}
						BlockState bs = Block.stateById(ve.blockStateId());
						float maxY = 0.5f;
						try {
							var shape = bs.getCollisionShape(mc.level, BlockPos.ZERO);
							if (shape.isEmpty()) {
								continue;
							}
							maxY = -0.5f + (float) shape.max(Direction.Axis.Y);
						} catch (Exception ignored) {
						}
						hitL.set(sx - com.x, ve.ly() - com.y + maxY, sz - com.z);
						hitW.set(hitL.x, hitL.y + 0.04f, hitL.z).rotate(rots[i]);
						double hxWorld = vx + hitW.x;
						double hyWorld = vy + hitW.y;
						double hzWorld = vz + hitW.z;

						fd.particle.remove();
						if (ACTIVE_SPLATS.size() < 64) {
							Particle sp = mc.particleEngine.createParticle(
								ParticleTypes.RAIN,
								hxWorld, hyWorld, hzWorld,
								(rng.nextFloat() - 0.5f) * 0.02 + windX * 0.005,
								0.05,
								(rng.nextFloat() - 0.5f) * 0.02 + windZ * 0.005
							);
							if (sp != null) {
								ACTIVE_SPLATS.add(new ShipRainSplat(sp, v.getBodyId(), new Vector3f(hitL), 0.04f + rng.nextFloat() * 0.04f));
							}
						}
						hitHull = true;
						break;
					}
				}
			}
			if (hitHull) {
				it.remove();
			} else {
				fd.prevPos.set(cx, cy, cz);
			}
		}
	}

	private static void updateActiveHullSplats(List<PhysicsVesselEntity> vessels) {
		if (ACTIVE_SPLATS.isEmpty()) {
			return;
		}
		Vector3f world = new Vector3f();
		Quaternionf rot = new Quaternionf();
		Iterator<ShipRainSplat> it = ACTIVE_SPLATS.iterator();
		while (it.hasNext()) {
			ShipRainSplat s = it.next();
			if (!s.particle.isAlive()) {
				it.remove();
				continue;
			}
			PhysicsVesselEntity match = null;
			for (PhysicsVesselEntity v : vessels) {
				if (v.getBodyId() == s.bodyId) {
					match = v;
					break;
				}
			}
			if (match == null) {
				it.remove();
				continue;
			}
			s.bounceVy -= 0.025f;
			s.bounceY = Math.max(0.02f, s.bounceY + s.bounceVy);
			rot.set(match.getRotation());
			world.set(s.localOffset.x, s.localOffset.y + s.bounceY, s.localOffset.z).rotate(rot);
			s.particle.setPos(match.getX() + world.x, match.getY() + world.y, match.getZ() + world.z);
		}
	}

	private static void spawnHullRainSplats(
		Minecraft mc,
		List<PhysicsVesselEntity> vessels,
		RandomSource rng,
		float rain,
		float windX,
		float windZ
	) {
		if (ACTIVE_SPLATS.size() >= 64) {
			return;
		}
		float desiredDrops = rain * 8.0f;
		int dropsPerVessel = Math.min(8, (int) desiredDrops + (rng.nextFloat() < (desiredDrops - (int) desiredDrops) ? 1 : 0));
		if (dropsPerVessel <= 0) {
			return;
		}
		Vector3f local = new Vector3f();
		Quaternionf rot = new Quaternionf();
		Map<Long, ModPayloads.VoxelEntry> topByCol = new HashMap<>();

		for (PhysicsVesselEntity vessel : vessels) {
			List<ModPayloads.VoxelEntry> voxels = vessel.getVoxels();
			if (voxels.isEmpty()) {
				continue;
			}
			topByCol.clear();
			for (ModPayloads.VoxelEntry v : voxels) {
				if ((v.flags() & 1) == 0) {
					continue;
				}
				long colKey = HullPocketHelper.packXZ(v.lx(), v.lz());
				ModPayloads.VoxelEntry prev = topByCol.get(colKey);
				if (prev == null || v.ly() > prev.ly()) {
					topByCol.put(colKey, v);
				}
			}
			if (topByCol.isEmpty()) {
				continue;
			}
			List<ModPayloads.VoxelEntry> tops = new ArrayList<>(topByCol.values());
			rot.set(vessel.getRotation());
			Vector3f com = vessel.getComLocal();
			double vx = vessel.getX();
			double vy = vessel.getY();
			double vz = vessel.getZ();

			for (int i = 0; i < dropsPerVessel && ACTIVE_SPLATS.size() < 64; i++) {
				ModPayloads.VoxelEntry top = tops.get(rng.nextInt(tops.size()));
				BlockState bs = Block.stateById(top.blockStateId());
				float topOffset = 0.5f;
				try {
					var shape = bs.getShape(mc.level, BlockPos.ZERO);
					if (!shape.isEmpty()) {
						topOffset = -0.5f + (float) shape.max(Direction.Axis.Y);
					}
				} catch (Exception ignored) {
				}
				Vector3f localOff = new Vector3f(
					top.lx() - com.x + (rng.nextFloat() - 0.5f) * 0.85f,
					top.ly() - com.y + topOffset,
					top.lz() - com.z + (rng.nextFloat() - 0.5f) * 0.85f
				);
				local.set(localOff.x, localOff.y + 0.04f, localOff.z).rotate(rot);
				double px = vx + local.x;
				double py = vy + local.y;
				double pz = vz + local.z;
				double distSqr = mc.player.distanceToSqr(px, py, pz);
				if (distSqr > 18.0 * 18.0) {
					continue;
				}
				// Under heavy particle load, prioritize splashes closer to the player
				if (ACTIVE_SPLATS.size() > 40 && rng.nextFloat() > (1.0f - (float) Math.sqrt(distSqr) / 22.0f)) {
					continue;
				}
				Particle p = mc.particleEngine.createParticle(
					ParticleTypes.RAIN,
					px, py, pz,
					(rng.nextFloat() - 0.5f) * 0.02 + windX * 0.005,
					0.04,
					(rng.nextFloat() - 0.5f) * 0.02 + windZ * 0.005
				);
				if (p != null) {
					ACTIVE_SPLATS.add(new ShipRainSplat(p, vessel.getBodyId(), localOff, 0.04f + rng.nextFloat() * 0.04f));
				}
				float splashChance = 0.06f + 0.34f * rain;
				if (rng.nextFloat() < splashChance && ACTIVE_SPLATS.size() < 64) {
					Particle sp = mc.particleEngine.createParticle(
						ParticleTypes.SPLASH,
						px, py + 0.02, pz,
						(rng.nextFloat() - 0.5f) * 0.04 + windX * 0.008,
						0.05 + 0.03 * rain,
						(rng.nextFloat() - 0.5f) * 0.04 + windZ * 0.008
					);
					if (sp != null) {
						ACTIVE_SPLATS.add(new ShipRainSplat(sp, vessel.getBodyId(), localOff, 0.06f + rng.nextFloat() * 0.05f));
					}
				}
			}
		}
	}

	private static void spawnMistAndSeaSpray(
		Minecraft mc,
		List<PhysicsVesselEntity> nearbyVessels,
		RandomSource rng,
		float windX,
		float windZ,
		float windSpeed,
		float rainNorm
	) {
		float windRamp = smoothstep(6.0f, 10.0f, windSpeed);
		float mistRamp = smoothstep(0.25f, 0.85f, rainNorm);
		if (windRamp <= 0.02f && mistRamp <= 0.02f) {
			return;
		}
		Vector3f probe = new Vector3f();
		Quaternionf invRot = new Quaternionf();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		double camX = mc.player.getX();
		double camZ = mc.player.getZ();

		// 1. Surface sea spray: water + high wind, low horizontal wind-advected puffs
		int sprayBudget = windRamp > 0.02f ? Math.min(4, 1 + (int) (windRamp * 3.5f)) : 0;
		for (int i = 0; i < sprayBudget; i++) {
			if (rng.nextFloat() > windRamp * (0.55f + 0.45f * rainNorm)) {
				continue;
			}
			double dist = 3.5 + rng.nextDouble() * 16.5;
			double angle = rng.nextDouble() * Math.PI * 2.0;
			int sx = (int) Math.floor(camX + Math.cos(angle) * dist);
			int sz = (int) Math.floor(camZ + Math.sin(angle) * dist);
			int surfY = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, sx, sz);
			cursor.set(sx, surfY - 1, sz);
			if (!mc.level.getFluidState(cursor).is(FluidTags.WATER)) {
				continue;
			}
			cursor.set(sx, surfY, sz);
			if (!mc.level.canSeeSky(cursor)) {
				continue;
			}
			double px = sx + rng.nextDouble();
			double py = surfY + 0.12 + rng.nextDouble() * 0.35;
			double pz = sz + rng.nextDouble();
			if (RegionalWaveRenderer.isPointInDryHullList(nearbyVessels, (float) px, (float) py, (float) pz, probe, invRot)) {
				continue;
			}
			mc.level.addParticle(
				ParticleTypes.CLOUD,
				px, py, pz,
				windX * 0.042 + (rng.nextDouble() - 0.5) * 0.02,
				0.015 + rng.nextDouble() * 0.02,
				windZ * 0.042 + (rng.nextDouble() - 0.5) * 0.02
			);
		}

		// 2. Ground mist: heavy rain + exposed surfaces, diffuse low-alpha drift
		int mistBudget = mistRamp > 0.02f ? Math.min(3, 1 + (int) (mistRamp * 2.5f)) : 0;
		for (int i = 0; i < mistBudget; i++) {
			if (rng.nextFloat() > mistRamp * 0.65f) {
				continue;
			}
			double dist = 4.0 + rng.nextDouble() * 15.0;
			double angle = rng.nextDouble() * Math.PI * 2.0;
			int mx = (int) Math.floor(camX + Math.cos(angle) * dist);
			int mz = (int) Math.floor(camZ + Math.sin(angle) * dist);
			int surfY = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, mx, mz);
			cursor.set(mx, surfY, mz);
			if (!mc.level.canSeeSky(cursor)) {
				continue;
			}
			double px = mx + rng.nextDouble();
			double py = surfY + 0.25 + rng.nextDouble() * 0.65;
			double pz = mz + rng.nextDouble();
			if (RegionalWaveRenderer.isPointInDryHullList(nearbyVessels, (float) px, (float) py, (float) pz, probe, invRot)) {
				continue;
			}
			mc.level.addParticle(
				ParticleTypes.CAMPFIRE_COSY_SMOKE,
				px, py, pz,
				windX * 0.012 + (rng.nextDouble() - 0.5) * 0.01,
				0.006 + rng.nextDouble() * 0.008,
				windZ * 0.012 + (rng.nextDouble() - 0.5) * 0.01
			);
		}
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.max(0.0f, Math.min(1.0f, (x - edge0) / (edge1 - edge0)));
		return t * t * (3.0f - 2.0f * t);
	}

	private static void spawnVesselCampfireSmoke(
		Minecraft mc,
		List<PhysicsVesselEntity> vessels,
		RandomSource rng,
		float windX,
		float windZ,
		float windSpeed
	) {
		Vector3f rWorld = new Vector3f();
		Quaternionf rot = new Quaternionf();
		for (PhysicsVesselEntity v : vessels) {
			if (v.getVoxels().isEmpty()) {
				continue;
			}
			rot.set(v.getRotation());
			Vector3f com = v.getComLocal();
			double appX = windX - v.getLinVel().x;
			double appZ = windZ - v.getLinVel().z;
			for (ModPayloads.VoxelEntry ve : v.getVoxels()) {
				BlockState bs = Block.stateById(ve.blockStateId());
				if (bs.getBlock() instanceof CampfireBlock && bs.getValue(CampfireBlock.LIT) && rng.nextFloat() < 0.25f) {
					rWorld.set(ve.lx() - com.x, ve.ly() - com.y + 0.35f, ve.lz() - com.z).rotate(rot);
					mc.level.addAlwaysVisibleParticle(
						ParticleTypes.CAMPFIRE_COSY_SMOKE,
						true,
						v.getX() + rWorld.x + (rng.nextDouble() - 0.5) * 0.25,
						v.getY() + rWorld.y,
						v.getZ() + rWorld.z + (rng.nextDouble() - 0.5) * 0.25,
						appX * 0.018 + (rng.nextDouble() - 0.5) * 0.008,
						0.07 / (1.0 + windSpeed * 0.07),
						appZ * 0.018 + (rng.nextDouble() - 0.5) * 0.008
					);
				}
			}
		}
	}

	/**
	 * Computes {volScale, pitchScale, sealedFlag} when the player's eye is inside a vessel
	 * compartment, muffling further when overhead roofs are intact and nearby trapdoors/doors are closed.
	 */
	private static float[] computeCabinAudioMuffle(Minecraft mc, List<PhysicsVesselEntity> vessels) {
		if (mc.player == null || vessels.isEmpty()) {
			return new float[] { 1.0f, 1.0f, 0.0f };
		}
		Vector3f probe = new Vector3f();
		Quaternionf invRot = new Quaternionf();
		double ex = mc.player.getX();
		double ey = mc.player.getEyeY();
		double ez = mc.player.getZ();

		for (PhysicsVesselEntity v : vessels) {
			if (v.getVoxels().isEmpty() || v.getDryPockets().dryColumns().isEmpty()) {
				continue;
			}
			invRot.set(v.getRotation()).invert();
			probe.set(
				(float) (ex - v.getX()),
				(float) (ey - v.getY()),
				(float) (ez - v.getZ())
			).rotate(invRot).add(v.getComLocal().x + 0.5f, v.getComLocal().y + 0.5f, v.getComLocal().z + 0.5f);

			boolean inDry = false;
			for (HullPocketHelper.DryColumn col : v.getDryPockets().dryColumns()) {
				if (Math.abs(probe.x - (col.lx() + 0.5f)) <= 0.95f
					&& Math.abs(probe.z - (col.lz() + 0.5f)) <= 0.95f
					&& probe.y >= col.minDryY() - 0.15f && probe.y <= col.maxDryY() + 0.95f) {
					inDry = true;
					break;
				}
			}
			if (!inDry) {
				continue;
			}

			int plx = (int) Math.floor(probe.x);
			int ply = (int) Math.floor(probe.y);
			int plz = (int) Math.floor(probe.z);
			boolean hasOverheadRoof = false;
			boolean hasOpenHatchOrDoor = false;
			for (ModPayloads.VoxelEntry ve : v.getVoxels()) {
				if ((ve.flags() & 1) == 0) {
					continue;
				}
				if (ve.lx() == plx && ve.lz() == plz && ve.ly() > ply) {
					hasOverheadRoof = true;
				}
				if (Math.abs(ve.lx() - plx) <= 6 && Math.abs(ve.lz() - plz) <= 6 && Math.abs(ve.ly() - ply) <= 4) {
					BlockState bs = Block.stateById(ve.blockStateId());
					Block b = bs.getBlock();
					if ((b instanceof TrapDoorBlock && bs.getValue(TrapDoorBlock.OPEN))
						|| (b instanceof DoorBlock && bs.getValue(DoorBlock.OPEN))) {
						hasOpenHatchOrDoor = true;
					}
				}
			}

			if (hasOverheadRoof && !hasOpenHatchOrDoor) {
				return new float[] { 0.24f, 0.72f, 1.0f };
			}
			return new float[] { hasOverheadRoof ? 0.52f : 0.72f, 0.88f, 0.0f };
		}
		return new float[] { 1.0f, 1.0f, 0.0f };
	}
}
