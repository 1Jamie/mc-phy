package com.mcphy.client;

import com.mcphy.client.render.DebrisRenderer;
import com.mcphy.client.render.MooringLineRenderer;
import com.mcphy.client.render.PhysicsVesselRenderer;
import com.mcphy.client.render.RegionalWaveRenderer;
import com.mcphy.client.render.StormCloudRenderer;
import com.mcphy.client.render.StormRainRenderer;
import com.mcphy.client.weather.WeatherAudioAndParticles;
import com.mcphy.client.weather.WeatherClientState;
import com.mcphy.client.weather.WeatherHudOverlay;
import com.mcphy.entity.ModEntities;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.McPhyMod;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.DeckCollisionHandler;
import com.mcphy.physics.WaveHeightBridge;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.client.renderer.entity.EntityRenderers;
import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

public class McPhyClientMod implements ClientModInitializer {
	private static int vesselMineCooldown = 0;

	@Override
	public void onInitializeClient() {
		EntityRenderers.register(ModEntities.PHYSICS_VESSEL, PhysicsVesselRenderer::new);
		RegionalWaveRenderer.initialize();
		StormCloudRenderer.initialize();
		StormRainRenderer.initialize();
		MooringLineRenderer.initialize();
		DebrisRenderer.initialize();
		WaveHeightBridge.setClientSampler(RegionalWaveRenderer::sampleWaveHeight);
		HudElementRegistry.attachElementAfter(
			VanillaHudElements.HOTBAR,
			McPhyMod.id("weather_hud"),
			WeatherHudOverlay::render
		);

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.VesselSyncPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> {
				if (context.client().level == null) {
					return;
				}
				Entity entity = context.client().level.getEntity(payload.entityId());
				if (entity instanceof PhysicsVesselEntity vessel) {
					vessel.applyClientSync(payload);
				}
			});
		});

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.RegionalWavePayload.TYPE, (payload, context) -> {
			context.client().execute(() -> RegionalWaveRenderer.update(payload));
		});

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.WeatherSyncPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> WeatherClientState.update(payload));
		});

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.TetherSyncPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> MooringLineRenderer.update(payload));
		});

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.LifelineSyncPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> {
				MooringLineRenderer.updateLifelines(payload);
				DeckCollisionHandler.updateClientLifelines(payload);
			});
		});

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.DebrisSyncPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> DebrisRenderer.update(payload));
		});

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.VesselSignSyncPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> {
				if (context.client().level != null
					&& context.client().level.getEntity(payload.entityId()) instanceof PhysicsVesselEntity vessel) {
					vessel.setClientSignTexts(payload.signs());
				}
			});
		});

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.VesselSignOpenPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> {
				context.client().setScreenAndShow(new VesselSignEditScreen(payload.entityId(), payload.posKey(), payload.lines()));
			});
		});

		ClientPlayNetworking.registerGlobalReceiver(ModPayloads.MapCenterSyncPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> recordMapCenter(payload.mapId(), payload.centerX(), payload.centerZ()));
		});

		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			RegionalWaveRenderer.reset();
			DebrisRenderer.reset();
			MooringLineRenderer.clearLifelines();
			DeckCollisionHandler.onClientDisconnect();
		});

		net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback.EVENT.register((stack, tooltipContext, tooltipType, lines) -> {
			if (stack.is(com.mcphy.block.ModBlocks.PHYSICS_HELM.asItem())) {
				lines.add(net.minecraft.network.chat.Component.literal("§7Right-click to assemble hull (up to 4,096 blocks, ±24 radius)."));
				lines.add(net.minecraft.network.chat.Component.literal("§8Vessel redstone is isolated; use Repeaters for separate engines."));
			} else if (stack.is(com.mcphy.block.ModBlocks.BALLAST_BLOCK.asItem())) {
				lines.add(net.minecraft.network.chat.Component.literal("§7Heavy keel weight — lowers center of mass and reduces roll."));
			} else if (stack.is(com.mcphy.block.ModBlocks.PONTOON_BLOCK.asItem())) {
				lines.add(net.minecraft.network.chat.Component.literal("§7Ultra-light float — great for outriggers and hydroplaning."));
			} else if (stack.is(com.mcphy.block.ModBlocks.LIFT_BALLOON.asItem())) {
				lines.add(net.minecraft.network.chat.Component.literal("§7Redstone-scaled airship lift envelope (heated at power 8+)."));
			} else if (stack.is(com.mcphy.block.ModBlocks.TRIM_BALLAST.asItem())) {
				lines.add(net.minecraft.network.chat.Component.literal("§79-level adjustable weight (right-click or redstone 1–15)."));
			} else if (stack.is(com.mcphy.block.ModBlocks.AERO_ROD.asItem())) {
				lines.add(net.minecraft.network.chat.Component.literal("§7Airship propeller — power with redstone for forward thrust."));
			} else if (stack.is(com.mcphy.block.ModBlocks.ANCHOR_BLOCK.asItem())) {
				lines.add(net.minecraft.network.chat.Component.literal("§7Seabed anchor — drop multiple opposing anchors to reduce drift."));
			}
		});

		UseEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
			if (world.isClientSide() && entity instanceof PhysicsVesselEntity vessel) {
				sendClientVesselRay(player, vessel);
			}
			return InteractionResult.PASS;
		});

		AttackEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
			if (world.isClientSide() && entity instanceof PhysicsVesselEntity vessel) {
				sendClientVesselRay(player, vessel);
			}
			return InteractionResult.PASS;
		});

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			WeatherClientState.tick();
			WeatherAudioAndParticles.tick(client);
			RegionalWaveRenderer.tickSurfParticles(client);
			if (client.player == null) {
				return;
			}
			DeckCollisionHandler.tickClientPlayer(client.player);
			DeckCollisionHandler.tickClientItems(client.level, client.player);
			if (!client.isPaused() && client.gameMode != null && client.options.keyAttack.isDown()
				&& client.hitResult instanceof EntityHitResult ehr
				&& ehr.getEntity() instanceof PhysicsVesselEntity vessel) {
				int interval = client.player.getAbilities().instabuild ? 5 : 4;
				vesselMineCooldown++;
				if (vesselMineCooldown >= interval) {
					sendClientVesselRay(client.player, vessel);
					client.gameMode.attack(client.player, vessel);
					client.player.swing(
						net.minecraft.world.InteractionHand.MAIN_HAND,
						net.minecraft.world.item.component.SwingAnimation.DEFAULT,
						false
					);
					vesselMineCooldown = 0;
				}
			} else {
				vesselMineCooldown = 0;
			}
		});
	}

	private static final java.util.Map<Integer, int[]> MAP_CENTERS = new java.util.concurrent.ConcurrentHashMap<>();

	public static void recordMapCenter(int mapId, int centerX, int centerZ) {
		MAP_CENTERS.put(mapId, new int[]{centerX, centerZ});
	}

	public static int[] getMapCenter(int mapId) {
		return MAP_CENTERS.get(mapId);
	}

	public static void clearMapCenters() {
		MAP_CENTERS.clear();
	}

	private static void sendClientVesselRay(net.minecraft.world.entity.player.Player player, PhysicsVesselEntity vessel) {
		float pt = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
		Quaternionf rot = new Quaternionf();
		vessel.getInterpolatedRotation(pt, rot);
		Quaternionf invRot = new Quaternionf(rot).invert();
		Vec3 eye = player.getEyePosition(pt);
		Vec3 look = player.getLookAngle();
		Vector3f origin = new Vector3f(
			(float) (eye.x - vessel.getInterpolatedX(pt)),
			(float) (eye.y - vessel.getInterpolatedY(pt)),
			(float) (eye.z - vessel.getInterpolatedZ(pt))
		).rotate(invRot).add(vessel.getComLocal());
		Vector3f dir = new Vector3f((float) look.x, (float) look.y, (float) look.z)
			.rotate(invRot)
			.normalize();
		ClientPlayNetworking.send(new ModPayloads.VesselRayPayload(
			vessel.getId(), origin.x, origin.y, origin.z, dir.x, dir.y, dir.z
		));
	}
}
