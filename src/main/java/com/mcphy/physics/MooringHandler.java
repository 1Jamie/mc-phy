package com.mcphy.physics;

import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.sim.PhysicsWorldManager;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Handles Lead-based dock mooring lines (vessel hull block <-> world fence/wall/chain post)
 * and vessel-to-vessel tow lines.
 */
public final class MooringHandler {
	private static final double MAX_LINE_RANGE = 36.0;

	public record PendingAttachment(
		UUID vesselUuid,
		int entityId,
		long bodyId,
		short lx,
		short ly,
		short lz,
		double worldX,
		double worldY,
		double worldZ
	) {
	}

	private record PendingPost(float postX, float postY, float postZ) {
	}

	private static final Map<UUID, PendingAttachment> PENDING = new HashMap<>();
	private static final Map<UUID, PendingPost> PENDING_POST = new HashMap<>();

	private MooringHandler() {
	}

	public static void initialize() {
		UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
			if (hand == net.minecraft.world.InteractionHand.OFF_HAND && player.getMainHandItem().is(Items.LEAD)) {
				return InteractionResult.FAIL;
			}
			BlockPos pos = hitResult.getBlockPos();
			BlockState state = world.getBlockState(pos);
			if (!isMooringPost(state)) {
				return InteractionResult.PASS;
			}

			ItemStack held = player.getItemInHand(hand);
			if (!(world instanceof ServerLevel serverLevel)) {
				// Prevent client-side off-hand (e.g. torch placement) from firing when clicking a mooring post with a lead
				if (held.is(Items.LEAD) || held.isEmpty() || held.is(Items.SHEARS) || player.isShiftKeyDown()) {
					return InteractionResult.SUCCESS;
				}
				return InteractionResult.PASS;
			}
			PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
			if (mgr == null) {
				return InteractionResult.PASS;
			}
			PendingAttachment pending = PENDING.get(player.getUUID());
			if (pending != null && held.is(Items.LEAD)) {
				if (!(serverLevel.getEntity(pending.entityId()) instanceof PhysicsVesselEntity vessel)) {
					PENDING.remove(player.getUUID());
					return InteractionResult.PASS;
				}
				float postX = pos.getX() + 0.5f;
				float postY = pos.getY() + 0.5f;
				float postZ = pos.getZ() + 0.5f;

				Vector3f hullWorld = new Vector3f(
					pending.lx() - vessel.getComLocal().x,
					pending.ly() - vessel.getComLocal().y,
					pending.lz() - vessel.getComLocal().z
				).rotate(vessel.getRotation()).add((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());

				double dist = Math.sqrt(
					Math.pow(hullWorld.x - postX, 2)
						+ Math.pow(hullWorld.y - postY, 2)
						+ Math.pow(hullWorld.z - postZ, 2)
				);
				if (dist > MAX_LINE_RANGE) {
					player.sendOverlayMessage(Component.literal("Mooring post too far (> 36 blocks)"));
					return InteractionResult.FAIL;
				}

				float restLen = (float) Math.max(2.5, dist + 1.2);
				mgr.addDockMooring(serverLevel, vessel, pending.lx(), pending.ly(), pending.lz(), postX, postY, postZ, restLen);
				PENDING.remove(player.getUUID());
				if (!player.getAbilities().instabuild) {
					held.shrink(1);
				}
				serverLevel.playSound(null, pos, SoundEvents.LEAD_TIED, SoundSource.BLOCKS, 1.0f, 1.0f);
				player.sendOverlayMessage(Component.literal("Moored vessel to dock post"));
				return InteractionResult.SUCCESS;
			}
			if (held.is(Items.LEAD)) {
				float postX = pos.getX() + 0.5f;
				float postY = pos.getY() + 0.5f;
				float postZ = pos.getZ() + 0.5f;
				PENDING_POST.put(player.getUUID(), new PendingPost(postX, postY, postZ));
				serverLevel.playSound(null, pos, SoundEvents.LEAD_TIED, SoundSource.BLOCKS, 0.7f, 1.2f);
				player.sendOverlayMessage(Component.literal("Lead tied to post — click a vessel hull to moor"));
				return InteractionResult.SUCCESS;
			}

			// Right-clicking a moored post without a pending Lead unties lines attached to that post
			if (held.isEmpty() || held.is(Items.SHEARS) || player.isShiftKeyDown()) {
				int removed = mgr.removeMooringsNearPost(serverLevel, pos.getX() + 0.5f, pos.getY() + 0.5f, pos.getZ() + 0.5f);
				if (removed > 0) {
					serverLevel.playSound(null, pos, SoundEvents.LEAD_UNTIED, SoundSource.BLOCKS, 1.0f, 1.0f);
					if (!player.getAbilities().instabuild) {
						serverLevel.addFreshEntity(new ItemEntity(serverLevel, pos.getX() + 0.5, pos.getY() + 0.8, pos.getZ() + 0.5, new ItemStack(Items.LEAD, removed)));
					}
					player.sendOverlayMessage(Component.literal("Untied " + removed + " mooring line(s)"));
					return InteractionResult.SUCCESS;
				}
			}

			return InteractionResult.PASS;
		});
	}

	public static boolean handleVesselLeadInteract(
		ServerLevel level,
		Player player,
		ItemStack held,
		PhysicsVesselEntity vessel,
		short lx,
		short ly,
		short lz
	) {
		PhysicsWorldManager mgr = PhysicsWorldManager.get(level.getServer());
		if (mgr == null) {
			return false;
		}
		PendingPost post = PENDING_POST.remove(player.getUUID());
		if (post != null) {
			Vector3f hullWorld = new Vector3f(
				lx - vessel.getComLocal().x,
				ly - vessel.getComLocal().y,
				lz - vessel.getComLocal().z
			).rotate(vessel.getRotation()).add((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
			double dist = Math.sqrt(
				Math.pow(hullWorld.x - post.postX(), 2)
					+ Math.pow(hullWorld.y - post.postY(), 2)
					+ Math.pow(hullWorld.z - post.postZ(), 2)
			);
			if (dist > MAX_LINE_RANGE) {
				player.sendOverlayMessage(Component.literal("Vessel too far from mooring post (> 36 blocks)"));
				return true;
			}
			float restLen = (float) Math.max(2.5, dist + 1.2);
			mgr.addDockMooring(level, vessel, lx, ly, lz, post.postX(), post.postY(), post.postZ(), restLen);
			if (!player.getAbilities().instabuild) {
				held.shrink(1);
			}
			level.playSound(null, vessel.getX(), vessel.getY(), vessel.getZ(), SoundEvents.LEAD_TIED, SoundSource.PLAYERS, 1.0f, 1.0f);
			player.sendOverlayMessage(Component.literal("Moored vessel to dock post"));
			com.mcphy.McPhyMod.awardAdvancement(player, "moor_vessel", "moored_vessel");
			return true;
		}
		PendingAttachment pending = PENDING.get(player.getUUID());
		if (pending != null && !pending.vesselUuid().equals(vessel.getUUID())) {
			if (!(level.getEntity(pending.entityId()) instanceof PhysicsVesselEntity other)) {
				PENDING.remove(player.getUUID());
				return false;
			}
			Vector3f pA = new Vector3f(
				pending.lx() - other.getComLocal().x,
				pending.ly() - other.getComLocal().y,
				pending.lz() - other.getComLocal().z
			).rotate(other.getRotation()).add((float) other.getX(), (float) other.getY(), (float) other.getZ());

			Vector3f pB = new Vector3f(
				lx - vessel.getComLocal().x,
				ly - vessel.getComLocal().y,
				lz - vessel.getComLocal().z
			).rotate(vessel.getRotation()).add((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());

			double dist = pA.distance(pB);
			if (dist > MAX_LINE_RANGE) {
				player.sendOverlayMessage(Component.literal("Vessels too far apart for tow line (> 36 blocks)"));
				return true;
			}

			float restLen = (float) Math.max(3.0, dist + 1.5);
			mgr.addTowLine(level, other, pending.lx(), pending.ly(), pending.lz(), vessel, lx, ly, lz, restLen);
			PENDING.remove(player.getUUID());
			if (!player.getAbilities().instabuild) {
				held.shrink(1);
			}
			level.playSound(null, vessel.getX(), vessel.getY(), vessel.getZ(), SoundEvents.LEAD_TIED, SoundSource.PLAYERS, 1.0f, 1.0f);
			player.sendOverlayMessage(Component.literal("Tow line connected between vessels"));
			com.mcphy.McPhyMod.awardAdvancement(player, "moor_vessel", "moored_vessel");
			return true;
		}

		PENDING.put(player.getUUID(), new PendingAttachment(
			vessel.getUUID(), vessel.getId(), vessel.getBodyId(),
			lx, ly, lz, vessel.getX(), vessel.getY(), vessel.getZ()
		));
		level.playSound(null, vessel.getX(), vessel.getY(), vessel.getZ(), SoundEvents.LEAD_TIED, SoundSource.PLAYERS, 0.7f, 1.2f);
		player.sendOverlayMessage(Component.literal("Lead attached — click a fence/post to moor, or another ship to tow"));
		return true;
	}

	public static void clearIfNotHoldingLead(Player player) {
		if ((PENDING.containsKey(player.getUUID()) || PENDING_POST.containsKey(player.getUUID()))
			&& !player.getMainHandItem().is(Items.LEAD)
			&& !player.getOffhandItem().is(Items.LEAD)) {
			PENDING.remove(player.getUUID());
			PENDING_POST.remove(player.getUUID());
			player.sendOverlayMessage(Component.literal("Mooring cancelled"));
		}
	}

	private static boolean isMooringPost(BlockState state) {
		return state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS) || state.is(Blocks.IRON_CHAIN);
	}
}
