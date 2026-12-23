package com.mcphy;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;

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
	private static final ThreadMXBean THREAD_MX = ManagementFactory.getThreadMXBean();
	private static final boolean CPU_TIME_SUPPORTED = initCpuTimeSupported();
	private static int srvCount = 0;
	private static long srvTotalNs, srvBedNs, srvTerrainNs, srvSimNs, srvDeckNs, srvBroadcastNs;
	private static long srvMainCpuNs, srvSimCpuNs;
	private static long srvMaxNs;
	private static final long[] srvTotalSamples = new long[SERVER_WINDOW];
	private static final long[] srvSimSamples = new long[SERVER_WINDOW];
	private static final long[] srvSortScratch = new long[SERVER_WINDOW];
	private static long vslCalls = 0L;
	private static long vslFurnNs, vslBrewNs, vslCampNs, vslLogiNs, vslCropNs;
	private static long vslBtnNs, vslPltNs, vslDayNs, vslPrtNs, vslSeaNs;

	private static boolean initCpuTimeSupported() {
		try {
			if (THREAD_MX.isThreadCpuTimeSupported()) {
				if (!THREAD_MX.isThreadCpuTimeEnabled()) {
					THREAD_MX.setThreadCpuTimeEnabled(true);
				}
				return THREAD_MX.isCurrentThreadCpuTimeSupported();
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	public static long currentThreadCpuNs() {
		return (enabled && CPU_TIME_SUPPORTED) ? THREAD_MX.getCurrentThreadCpuTime() : -1L;
	}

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
		srvMainCpuNs = srvSimCpuNs = 0L;
		vslCalls = 0L;
		vslFurnNs = vslBrewNs = vslCampNs = vslLogiNs = vslCropNs = 0L;
		vslBtnNs = vslPltNs = vslDayNs = vslPrtNs = vslSeaNs = 0L;
		cliWaveCount = 0;
		cliWaveTotalNs = cliWaveMaxNs = 0L;
		cliVesselCount = 0;
		cliVesselTotalNs = cliVesselMaxNs = 0L;
		cliCloudCount = 0;
		cliCloudTotalNs = cliCloudMaxNs = 0L;
		cliRainCount = 0;
		cliRainTotalNs = cliRainMaxNs = 0L;
	}

	public static void recordVesselTick(
		long furnNs, long brewNs, long campNs, long logiNs, long cropNs,
		long btnNs, long pltNs, long dayNs, long prtNs, long seaNs
	) {
		if (!enabled) {
			return;
		}
		vslCalls++;
		vslFurnNs += furnNs;
		vslBrewNs += brewNs;
		vslCampNs += campNs;
		vslLogiNs += logiNs;
		vslCropNs += cropNs;
		vslBtnNs += btnNs;
		vslPltNs += pltNs;
		vslDayNs += dayNs;
		vslPrtNs += prtNs;
		vslSeaNs += seaNs;
	}

	public static boolean shouldFlushServerNext() {
		return enabled && (srvCount + 1) >= SERVER_WINDOW;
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
		recordServer(totalNs, bedNs, terrainNs, simNs, broadcastNs, deckNs, -1L, -1L, vesselCount, null);
	}

	public static void recordServer(
		long totalNs,
		long bedNs,
		long terrainNs,
		long simNs,
		long broadcastNs,
		long deckNs,
		long mainCpuNs,
		long simCpuNs,
		int vesselCount,
		long[] rustTimings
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
		if (mainCpuNs >= 0L) {
			srvMainCpuNs += mainCpuNs;
		}
		if (simCpuNs >= 0L) {
			srvSimCpuNs += simCpuNs;
		}
		if (totalNs > srvMaxNs) {
			srvMaxNs = totalNs;
		}
		srvTotalSamples[srvCount] = totalNs;
		srvSimSamples[srvCount] = simNs;
		srvCount++;
		if (srvCount >= SERVER_WINDOW) {
			double inv = 1.0 / (srvCount * 1_000_000.0);
			double invMs = 1.0 / 1_000_000.0;
			System.arraycopy(srvTotalSamples, 0, srvSortScratch, 0, srvCount);
			Arrays.sort(srvSortScratch, 0, srvCount);
			double tP50 = srvSortScratch[percentileIdx(srvCount, 0.50)] * invMs;
			double tP95 = srvSortScratch[percentileIdx(srvCount, 0.95)] * invMs;
			double tP99 = srvSortScratch[percentileIdx(srvCount, 0.99)] * invMs;

			System.arraycopy(srvSimSamples, 0, srvSortScratch, 0, srvCount);
			Arrays.sort(srvSortScratch, 0, srvCount);
			double sP50 = srvSortScratch[percentileIdx(srvCount, 0.50)] * invMs;
			double sP95 = srvSortScratch[percentileIdx(srvCount, 0.95)] * invMs;
			double sP99 = srvSortScratch[percentileIdx(srvCount, 0.99)] * invMs;

			String rustSuffix = "";
			if (rustTimings != null && rustTimings.length >= 7 && rustTimings[6] > 0L) {
				double rInv = 1.0 / (rustTimings[6] * 1_000_000.0);
				rustSuffix = String.format(
					" | rust(%df): wx=%.2f rw=%.2f fl=%.2f te=%.2f rp=%.2f cd=%.2f",
					rustTimings[6],
					rustTimings[0] * rInv, rustTimings[1] * rInv, rustTimings[2] * rInv,
					rustTimings[3] * rInv, rustTimings[4] * rInv, rustTimings[5] * rInv
				);
			}

			LOGGER.info(
				String.format(
					"[mc-phy-perf][server %dt, vessels=%d] tick avg=%.2fms (p50=%.2f p95=%.2f p99=%.2f max=%.2f cpu=%.2f) | sim avg=%.2fms (p50=%.2f p95=%.2f p99=%.2f cpu=%.2f) | bed=%.2f terrain=%.2f bcast=%.2f deck=%.2f%s",
					srvCount, vesselCount,
					srvTotalNs * inv, tP50, tP95, tP99, srvMaxNs * invMs, srvMainCpuNs * inv,
					srvSimNs * inv, sP50, sP95, sP99, srvSimCpuNs * inv,
					srvBedNs * inv, srvTerrainNs * inv, srvBroadcastNs * inv, srvDeckNs * inv,
					rustSuffix
				)
			);
			if (vslCalls > 0L) {
				long vSum = vslFurnNs + vslBrewNs + vslCampNs + vslLogiNs + vslCropNs
					+ vslBtnNs + vslPltNs + vslDayNs + vslPrtNs + vslSeaNs;
				LOGGER.info(
					String.format(
						"[mc-phy-perf][vessels %dt, calls=%d] total=%.2fms/t | furn=%.2f brew=%.2f camp=%.2f logi=%.2f crop=%.2f btn=%.2f plt=%.2f day=%.2f prt=%.2f sea=%.2f",
						srvCount, vslCalls, vSum * inv,
						vslFurnNs * inv, vslBrewNs * inv, vslCampNs * inv, vslLogiNs * inv, vslCropNs * inv,
						vslBtnNs * inv, vslPltNs * inv, vslDayNs * inv, vslPrtNs * inv, vslSeaNs * inv
					)
				);
			}
			srvCount = 0;
			srvTotalNs = srvBedNs = srvTerrainNs = srvSimNs = srvDeckNs = srvBroadcastNs = srvMaxNs = 0L;
			srvMainCpuNs = srvSimCpuNs = 0L;
			vslCalls = 0L;
			vslFurnNs = vslBrewNs = vslCampNs = vslLogiNs = vslCropNs = 0L;
			vslBtnNs = vslPltNs = vslDayNs = vslPrtNs = vslSeaNs = 0L;
		}
	}

	private static int percentileIdx(int n, double p) {
		int idx = (int) Math.ceil(p * n) - 1;
		return Math.max(0, Math.min(n - 1, idx));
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
