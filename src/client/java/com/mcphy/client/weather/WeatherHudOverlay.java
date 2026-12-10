package com.mcphy.client.weather;

import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.physics.DeckCollisionHandler;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;

import java.util.List;
import java.util.Locale;

/**
 * Compact nautical/aviation HUD showing Wind, Barometer, and Vessel Telemetry
 * when aboard a vessel or holding a Compass.
 */
public final class WeatherHudOverlay {
	private static final String[] COMPASS_DIRS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

	private WeatherHudOverlay() {
	}

	public static void render(GuiGraphicsExtractor gfx, DeltaTracker deltaTracker) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null || !WeatherClientState.hasData()) {
			return;
		}

		PhysicsVesselEntity aboard = findAboardVessel(mc);
		boolean holdingCompass = mc.player.getMainHandItem().is(Items.COMPASS)
			|| mc.player.getOffhandItem().is(Items.COMPASS);
		if (aboard == null && !holdingCompass) {
			return;
		}

		float wx = WeatherClientState.getWindX();
		float wy = WeatherClientState.getWindY();
		float wz = WeatherClientState.getWindZ();
		float windSpeed = WeatherClientState.getWindSpeedHoriz();
		float windKts = windSpeed * 1.94384f;

		// Meteorological bearing: direction wind is blowing TOWARD (matches sail/balloon drift)
		double angleDeg = Math.toDegrees(Math.atan2(-wx, wz));
		int dirIdx = ((int) Math.round(((angleDeg % 360.0) + 360.0) % 360.0 / 45.0)) & 7;
		String windDirLabel = COMPASS_DIRS[dirIdx];
		String vertArrow = wy > 0.85f ? " \u2191" : (wy < -0.85f ? " \u2193" : "");

		float pressure = WeatherClientState.getPressureHpa();
		float trend = WeatherClientState.getPressureTrend();
		String trendSymbol = trend > 0.45f ? " \u25B2" : (trend < -0.45f ? " \u25BC" : " \u2014");
		int pressureColor = pressure < 995.0f ? 0xFFFF7766 : (pressure < 1005.0f ? 0xFFFFCC66 : 0xFFCCEEFF);

		String line1 = String.format(Locale.ROOT, "Wind: %s %.1f kts%s", windDirLabel, windKts, vertArrow);
		String line2 = String.format(Locale.ROOT, "Baro: %.0f hPa%s", pressure, trendSymbol);
		String line3 = null;
		if (aboard != null) {
			double speedMs = Math.hypot(aboard.getLinVel().x, aboard.getLinVel().z);
			double speedKts = speedMs * 1.94384;
			int relAlt = (int) Math.round(aboard.getY() - aboard.getSeaLevel());
			int floodPct = Math.round(aboard.getFloodFraction() * 100.0f);
			if (floodPct > 1) {
				line3 = String.format(Locale.ROOT, "Ship: %.1f kts | %+dm | Flood %d%%", speedKts, relAlt, floodPct);
			} else {
				line3 = String.format(Locale.ROOT, "Ship: %.1f kts | %+dm", speedKts, relAlt);
			}
		}

		Font font = mc.font;
		int width = Math.max(font.width(line1), font.width(line2));
		if (line3 != null) {
			width = Math.max(width, font.width(line3));
		}
		int lines = line3 != null ? 3 : 2;
		int boxX = 8;
		int boxY = 8;
		int boxW = width + 12;
		int boxH = lines * 11 + 8;

		gfx.fill(boxX, boxY, boxX + boxW, boxY + boxH, 0x88101822);
		gfx.text(font, line1, boxX + 6, boxY + 5, 0xFFE8F4FF, true);
		gfx.text(font, line2, boxX + 6, boxY + 16, pressureColor, true);
		if (line3 != null) {
			gfx.text(font, line3, boxX + 6, boxY + 27, 0xFFB8F0C8, true);
		}
	}

	private static PhysicsVesselEntity findAboardVessel(Minecraft mc) {
		Entity veh = mc.player.getVehicle();
		if (veh instanceof PhysicsVesselEntity v) {
			return v;
		}
		long anchoredBodyId = DeckCollisionHandler.getClientAnchoredBodyId(mc.player);
		if (anchoredBodyId == 0L) {
			return null;
		}
		List<PhysicsVesselEntity> nearby = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new AABB(
				mc.player.getX() - 32.0, mc.player.getY() - 32.0, mc.player.getZ() - 32.0,
				mc.player.getX() + 32.0, mc.player.getY() + 32.0, mc.player.getZ() + 32.0
			)
		);
		for (PhysicsVesselEntity v : nearby) {
			if (v.getBodyId() == anchoredBodyId) {
				return v;
			}
		}
		return null;
	}
}
