package com.mcphy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lightweight, zero-allocation rolling nanosecond profiler toggled via `/mcphy perf on|off`.
 * Default is off; when enabled, logs one compact summary every 200 server ticks / 300 client frames.
 */
public final class PerfProfiler {
	private static final Logger LOGGER = LoggerFactory.getLogger("mc-phy-perf");
	private static volatile boolean enabled = false;
	private static volatile boolean debugOutlineEnabled = false;

	private static final int SERVER_WINDOW = 200;
	private static int srvCount = 0;
	private static long srvTotalNs, srvBedNs, srvTerrainNs, srvSimNs, srvDeckNs, srvBroadcastNs;
	private static long srvMaxNs;

	private static final int CLIENT_WINDOW = 300;
	private static int cliWaveCount = 0;
	private static long cliWaveTotalNs, cliWaveMaxNs;
	private static long cliWavePrepNs, cliWaveStokesNs, cliWaveFineNs, cliWaveFarNs;
	private static int cliVesselCount = 0;
	private static long cliVesselTotalNs, cliVesselMaxNs;
	private static int cliCloudCount = 0;
	private static long cliCloudTotalNs, cliCloudMaxNs;
	private static int cliRainCount = 0;
	private static long cliRainTotalNs, cliRainMaxNs;

	private PerfProfiler() {
	}

	public static boolean isEnabled() {
		return enabled;
	}

	public static void setEnabled(boolean enable) {
		enabled = enable;
		reset();
	}

	public static boolean isDebugOutlineEnabled() {
		return debugOutlineEnabled;
	}

	public static void setDebugOutlineEnabled(boolean enable) {
		debugOutlineEnabled = enable;
	}

	public static void reset() {
		srvCount = 0;
		srvTotalNs = srvBedNs = srvTerrainNs = srvSimNs = srvDeckNs = srvBroadcastNs = srvMaxNs = 0L;
		cliWaveCount = 0;
		cliWaveTotalNs = cliWaveMaxNs = 0L;
		cliVesselCount = 0;
		cliVesselTotalNs = cliVesselMaxNs = 0L;
		cliCloudCount = 0;
		cliCloudTotalNs = cliCloudMaxNs = 0L;
		cliRainCount = 0;
		cliRainTotalNs = cliRainMaxNs = 0L;
	}

	public static void recordServer(
		long totalNs,
		long bedNs,
		long terrainNs,
		long simNs,
		long broadcastNs,
		long deckNs,
		int vesselCount
	) {
		if (!enabled) {
			return;
		}
		srvTotalNs += totalNs;
		srvBedNs += bedNs;
		srvTerrainNs += terrainNs;
		srvSimNs += simNs;
		srvBroadcastNs += broadcastNs;
		srvDeckNs += deckNs;
		if (totalNs > srvMaxNs) {
			srvMaxNs = totalNs;
		}
		srvCount++;
		if (srvCount >= SERVER_WINDOW) {
			double inv = 1.0 / (srvCount * 1_000_000.0);
			LOGGER.info(
				String.format(
					"[mc-phy-perf][server %dt, vessels=%d] avg=%.2fms (max=%.2fms) | bed=%.2f terrain=%.2f sim=%.2f bcast=%.2f deck=%.2f",
					srvCount, vesselCount,
					srvTotalNs * inv, srvMaxNs / 1_000_000.0,
					srvBedNs * inv, srvTerrainNs * inv, srvSimNs * inv, srvBroadcastNs * inv, srvDeckNs * inv
				)
			);
			srvCount = 0;
			srvTotalNs = srvBedNs = srvTerrainNs = srvSimNs = srvDeckNs = srvBroadcastNs = srvMaxNs = 0L;
		}
	}

	public static void recordWave(long ns) {
		recordWave(ns, 0L, 0L, 0L, 0L);
	}

	public static void recordWave(long ns, long prepNs, long stokesNs, long fineNs, long farNs) {
		if (!enabled) {
			return;
		}
		cliWaveTotalNs += ns;
		cliWavePrepNs += prepNs;
		cliWaveStokesNs += stokesNs;
		cliWaveFineNs += fineNs;
		cliWaveFarNs += farNs;
		if (ns > cliWaveMaxNs) {
			cliWaveMaxNs = ns;
		}
		cliWaveCount++;
		maybeFlushClient();
	}

	public static void recordVessel(long ns) {
		if (!enabled) {
			return;
		}
		cliVesselTotalNs += ns;
		if (ns > cliVesselMaxNs) {
			cliVesselMaxNs = ns;
		}
		cliVesselCount++;
	}

	public static void recordCloud(long ns) {
		if (!enabled) {
			return;
		}
		cliCloudTotalNs += ns;
		if (ns > cliCloudMaxNs) {
			cliCloudMaxNs = ns;
		}
		cliCloudCount++;
	}

	public static void recordRain(long ns) {
		if (!enabled) {
			return;
		}
		cliRainTotalNs += ns;
		if (ns > cliRainMaxNs) {
			cliRainMaxNs = ns;
		}
		cliRainCount++;
	}

	private static void maybeFlushClient() {
		if (cliWaveCount < CLIENT_WINDOW) {
			return;
		}
		double waveAvg = cliWaveTotalNs / (cliWaveCount * 1_000_000.0);
		double waveMax = cliWaveMaxNs / 1_000_000.0;
		double wavePrep = cliWavePrepNs / (cliWaveCount * 1_000_000.0);
		double waveStokes = cliWaveStokesNs / (cliWaveCount * 1_000_000.0);
		double waveFine = cliWaveFineNs / (cliWaveCount * 1_000_000.0);
		double waveFar = cliWaveFarNs / (cliWaveCount * 1_000_000.0);
		double vesselAvg = cliVesselCount > 0 ? cliVesselTotalNs / (cliWaveCount * 1_000_000.0) : 0.0;
		double vesselMax = cliVesselMaxNs / 1_000_000.0;
		double cloudAvg = cliCloudCount > 0 ? cliCloudTotalNs / (cliCloudCount * 1_000_000.0) : 0.0;
		double cloudMax = cliCloudMaxNs / 1_000_000.0;
		double rainAvg = cliRainCount > 0 ? cliRainTotalNs / (cliRainCount * 1_000_000.0) : 0.0;
		double rainMax = cliRainMaxNs / 1_000_000.0;

		LOGGER.info(
			String.format(
				"[mc-phy-perf][client %df] wave=%.2fms(max=%.2f | prep=%.2f stokes=%.2f fine=%.2f far=%.2f) | vessels=%.2fms/f(calls=%d,max=%.2f) | clouds=%.2fms(max=%.2f) | rain=%.2fms(max=%.2f)",
				cliWaveCount, waveAvg, waveMax, wavePrep, waveStokes, waveFine, waveFar, vesselAvg, cliVesselCount, vesselMax, cloudAvg, cloudMax, rainAvg, rainMax
			)
		);

		cliWaveCount = 0;
		cliWaveTotalNs = cliWaveMaxNs = 0L;
		cliWavePrepNs = cliWaveStokesNs = cliWaveFineNs = cliWaveFarNs = 0L;
		cliVesselCount = 0;
		cliVesselTotalNs = cliVesselMaxNs = 0L;
		cliCloudCount = 0;
		cliCloudTotalNs = cliCloudMaxNs = 0L;
		cliRainCount = 0;
		cliRainTotalNs = cliRainMaxNs = 0L;
	}
}
