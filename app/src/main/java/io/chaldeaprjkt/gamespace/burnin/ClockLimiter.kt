/*
 * Copyright (C) 2026 GameSpace BurnIn Guard contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.chaldeaprjkt.gamespace.burnin

import android.util.Log

/**
 * AP (CPU/GPU) power saving: lowers the frequency ceilings of all cpufreq
 * policies and of any discoverable GPU frequency node while the guard is
 * active, then restores exactly what was changed on release.
 *
 * CPU:   /sys/devices/system/cpu/cpufreq/policyN/scaling_max_freq
 *        (cpuN/cpufreq/... only when no policy nodes exist: they are the same
 *        files on shared-frequency clusters and would only duplicate the work)
 * GPU:   /sys/class/devfreq/...gpu.../max_freq (Qualcomm),
 *        /sys/kernel/gpu/gpu_max_clock (MTK),
 *        /sys/class/kgsl/kgsl-3d0/max_gpuclk (older Qualcomm)
 *
 * Three practical problems are handled:
 *  - Floor rejection: a target below the cluster's hardware floor (20% of a
 *    2 GHz cluster is below the 500/774 MHz MTK floors) is rejected with
 *    EINVAL, so the target is clamped to the node's current scaling_min_freq
 *    (or the GPU's gpu_min_clock).
 *  - Vendor reverts: MTK PowerHal pushes scaling_max_freq back to the maximum
 *    while a game is in the foreground, so every write is verified with a
 *    read-back.
 *  - MTK PPM fallback: when a verified write was reverted and the MediaTek
 *    PPM interface exists, the cap is applied through
 *    /proc/ppm/policy/hard_userlimit_max_cpu_freq. That interface takes the
 *    cluster id plus an exact DVFS-table frequency and survives PowerHal.
 *
 * Nodes that refuse a write (read-only or unsupported) are skipped silently.
 */
class ClockLimiter {

    /** One applied change with the way to undo exactly that one. */
    private interface Undo {
        fun restore()
    }

    private class SysfsUndo(private val path: String, private val original: String) : Undo {
        override fun restore() {
            RootShell.writeNode(path, original)
        }
    }

    /** Clears a hard_userlimit cluster cap (default state is "no cap"). */
    private class PpmUndo(private val cluster: Int) : Undo {
        override fun restore() {
            RootShell.exec("echo \"$cluster -1\" > $PPM_FILE")
        }
    }

    private val changes = mutableListOf<Undo>()

    // Enumeration goes through root: app domains are SELinux-restricted on
    // parts of sysfs (and the sysfs layout differs wildly between vendors),
    // so a root-side glob is the only portable probe.
    private fun glob(patterns: List<String>): List<String> =
        RootShell.exec("ls -1 ${patterns.joinToString(" ")} 2>/dev/null")
            ?.stdout?.lines()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it.startsWith("/") }
            .orEmpty()

    private fun cpuNodes(): List<String> =
        glob(
            listOf(
                "/sys/devices/system/cpu/cpufreq/policy*/scaling_max_freq",
            )
        ).distinct().ifEmpty {
            glob(listOf("/sys/devices/system/cpu/cpu[0-9]*/cpufreq/scaling_max_freq")).distinct()
        }

    private fun gpuNodes(): List<String> =
        glob(
            listOf(
                "/sys/class/devfreq/*gpu*/max_freq",
                "/sys/class/devfreq/*kgsl*/max_gpuclk",
                "/sys/kernel/gpu/gpu_max_clock",
                "/sys/class/kgsl/kgsl-3d0/max_gpuclk",
            )
        ).distinct()

    /**
     * The hardware maximum behind a scaling_max_freq node: cpuinfo_max_freq of
     * one of its CPUs (per-cpu nodes keep it next door, policy nodes via
     * affected_cpus). Null for nodes without one (GPU knobs) — callers fall
     * back to the node's current value.
     */
    private fun hardwareCeiling(path: String): Long? {
        val dir = path.substringBeforeLast('/')
        RootShell.readNode("$dir/cpuinfo_max_freq")?.trim()?.toLongOrNull()
            ?.let { return it }
        val cpu = RootShell.readNode("$dir/affected_cpus")
            ?.trim()?.split(Regex("\\s+"))?.firstOrNull() ?: return null
        return RootShell.exec("cat /sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq 2>/dev/null")
            ?.stdout?.trim()?.toLongOrNull()
    }

    /** Maps policyN (ascending) to a PPM cluster id; PPM numbers clusters, not policies. */
    private fun ppmCluster(path: String): Int? {
        val match = Regex("policy(\\d+)").find(path) ?: return null
        val policies = glob(listOf("/sys/devices/system/cpu/cpufreq/policy*/scaling_max_freq"))
            .distinct()
            .sortedBy { Regex("policy(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
        val index = policies.indexOf(path)
        return index.takeIf { it >= 0 }
    }

    private fun ppmAvailable(): Boolean =
        glob(listOf(PPM_FILE)).isNotEmpty()

    /** Smallest table frequency that still caps at or above [target] (PPM takes exact values). */
    private fun tableFrequency(policyDir: String, target: Long): Long? {
        val values = RootShell.readNode("$policyDir/scaling_available_frequencies")
            ?.split(Regex("\\s+"))
            ?.mapNotNull { it.toLongOrNull() }
            .orEmpty()
        return values.filter { it >= target }.minOrNull()
            ?: values.filter { it <= target }.maxOrNull()
    }

    /**
     * Caps every discovered clock node at [percent] of its hardware maximum.
     * Blocking: call on an IO thread.
     */
    fun limit(percent: Int) {
        val pct = percent.coerceIn(20, 100)
        val ppmReady = ppmAvailable()
        (cpuNodes() + gpuNodes()).forEach { path ->
            val current = RootShell.readNode(path)?.trim()?.toLongOrNull() ?: return@forEach
            // Percent is always of the hardware maximum: if a previous guard
            // died before restoring (or any other cap is in effect), the node
            // does not read the true maximum, and capping 50% of a stale floor
            // both restores a floor later and defeats the setting outright.
            val ceiling = hardwareCeiling(path) ?: current
            val dir = path.substringBeforeLast('/')
            // The vendor floor: writing below it fails with EINVAL. CPU policies
            // expose scaling_min_freq, MTK GPU nodes gpu_min_clock (same unit).
            val floor = RootShell.readNode("$dir/scaling_min_freq")?.trim()?.toLongOrNull()
                ?: RootShell.readNode("$dir/gpu_min_clock")?.trim()?.toLongOrNull()
                ?: 1
            val target = (ceiling * pct / 100).coerceAtLeast(floor)

            RootShell.writeNode(path, target.toString())
            val readBack = RootShell.readNode(path)?.trim()?.toLongOrNull()
            if (readBack != null && readBack != current) {
                changes += SysfsUndo(path, current.toString())
                return@forEach
            }

            // Reverted by a vendor power HAL (or rejected): try the MTK PPM
            // hard user limit, which PowerHal itself must respect.
            val cluster = ppmCluster(path)
            if (ppmReady && cluster != null) {
                val table = tableFrequency(dir, target)
                if (table != null &&
                    RootShell.exec("echo \"$cluster $table\" > $PPM_FILE")?.exitCode == 0 &&
                    RootShell.readNode(path)?.trim()?.toLongOrNull() == table
                ) {
                    changes += PpmUndo(cluster)
                    Log.i(TAG, "$path capped to $table via PPM cluster $cluster")
                    return@forEach
                }
            }
            Log.w(TAG, "write failed for $path (target $target, still $current)")
        }
    }

    /** Restores everything [limit] actually changed (blocking, IO thread). */
    fun restore() {
        changes.forEach { runCatching { it.restore() } }
        changes.clear()
    }

    /**
     * Orphan recovery for a dead process: the in-memory undo list is gone, so
     * frequency policies still sitting below their cluster's hardware maximum
     * can only be leftovers of a guard that never released (measured on
     * begonia: force-stop mid-guard left policy0 at 500 MHz and policy6 at
     * 774 MHz). Push each policy back to cpuinfo_max_freq — a no-op while
     * nothing is capped. GPU nodes are only ever written on devices that
     * accept it (not begonia-class MTK); a lost GPU cap there waits for the
     * next clean release, same as before.
     */
    fun recoverCaps() {
        val script =
            "i=0; for p in \$(ls -d /sys/devices/system/cpu/cpufreq/policy* 2>/dev/null | sort -V); do " +
            "c=\$(cut -d' ' -f1 \$p/affected_cpus 2>/dev/null); " +
            "m=\$(cat /sys/devices/system/cpu/cpu\$c/cpufreq/cpuinfo_max_freq 2>/dev/null); " +
            "n=\$(cat \$p/scaling_max_freq 2>/dev/null); " +
            "[ -n \"\$m\" ] && [ -n \"\$n\" ] && [ \"\$n\" != \"\$m\" ] && echo \$m > \$p/scaling_max_freq && echo \"\$p:\$n->\$m\"; " +
            "i=\$((i+1)); done; " +
            // A sysfs-only reset is not enough on MTK: caps that survived there
            // went through the PPM user limit, and PowerHal re-asserts those.
            "if [ -f $PPM_FILE ]; then j=0; while [ \$j -lt \$i ]; do echo \"\$j -1\" > $PPM_FILE; j=\$((j+1)); done; echo ppm-cleared:\$i; fi"
        RootShell.exec(script)?.stdout?.takeIf { it.isNotBlank() }?.let {
            Log.i(TAG, "orphaned cpu caps reset: ${it.trim()}")
        }
    }

    companion object {
        private const val TAG = "GameSpaceClocks"
        private const val PPM_FILE = "/proc/ppm/policy/hard_userlimit_max_cpu_freq"
    }
}
