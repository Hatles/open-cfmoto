// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.video

import dev.zanderp.opencfmoto.VideoPipeline
import dev.zanderp.opencfmoto.protocol.DashVideoSink
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bridges encoded H.264 video frames from [VideoPipeline] to any active [DashVideoSink] (ISP + DIP).
 */
class VideoStreamRelay(
    private val pipeline: VideoPipeline,
    private val sink: DashVideoSink,
    private val log: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var relayThread: Thread? = null

    fun start() {
        if (running.getAndSet(true)) return
        log("[VIDEO-RELAY] Starting stream relay to ${sink.engineName}...")

        relayThread = Thread({
            pipeline.onBikeDataStart()
            while (running.get() && sink.isConnected) {
                val frame = try {
                    pipeline.pollFrame(200)
                } catch (_: Exception) {
                    null
                }
                if (frame != null && frame.isNotEmpty()) {
                    sink.sendVideoFrame(frame)
                }
            }
            log("[VIDEO-RELAY] Relay loop terminated")
        }, "VideoStreamRelay").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        relayThread?.interrupt()
        relayThread = null
        log("[VIDEO-RELAY] Stopped stream relay")
    }
}
