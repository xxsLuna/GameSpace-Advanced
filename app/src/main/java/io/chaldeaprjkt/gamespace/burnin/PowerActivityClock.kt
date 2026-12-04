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

/**
 * Fallback user-activity source for the idle timer. The preferred one is the
 * InputManager gesture monitor, but MONITOR_INPUT has not been grantable on
 * module installs so far, and PowerManagerService already tracks the last
 * real user activity (touch/key) and exposes it in its dump. The dump has to
 * come through root: a non-DUMP caller only receives the sanitized dump
 * without the activity lines.
 *
 * The dumped stamp is in the SystemClock.uptimeMillis() domain (deep sleep is
 * not counted) — measured on begonia: while awake it advances 1:1 with wall
 * time and jumps to "now" (uptime base) on any injected touch or key, while
 * elapsedRealtime() sits hours ahead by the accumulated suspend time. The
 * idle timer therefore runs entirely in the uptime domain: comparing this
 * against an elapsedRealtime() stamp would reject every touch as "stale" on
 * any device that has ever suspended.
 */
object PowerActivityClock {

    // Raw stamp and the attention-excluded variant both carry the value;
    // different ROMs print one or the other.
    private val lineRegex =
        Regex("mLastUserActivityTime(?:NoChangeLights)?(?:\\(excludingAttention\\))?=(\\d+)")

    /** @return last user activity as SystemClock.uptimeMillis(), or null. */
    fun lastUserActivityUptime(): Long? =
        RootShell.exec("dumpsys power | grep -m4 mLastUserActivityTime")
            ?.stdout
            ?.let { dump ->
                lineRegex.findAll(dump)
                    .mapNotNull { it.groupValues[1].toLongOrNull() }
                    .maxOrNull()
            }
            ?.takeIf { it > 0 }
}
