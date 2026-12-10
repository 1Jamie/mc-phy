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
import net.minecraft.util.RandomSource;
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
		float rain = WeatherClientState.getLocalRain();
		float thunder = WeatherClientState.getLocalThunder();

		float pxPlayer = (float) mc.player.getX();
		float pzPlayer = (float) mc.player.getZ();
		int domKind = WeatherClientState.getDominantCellKind(pxPlayer, pzPlayer);
		float maxIntensity = WeatherClientState.getMaxNearbyIntensity(pxPlayer, pzPlayer);

		// 1. Wind-streak / cloud-scud particles when wind is brisk or player is aloft
		boolean aloft = mc.player.getY() > 82.0;
		if (windSpeed > 5.5f || Math.abs(wy) > 1.2f || (aloft && windSpeed > 3.0f)) {
			int count = windSpeed > 11.0f ? 2 : 1;
			float prob = aloft ? 0.55f : (domKind == 2 ? 0.45f : 0.28f);
			if (rng.nextFloat() < prob) {
				for (int i = 0; i < count; i++) {
					double px = mc.player.getX() + (rng.nextDouble() - 0.5) * 26.0 - wx * 0.6;
					double py = mc.player.getY() + 1.0 + (rng.nextDouble() - 0.3) * 10.0;
					double pz = mc.player.getZ() + (rng.nextDouble() - 0.5) * 26.0 - wz * 0.6;
					mc.level.addParticle(
						ParticleTypes.CLOUD,
						px, py, pz,
						wx * 0.055, wy * 0.035, wz * 0.055
					);
				}
			}
		}

		// 2. Wind-slanted rain curtains & cyclone sea-spray streaks + broadphase/voxel hull impact
		List<PhysicsVesselEntity> nearbyVessels = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			mc.player.getBoundingBox().inflate(24.0)
		);
		updateFallingDropsAgainstHulls(mc, nearbyVessels, rng, wx, wz);

		if (rain > 0.22f && !mc.player.isUnderWater()) {
			int drops = Math.min(12, (int) (rain * (domKind == 1 ? 11.0f : 9.0f)));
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
					ParticleTypes.RAIN,
					px, py, pz,
					wx * 0.09, -0.55 + wy * 0.04, wz * 0.09
				);
				if (drop != null && FALLING_DROPS.size() < 96) {
					FALLING_DROPS.add(new FallingDrop(drop, px, py, pz));
				}
			}
			// Violent cyclones kick up fine sea spray near sea level (never inside dry bilges)
			if (domKind == 2 && maxIntensity > 0.85f && mc.player.getY() < 74.0 && rng.nextFloat() < 0.45f) {
				double sx = mc.player.getX() + (rng.nextDouble() - 0.5) * 18.0;
				double sz = mc.player.getZ() + (rng.nextDouble() - 0.5) * 18.0;
				if (!RegionalWaveRenderer.isPointInDryHullList(nearbyVessels, (float) sx, 63.3f, (float) sz, new Vector3f(), new Quaternionf())) {
					mc.level.addParticle(
						ParticleTypes.SPLASH,
						sx, 63.3, sz,
						wx * 0.12, 0.18 + rng.nextDouble() * 0.15, wz * 0.12
					);
				}
			}
		}

		// 2b. Carry existing hull rain splats in the vessel's reference frame & spawn surface splats
		updateActiveHullSplats(nearbyVessels);
		float effectiveRain = Math.max(rain, mc.level.isRaining() ? mc.level.getRainLevel(1.0f) : 0.0f);
		if (effectiveRain > 0.20f && !mc.player.isUnderWater() && !nearbyVessels.isEmpty()) {
			spawnHullRainSplats(mc, nearbyVessels, rng, effectiveRain, wx, wz);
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
			float rainNorm = Math.max(0.0f, Math.min(1.0f, (rain - 0.22f) / 0.78f));
			if (rainNorm > 0.15f && mc.level.getRainLevel(1.0f) < 0.35f) {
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
		int dropsPerVessel = Math.min(8, Math.max(1, (int) (rain * 7.0f)));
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
				if (mc.player.distanceToSqr(px, py, pz) > 18.0 * 18.0) {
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
				if (rain > 0.72f && rng.nextFloat() < 0.25f) {
					Particle sp = mc.particleEngine.createParticle(
						ParticleTypes.SPLASH,
						px, py + 0.02, pz,
						(rng.nextFloat() - 0.5f) * 0.04 + windX * 0.008,
						0.07,
						(rng.nextFloat() - 0.5f) * 0.04 + windZ * 0.008
					);
					if (sp != null) {
						ACTIVE_SPLATS.add(new ShipRainSplat(sp, vessel.getBodyId(), localOff, 0.06f + rng.nextFloat() * 0.05f));
					}
				}
			}
		}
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
