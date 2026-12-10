package com.mcphy.client;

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
import net.minecraft.client.renderer.entity.EntityRenderers;
import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.EntityHitResult;

public class McPhyClientMod implements ClientModInitializer {
	private static int vesselMineCooldown = 0;

	@Override
	public void onInitializeClient() {
		EntityRenderers.register(ModEntities.PHYSICS_VESSEL, PhysicsVesselRenderer::new);
		RegionalWaveRenderer.initialize();
		StormCloudRenderer.initialize();
		StormRainRenderer.initialize();
		MooringLineRenderer.initialize();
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

		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			RegionalWaveRenderer.reset();
			DeckCollisionHandler.onClientDisconnect();
		});

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			WeatherClientState.tick();
			WeatherAudioAndParticles.tick(client);
			RegionalWaveRenderer.tickSurfParticles(client);
			if (client.player == null) {
				return;
			}
			DeckCollisionHandler.tickClientPlayer(client.player);
			if (!client.isPaused() && client.gameMode != null && client.options.keyAttack.isDown()
				&& client.hitResult instanceof EntityHitResult ehr
				&& ehr.getEntity() instanceof PhysicsVesselEntity vessel) {
				int interval = client.player.getAbilities().instabuild ? 5 : 2;
				vesselMineCooldown++;
				if (vesselMineCooldown >= interval) {
					client.gameMode.attack(client.player, vessel);
					vesselMineCooldown = 0;
				}
			} else {
				vesselMineCooldown = 0;
			}
		});
	}
}
