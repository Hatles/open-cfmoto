// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto.protocol.carbit

import dev.zanderp.opencfmoto.PxcFrame
import java.io.InputStream
import java.io.OutputStream

/**
 * Encapsulation and utility functions for Carbit / EasyConnect / PXC packets.
 */
object CarbitPacket {

    fun createFrame(cmd: Int, payload: ByteArray = ByteArray(0)): PxcFrame =
        PxcFrame(cmd, payload)

    fun readFrame(input: InputStream): PxcFrame? =
        PxcFrame.read(input)

    fun writeFrame(cmd: Int, payload: ByteArray, output: OutputStream) {
        PxcFrame(cmd, payload).write(output)
    }
}
