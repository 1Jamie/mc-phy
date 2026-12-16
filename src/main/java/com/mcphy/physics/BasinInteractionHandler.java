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
 * Bridges bucket scooping/pouring on transient Rust-owned storm pools and shore_mask slopes
 * while preserving normal vanilla water placement for 2x2 sources and water elevators.
 */
public final class BasinInteractionHandler {
	private BasinInteractionHandler() {
	}

	public static void initialize() {
		UseItemCallback.EVENT.register((player, world, hand) -> {
			ItemStack held = player.getItemInHand(hand);
			if (!held.is(Items.WATER_BUCKET)) {
				return InteractionResult.PASS;
			}
			double reach = player.blockInteractionRange();
			Vec3 eye = player.getEyePosition(1.0f);
			Vec3 dir = player.getViewVector(1.0f);
			Vec3 end = eye.add(dir.scale(reach));
			BlockHitResult hit = world.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, player));
			boolean hitWater = hit.getType() == HitResult.Type.BLOCK && world.getFluidState(hit.getBlockPos()).is(FluidTags.WATER);
			if (!hitWater && world instanceof ServerLevel serverLevel) {
				PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
				if (mgr != null) {
					for (double t = 0.5; t <= reach; t += 0.5) {
						Vec3 p = eye.add(dir.scale(t));
						float waveY = mgr.sampleWaveHeight(p.x, p.z, -999.0f);
						if (waveY > -900.0f && p.y <= waveY + 0.15) {
							hitWater = true;
							break;
						}
					}
				}
			}
			if (hitWater) {
				if (world instanceof ServerLevel serverLevel) {
					BlockPos soundPos = hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : player.blockPosition();
					serverLevel.playSound(null, soundPos, SoundEvents.BUCKET_EMPTY, SoundSource.BLOCKS, 1.0f, 1.0f);
					if (!player.getAbilities().instabuild) {
						player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.BUCKET)));
					}
				}
				return InteractionResult.SUCCESS;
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

			// Empty Bucket on a transient storm pool (no vanilla water block present)
			if (held.is(Items.BUCKET) && !serverLevel.getFluidState(targetPos).is(FluidTags.WATER)) {
				float waveY = mgr.sampleWaveHeight(wx, wz, -999.0f);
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

			// Water Bucket while sneaking on a shore_mask slope injects runoff into the Rust basin;
			// standing upright falls through to normal vanilla water placement (2x2 sources, elevators, slabs).
			if (held.is(Items.WATER_BUCKET) && player.isShiftKeyDown()) {
				float delta = mgr.modifyRegionalWater(wx, wz, 1.0f);
				if (delta > 0.05f) {
					serverLevel.playSound(
						null,
						targetPos,
						SoundEvents.BUCKET_EMPTY,
						SoundSource.BLOCKS,
						1.0f,
						1.0f
					);
					if (!player.getAbilities().instabuild) {
						player.setItemInHand(
							hand,
							ItemUtils.createFilledResult(held, player, new ItemStack(Items.BUCKET))
						);
					}
					return InteractionResult.SUCCESS;
				}
			}

			return InteractionResult.PASS;
		});
	}
}
