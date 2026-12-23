package com.mcphy.physics;

import com.mcphy.sim.PhysicsWorldManager;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUtils;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Bridges bucket scooping/pouring on transient Rust-owned storm pools and claimed basins
 * while preserving normal vanilla water placement (2x2 sources, waterfalls, water elevators).
 *
 * - Normal Right-click: vanilla water placement/pickup (and overboard WATER_BUCKET dumping
 *   into deep open water when no solid block is within reach, plus transient storm-pool scooping).
 * - Shift + Right-click: conserved Rust basin volume edit (+1 / -1 m^3) via modifyRegionalWater.
 */
public final class BasinInteractionHandler {
	private BasinInteractionHandler() {
	}

	public static void initialize() {
		UseItemCallback.EVENT.register((player, world, hand) -> {
			if (!(world instanceof ServerLevel serverLevel)) {
				return InteractionResult.PASS;
			}
			ItemStack held = player.getItemInHand(hand);
			boolean isPour = held.is(Items.WATER_BUCKET);
			boolean isScoop = held.is(Items.BUCKET);
			if (!isPour && !isScoop) {
				return InteractionResult.PASS;
			}
			// Empty Bucket only intercepts in UseItemCallback when sneaking (normal Right-click uses vanilla/UseBlock)
			if (isScoop && !player.isShiftKeyDown()) {
				return InteractionResult.PASS;
			}
			PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
			if (mgr == null) {
				return InteractionResult.PASS;
			}
			double reach = player.blockInteractionRange();
			Vec3 eye = player.getEyePosition(1.0f);
			Vec3 dir = player.getViewVector(1.0f);
			if (isPour && !player.isShiftKeyDown()) {
				// Normal Right-click with WATER_BUCKET: only handle overboard dumping when aiming at open water
				// (no solid block within reach so block/gunwale/2x2-source clicks still go to vanilla/vessel).
				Vec3 end = eye.add(dir.scale(reach));
				BlockHitResult solidHit = world.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
				if (solidHit.getType() == HitResult.Type.BLOCK) {
					return InteractionResult.PASS;
				}
			}
			java.util.List<com.mcphy.entity.PhysicsVesselEntity> nearbyVessels = serverLevel.getEntitiesOfClass(
				com.mcphy.entity.PhysicsVesselEntity.class,
				player.getBoundingBox().inflate(reach + 4.0)
			);
			org.joml.Vector3f vProbe = new org.joml.Vector3f();
			org.joml.Quaternionf vInvRot = new org.joml.Quaternionf();
			for (double t = 0.5; t <= reach; t += 0.5) {
				Vec3 p = eye.add(dir.scale(t));
				// Check vessel interior hull pockets BEFORE the ocean surface so looking through a hatch
				// scoops/bails the flooded hull instead of the removed ocean plane underneath it.
				for (com.mcphy.entity.PhysicsVesselEntity v : nearbyVessels) {
					if (v.isRemoved() || v.isWreck() || v.getDryPockets().dryColumns().isEmpty()) {
						continue;
					}
					if (!v.getBoundingBox().inflate(0.5).contains(p)) {
						continue;
					}
					vInvRot.set(v.getRotation()).invert();
					vProbe.set(
						(float) (p.x - v.getX()),
						(float) (p.y - v.getY()),
						(float) (p.z - v.getZ())
					).rotate(vInvRot).add(v.getComLocal().x + 0.5f, v.getComLocal().y + 0.5f, v.getComLocal().z + 0.5f);
					for (HullPocketHelper.DryColumn col : v.getDryPockets().dryColumns()) {
						if (vProbe.x >= col.lx() && vProbe.x <= col.lx() + 1.0f
							&& vProbe.z >= col.lz() && vProbe.z <= col.lz() + 1.0f
							&& vProbe.y >= col.minDryY() - 0.1f && vProbe.y <= col.maxDryY() + 1.0f) {
							if (isScoop && v.getFloodFraction() > 0.01f && mgr.bailVessel(v.getBodyId(), 1.0f) > 0.01f) {
								serverLevel.playSound(null, BlockPos.containing(p), SoundEvents.BUCKET_FILL, SoundSource.PLAYERS, 1.0f, 1.0f);
								if (!player.getAbilities().instabuild) {
									player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.WATER_BUCKET)));
								}
								player.sendOverlayMessage(net.minecraft.network.chat.Component.literal("Bailed 1 bucket of water"));
								return InteractionResult.SUCCESS;
							}
							return InteractionResult.PASS;
						}
					}
				}
				float waveY = mgr.sampleWetWaveHeight(p.x, p.z, -999.0f);
				if (waveY > -900.0f && p.y <= waveY + 0.15) {
					if (player.isShiftKeyDown()) {
						float req = isPour ? 1.0f : -1.0f;
						float delta = mgr.modifyRegionalWater(p.x, p.z, req);
						if ((isPour && delta > 0.05f) || (isScoop && delta < -0.05f)) {
							BlockPos soundPos = BlockPos.containing(p);
							serverLevel.playSound(
								null,
								soundPos,
								isPour ? SoundEvents.BUCKET_EMPTY : SoundEvents.BUCKET_FILL,
								SoundSource.BLOCKS,
								1.0f,
								1.0f
							);
							if (!player.getAbilities().instabuild) {
								ItemStack result = new ItemStack(isPour ? Items.BUCKET : Items.WATER_BUCKET);
								player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, result));
							}
							return InteractionResult.SUCCESS;
						}
						return InteractionResult.PASS;
					} else {
						// Normal Right-click overboard into deep open water (no solid block hit)
						BlockPos soundPos = BlockPos.containing(p);
						serverLevel.playSound(null, soundPos, SoundEvents.BUCKET_EMPTY, SoundSource.BLOCKS, 1.0f, 1.0f);
						if (!player.getAbilities().instabuild) {
							player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.BUCKET)));
						}
						return InteractionResult.SUCCESS;
					}
				}
			}
			return InteractionResult.PASS;
		});

		UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
			if (!(world instanceof ServerLevel serverLevel)) {
				return InteractionResult.PASS;
			}
			PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
			if (mgr == null) {
				return InteractionResult.PASS;
			}
			ItemStack held = player.getItemInHand(hand);
			BlockPos targetPos = hitResult.getBlockPos().relative(hitResult.getDirection());
			double wx = targetPos.getX() + 0.5;
			double wz = targetPos.getZ() + 0.5;

			// Empty Bucket (normal Right-click) on a transient storm pool (no vanilla water block present)
			if (held.is(Items.BUCKET) && !player.isShiftKeyDown() && !serverLevel.getFluidState(targetPos).is(FluidTags.WATER)) {
				float waveY = mgr.sampleWetWaveHeight(wx, wz, -999.0f);
				if (waveY > targetPos.getY() + 0.15f) {
					float delta = mgr.modifyRegionalWater(wx, wz, -1.0f);
					if (delta < -0.05f) {
						serverLevel.playSound(
							null,
							targetPos,
							SoundEvents.BUCKET_FILL,
							SoundSource.BLOCKS,
							1.0f,
							1.0f
						);
						if (!player.getAbilities().instabuild) {
							player.setItemInHand(
								hand,
								ItemUtils.createFilledResult(held, player, new ItemStack(Items.WATER_BUCKET))
							);
						}
						return InteractionResult.SUCCESS;
					}
				}
			}

			// Shift + Right-click with Water Bucket or Empty Bucket modifies Rust basin/shore volume directly
			if (player.isShiftKeyDown() && (held.is(Items.WATER_BUCKET) || held.is(Items.BUCKET))) {
				boolean isPour = held.is(Items.WATER_BUCKET);
				float delta = mgr.modifyRegionalWater(wx, wz, isPour ? 1.0f : -1.0f);
				if ((isPour && delta > 0.05f) || (!isPour && delta < -0.05f)) {
					serverLevel.playSound(
						null,
						targetPos,
						isPour ? SoundEvents.BUCKET_EMPTY : SoundEvents.BUCKET_FILL,
						SoundSource.BLOCKS,
						1.0f,
						1.0f
					);
					if (!player.getAbilities().instabuild) {
						ItemStack result = new ItemStack(isPour ? Items.BUCKET : Items.WATER_BUCKET);
						player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, result));
					}
					return InteractionResult.SUCCESS;
				}
				return InteractionResult.PASS;
			}

			// Normal vanilla sponge or bucket placement/pickup: trigger immediate bounded rescan
			// so vanilla block changes (sponge absorption, 2x2 sources) stay aligned with basin V.
			if (held.is(Items.SPONGE) || held.is(Items.WATER_BUCKET) || held.is(Items.BUCKET)) {
				mgr.invalidateRegionalChunk(targetPos.getX() >> 4, targetPos.getZ() >> 4);
			}

			return InteractionResult.PASS;
		});
	}
}
