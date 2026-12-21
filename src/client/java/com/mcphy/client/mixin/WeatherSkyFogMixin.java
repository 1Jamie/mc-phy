package com.mcphy.client.mixin;

import com.mcphy.client.weather.WeatherClientState;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Pulls in environmental fog and darkens the horizon toward approaching high-intensity
 * storm cells so players can visually spot a storm wall from ~300 blocks away.
 */
@Mixin(FogRenderer.class)
public abstract class WeatherSkyFogMixin {
	@Inject(method = "setupFog", at = @At("RETURN"))
	private void mcphy$stormHorizonFog(
		Camera camera,
		int renderDistanceChunks,
		DeltaTracker deltaTracker,
		float darkenWorldAmount,
		ClientLevel level,
		CallbackInfoReturnable<FogData> cir
	) {
		if (!WeatherClientState.hasData() || camera.getFluidInCamera() != FogType.NONE) {
			return;
		}
		FogData fog = cir.getReturnValue();
		if (fog == null) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null) {
			return;
		}

		Vec3 pos = camera.position();
		Vec3 look = mc.player.getLookAngle();
		float rain = WeatherClientState.getNormalizedRain();
		float thunder = WeatherClientState.getNormalizedThunder();
		float horizonStorm = WeatherClientState.getHorizonStormFactor(
			(float) pos.x, (float) pos.z, (float) look.x, (float) look.z
		);
		float doldrums = WeatherClientState.getDoldrumsFactor((float) pos.x, (float) pos.z);
		float eye = WeatherClientState.getCycloneEyeFactor((float) pos.x, (float) pos.z);
		int domKind = WeatherClientState.getDominantCellKind((float) pos.x, (float) pos.z);
		float fogDensity = WeatherClientState.getFogDensity();
		float localTemp = WeatherClientState.getLocalTemp();
		float windSpeed = WeatherClientState.getWindSpeedHoriz();

		// Desert / arid high-wind dust haze blended smoothly across coastlines via aridFactor
		float aridFactor = WeatherClientState.getAridFactor();
		if (aridFactor > 0.02f && localTemp > 1.20f && windSpeed > 7.5f && rain < 0.35f) {
			float dust = Math.min(0.65f, (windSpeed - 7.5f) * 0.08f) * aridFactor;
			float dustScale = Math.max(0.38f, 1.0f - dust * 0.45f);
			fog.environmentalStart *= dustScale;
			fog.environmentalEnd *= dustScale;
			fog.color.set(
				Math.min(1.0f, fog.color.x * (1.0f - 0.15f * aridFactor) + dust * 0.42f),
				Math.min(1.0f, fog.color.y * (1.0f - 0.22f * aridFactor) + dust * 0.30f),
				Math.min(1.0f, fog.color.z * (1.0f - 0.35f * aridFactor) + dust * 0.14f),
				fog.color.w
			);
			if (aridFactor > 0.90f) {
				return;
			}
		}

		// Doldrums: warm, pale humid haze even with zero rain
		if (doldrums > 0.05f && rain < 0.2f && fogDensity < 0.15f) {
			float haze = doldrums * 0.32f;
			fog.environmentalStart *= (1.0f - haze * 0.35f);
			fog.environmentalEnd *= (1.0f - haze * 0.25f);
			fog.color.set(
				Math.min(1.0f, fog.color.x + haze * 0.16f),
				Math.min(1.0f, fog.color.y + haze * 0.14f),
				Math.min(1.0f, fog.color.z + haze * 0.08f),
				fog.color.w
			);
			return;
		}

		float density = Math.min(1.0f, rain * 0.65f + thunder * 0.35f + horizonStorm * 0.45f + eye * 0.30f + fogDensity * 0.55f);
		if (density <= 0.02f) {
			return;
		}

		float distScale = 1.0f - 0.58f * Math.min(1.0f, rain * 0.75f + thunder * 0.35f + fogDensity * 0.60f);
		// In a Cyclone eye, push fog slightly outward while keeping the surrounding eyewall dark
		if (eye > 0.1f) {
			distScale = Math.max(distScale, 0.72f);
		}
		float effectiveScale = Math.max(0.32f, distScale);
		fog.environmentalStart *= effectiveScale;
		fog.environmentalEnd *= effectiveScale;

		float dark = 1.0f - (0.38f * rain + 0.25f * thunder + 0.32f * horizonStorm + 0.22f * eye);
		dark = Math.max(0.26f, dark);
		float flash = WeatherClientState.getSkyFlash() * 0.45f;
		// SquallLine gets a cooler blue-slate shelf-cloud tint; Cyclones stay deep storm-slate
		float blueBias = domKind == 1 ? 0.08f : 0.04f;
		fog.color.set(
			Math.min(1.0f, fog.color.x * dark + flash),
			Math.min(1.0f, fog.color.y * (dark + 0.02f) + flash),
			Math.min(1.0f, fog.color.z * (dark + blueBias) + flash * 1.05f),
			fog.color.w
		);
	}
}
