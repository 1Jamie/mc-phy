package com.mcphy.client.mixin;

import com.mcphy.client.weather.WeatherAudioAndParticles;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Muffles all SoundSource.WEATHER audio (both vanilla tickRain and MC-Phy storm audio)
 * when the player is below deck inside a vessel compartment, and muffles further when
 * overhead hatches/doors are closed.
 */
@Mixin(SoundManager.class)
public abstract class WeatherSoundMuffleMixin {
	@ModifyVariable(
		method = "play(Lnet/minecraft/client/resources/sounds/SoundInstance;)Lnet/minecraft/client/sounds/SoundEngine$PlayResult;",
		at = @At("HEAD"),
		argsOnly = true
	)
	private SoundInstance mcphy$muffleWeatherInCabin(SoundInstance sound) {
		if (sound == null) {
			return null;
		}
		float muffleVol = WeatherAudioAndParticles.getCachedMuffleVol();
		if (muffleVol >= 0.99f) {
			return sound;
		}
		boolean isWeather = sound.getSource() == SoundSource.WEATHER
			|| sound.getIdentifier().equals(SoundEvents.ELYTRA_FLYING.location());
		if (!isWeather) {
			return sound;
		}
		float mufflePitch = WeatherAudioAndParticles.getCachedMufflePitch();
		boolean sealed = WeatherAudioAndParticles.isCachedSealedCabin();
		if (sealed && sound.getIdentifier().equals(SoundEvents.WEATHER_RAIN.location())) {
			sound = new SimpleSoundInstance(
				SoundEvents.WEATHER_RAIN_ABOVE.location(),
				sound.getSource(),
				1.0f,
				1.0f,
				SoundInstance.createUnseededRandom(),
				sound.isLooping(),
				sound.getDelay(),
				sound.getAttenuation(),
				sound.getX(),
				sound.getY(),
				sound.getZ(),
				sound.isRelative()
			);
		}
		return new MuffledSoundInstance(sound, muffleVol, mufflePitch);
	}

	private static final class MuffledSoundInstance implements SoundInstance {
		private final SoundInstance delegate;
		private final float volScale;
		private final float pitchScale;

		MuffledSoundInstance(SoundInstance delegate, float volScale, float pitchScale) {
			this.delegate = delegate;
			this.volScale = volScale;
			this.pitchScale = pitchScale;
		}

		@Override
		public Identifier getIdentifier() {
			return delegate.getIdentifier();
		}

		@Override
		public WeighedSoundEvents getOrResolve(SoundManager manager) {
			return delegate.getOrResolve(manager);
		}

		@Override
		public Sound getSound() {
			return delegate.getSound();
		}

		@Override
		public WeighedSoundEvents getSoundEvent() {
			return delegate.getSoundEvent();
		}

		@Override
		public SoundSource getSource() {
			return delegate.getSource();
		}

		@Override
		public boolean isLooping() {
			return delegate.isLooping();
		}

		@Override
		public boolean isRelative() {
			return delegate.isRelative();
		}

		@Override
		public int getDelay() {
			return delegate.getDelay();
		}

		@Override
		public float getVolume() {
			return (delegate.getSound() != null ? delegate.getVolume() : 1.0f) * volScale;
		}

		@Override
		public float getPitch() {
			return (delegate.getSound() != null ? delegate.getPitch() : 1.0f) * pitchScale;
		}

		@Override
		public double getX() {
			return delegate.getX();
		}

		@Override
		public double getY() {
			return delegate.getY();
		}

		@Override
		public double getZ() {
			return delegate.getZ();
		}

		@Override
		public Attenuation getAttenuation() {
			return delegate.getAttenuation();
		}

		@Override
		public boolean canStartSilent() {
			return delegate.canStartSilent();
		}

		@Override
		public boolean canPlaySound() {
			return delegate.canPlaySound();
		}
	}
}
