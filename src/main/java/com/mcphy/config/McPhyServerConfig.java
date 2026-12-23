package com.mcphy.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Server-side simulation tuning config stored at {@code config/mc-phy-server.properties}.
 * Controls weather simulation richness and thread defaults without changing client render LOD.
 */
public final class McPhyServerConfig {
	private static final Logger LOGGER = LoggerFactory.getLogger("mc-phy-config");
	private static final String FILE_NAME = "mc-phy-server.properties";

	public final int weatherMaxCells;
	public final float weatherSpawnCooldownScale;
	public final float weatherCycloneCooldownSec;
	public final float weatherStorminessBias;
	public final float weatherIntensityScale;
	public final float weatherWindScale;

	private McPhyServerConfig(
		int weatherMaxCells,
		float weatherSpawnCooldownScale,
		float weatherCycloneCooldownSec,
		float weatherStorminessBias,
		float weatherIntensityScale,
		float weatherWindScale
	) {
		this.weatherMaxCells = weatherMaxCells;
		this.weatherSpawnCooldownScale = weatherSpawnCooldownScale;
		this.weatherCycloneCooldownSec = weatherCycloneCooldownSec;
		this.weatherStorminessBias = weatherStorminessBias;
		this.weatherIntensityScale = weatherIntensityScale;
		this.weatherWindScale = weatherWindScale;
	}

	public static McPhyServerConfig load() {
		Path path = FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
		Properties props = new Properties();
		if (Files.exists(path)) {
			try (InputStream in = Files.newInputStream(path)) {
				props.load(in);
			} catch (IOException e) {
				LOGGER.warn("Failed to read {}: {}; using defaults", path, e.getMessage());
			}
		}

		int maxCells = clampInt(parseInt(props.getProperty("weather.max_cells"), 12), 2, 48);
		float spawnScale = clampFloat(parseFloat(props.getProperty("weather.spawn_cooldown_scale"), 0.85f), 0.1f, 4.0f);
		float cycCd = clampFloat(parseFloat(props.getProperty("weather.cyclone_cooldown_sec"), 180.0f), 15.0f, 1200.0f);
		float stormBias = clampFloat(parseFloat(props.getProperty("weather.storminess_bias"), 0.10f), -0.5f, 0.8f);
		float intensityScale = clampFloat(parseFloat(props.getProperty("weather.intensity_scale"), 1.0f), 0.25f, 2.5f);
		float windScale = clampFloat(parseFloat(props.getProperty("weather.wind_scale"), 1.0f), 0.25f, 2.5f);

		if (!Files.exists(path)) {
			props.setProperty("weather.max_cells", String.valueOf(maxCells));
			props.setProperty("weather.spawn_cooldown_scale", String.valueOf(spawnScale));
			props.setProperty("weather.cyclone_cooldown_sec", String.valueOf(cycCd));
			props.setProperty("weather.storminess_bias", String.valueOf(stormBias));
			props.setProperty("weather.intensity_scale", String.valueOf(intensityScale));
			props.setProperty("weather.wind_scale", String.valueOf(windScale));
			try {
				Files.createDirectories(path.getParent());
				try (OutputStream out = Files.newOutputStream(path)) {
					props.store(out, "MC-Phy server-side simulation config (client render LOD is unaffected).\n"
						+ "Set env var MCPHY_THREADS=<N> before launch to override Rust worker pool size.");
				}
			} catch (IOException e) {
				LOGGER.warn("Failed to write default {}: {}", path, e.getMessage());
			}
		}

		return new McPhyServerConfig(maxCells, spawnScale, cycCd, stormBias, intensityScale, windScale);
	}

	private static int parseInt(String s, int def) {
		if (s == null) return def;
		try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
	}

	private static float parseFloat(String s, float def) {
		if (s == null) return def;
		try { return Float.parseFloat(s.trim()); } catch (NumberFormatException e) { return def; }
	}

	private static int clampInt(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	private static float clampFloat(float v, float lo, float hi) {
		return Math.max(lo, Math.min(hi, v));
	}
}
