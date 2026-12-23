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
		DeckCollisionHandler.ClientLifelineStatus lifeline = DeckCollisionHandler.getLocalPlayerLifeline(mc.player);
		boolean holdingCompass = mc.player.getMainHandItem().is(Items.COMPASS)
			|| mc.player.getOffhandItem().is(Items.COMPASS);
		if (aboard == null && lifeline == null && !holdingCompass) {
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
		if (trend < -1.0f && ((System.currentTimeMillis() / 350L) & 1L) == 0L) {
			pressureColor = 0xFFFF4444;
		}

		float px = (float) mc.player.getX();
		float pz = (float) mc.player.getZ();
		float eye = WeatherClientState.getCycloneEyeFactor(px, pz);
		int domKind = WeatherClientState.getDominantCellKind(px, pz);
		String stormTag = "";
		if (eye > 0.15f) {
			stormTag = " [Eye]";
		} else if (WeatherClientState.getLocalTemp() > 1.20f && windSpeed > 7.5f && WeatherClientState.getLocalRain() < 0.25f
			&& WeatherClientState.getAridFactor() > 0.50f) {
			stormTag = " [Dust]";
		} else {
			stormTag = switch (domKind) {
				case 1 -> " [Squall]";
				case 2 -> " [Cyclone]";
				case 4 -> " [Front]";
				case 5 -> " [Supercell]";
				case 6 -> " [SuperCyc]";
				default -> "";
			};
		}

		String line1 = String.format(Locale.ROOT, "Wind: %s %.1f kts%s", windDirLabel, windKts, vertArrow);
		String line2 = String.format(Locale.ROOT, "Baro: %.0f hPa%s%s", pressure, trendSymbol, stormTag);
		String line3 = null;
		if (aboard != null) {
			double speedMs = Math.hypot(aboard.getLinVel().x, aboard.getLinVel().z);
			double speedKts = speedMs * 1.94384;
			int relAlt = (int) Math.round(aboard.getY() - aboard.getSeaLevel());
			int floodPct = Math.round(aboard.getFloodFraction() * 100.0f);
			int deployedAnchors = 0;
			for (var ve : aboard.getVoxels()) {
				if ((ve.flags() & (com.mcphy.block.PhysicsHelmBlock.FLAG_SHIP_ANCHOR | com.mcphy.block.PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED))
					== (com.mcphy.block.PhysicsHelmBlock.FLAG_SHIP_ANCHOR | com.mcphy.block.PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED)) {
					deployedAnchors++;
				}
			}
			String anchorTag = deployedAnchors > 1 ? " | Anchored (" + deployedAnchors + ")" : (deployedAnchors == 1 ? " | Anchored" : "");
			if (floodPct > 1) {
				line3 = String.format(Locale.ROOT, "Ship: %.1f kts | %+dm | Flood %d%%%s", speedKts, relAlt, floodPct, anchorTag);
			} else {
				line3 = String.format(Locale.ROOT, "Ship: %.1f kts | %+dm%s", speedKts, relAlt, anchorTag);
			}
		}

		String line4 = null;
		int line4Color = 0xFFAAD8FF;
		if (lifeline != null) {
			if (lifeline.reeling()) {
				line4 = String.format(Locale.ROOT, "Lifeline: %.1f / %.1fm [REELING]", lifeline.dist(), lifeline.slackLen());
				line4Color = 0xFFFFEE77;
			} else if (lifeline.taut()) {
				line4 = String.format(Locale.ROOT, "Lifeline: %.1f / %.1fm [TAUT - Jump to reel]", lifeline.dist(), lifeline.slackLen());
				line4Color = lifeline.dist() > 14.0f ? 0xFFFF6655 : 0xFFFFBB55;
			} else {
				line4 = String.format(Locale.ROOT, "Lifeline: %.1f / %.1fm", lifeline.dist(), lifeline.slackLen());
				line4Color = 0xFF99EECC;
			}
		}

		Font font = mc.font;
		int width = Math.max(font.width(line1), font.width(line2));
		if (line3 != null) {
			width = Math.max(width, font.width(line3));
		}
		if (line4 != null) {
			width = Math.max(width, font.width(line4));
		}
		int lines = 2 + (line3 != null ? 1 : 0) + (line4 != null ? 1 : 0);
		int boxX = 8;
		int boxY = 8;
		int boxW = width + 12;
		int boxH = lines * 11 + 8;

		gfx.fill(boxX, boxY, boxX + boxW, boxY + boxH, 0x88101822);
		gfx.text(font, line1, boxX + 6, boxY + 5, 0xFFE8F4FF, true);
		gfx.text(font, line2, boxX + 6, boxY + 16, pressureColor, true);
		int nextY = boxY + 27;
		if (line3 != null) {
			gfx.text(font, line3, boxX + 6, nextY, 0xFFB8F0C8, true);
			nextY += 11;
		}
		if (line4 != null) {
			gfx.text(font, line4, boxX + 6, nextY, line4Color, true);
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
