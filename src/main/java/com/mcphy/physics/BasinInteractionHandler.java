package com.mcphy.physics;

import com.mcphy.sim.PhysicsWorldManager;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUtils;
import net.minecraft.world.item.Items;

/**
 * Bridges bucket scooping/pouring on transient Rust-owned storm pools and shore_mask slopes
 * while preserving normal vanilla water placement for 2x2 sources and water elevators.
 */
public final class BasinInteractionHandler {
	private BasinInteractionHandler() {
	}

	public static void initialize() {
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
