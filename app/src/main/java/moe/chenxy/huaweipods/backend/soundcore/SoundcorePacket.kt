package moe.chenxy.huaweipods.backend.soundcore

import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.PodParams

data class SoundcoreInboundPacket(
    val command: Int, // 16-bit command (cmd0 or (cmd1 shl 8))
    val body: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SoundcoreInboundPacket) return false
        return command == other.command && body.contentEquals(other.body)
    }

    override fun hashCode(): Int {
        return 31 * command + body.contentHashCode()
    }
}

sealed interface SoundcoreInboundParseResult {
    data class Packet(val packet: SoundcoreInboundPacket, val consumed: Int) : SoundcoreInboundParseResult
    data class Discard(val count: Int) : SoundcoreInboundParseResult
    data object NeedMore : SoundcoreInboundParseResult
}

data class SoundcoreStateUpdate(
    val battery: BatteryParams,
    val ancMode: NoiseControlMode,
    val ancSubMode: Int? = null,
    val isAdaptiveAnc: Boolean = false,
    val gamingMode: Boolean? = null,
    val wearDetection: Boolean? = null,
    val surroundSound: Boolean? = null,
    val transparencyMode: Int = 0,
    val windNoise: Boolean = true,
    val environmentDetection: Boolean = false,
    val buttonConfig: SoundcoreButtonConfiguration? = null,
)

data class SoundcoreSoundModes(
    val ancMode: NoiseControlMode,
    val ancSubMode: Int? = null,
    val isAdaptive: Boolean = false,
    val transparencyMode: Int = 0,
    val windNoise: Boolean = true,
    val environmentDetection: Boolean = false,
)

object SoundcorePacket {
    val OUTBOUND_HEADER = byteArrayOf(0x08.toByte(), 0xee.toByte(), 0x00, 0x00, 0x00)
    val INBOUND_HEADER = byteArrayOf(0x09.toByte(), 0xff.toByte(), 0x00, 0x00, 0x01)

    const val CMD_REQUEST_STATE = 0x0101 // [0x01, 0x01]
    const val CMD_STATE_UPDATE = 0x0101  // [0x01, 0x01]
    const val CMD_TWS_STATUS = 0x0201    // [0x01, 0x02]
    const val CMD_BATTERY_LEVEL = 0x0301 // [0x01, 0x03]
    const val CMD_BATTERY_CHARGING = 0x0401 // [0x01, 0x04]
    const val CMD_SOUND_MODES_INBOUND = 0x0106 // [0x06, 0x01]
    const val CMD_SET_SOUND_MODES_OUTBOUND = 0x8106 // [0x06, 0x81]
    const val CMD_SET_GAMING_MODE = 0x8510 // [0x10, 0x85]
    const val CMD_SET_WEARING_DETECTION = 0x8101 // [0x01, 0x81]
    const val CMD_SET_SURROUND_SOUND = 0x8602 // [0x02, 0x86]
    const val CMD_SET_LDAC = 0xFF01 // [0x01, 0xFF]
    const val CMD_REQUEST_LDAC_STATE = 0x7F01 // [0x01, 0x7F]
    const val CMD_LDAC_STATE_INBOUND = 0x7F01 // [0x01, 0x7F]
    const val CMD_SET_BUTTON_ACTION = 0x8104 // [0x04, 0x81]
    const val CMD_RESET_BUTTONS = 0x8204 // [0x04, 0x82]
    const val CMD_SET_BUTTON_ENABLED = 0x8304 // [0x04, 0x83]

    fun calculateChecksum(data: ByteArray, offset: Int = 0, length: Int = data.size): Byte {
        var sum = 0
        for (i in offset until (offset + length)) {
            sum = (sum + (data[i].toInt() and 0xFF)) and 0xFF
        }
        return sum.toByte()
    }

    fun buildPacket(command: ByteArray, body: ByteArray = ByteArray(0)): ByteArray {
        val totalLength = OUTBOUND_HEADER.size + command.size + 2 + body.size + 1
        val packet = ByteArray(totalLength)

        System.arraycopy(OUTBOUND_HEADER, 0, packet, 0, OUTBOUND_HEADER.size)
        var pos = OUTBOUND_HEADER.size

        packet[pos++] = command[0]
        packet[pos++] = command[1]

        packet[pos++] = (totalLength and 0xFF).toByte()
        packet[pos++] = ((totalLength shr 8) and 0xFF).toByte()

        if (body.isNotEmpty()) {
            System.arraycopy(body, 0, packet, pos, body.size)
            pos += body.size
        }

        packet[pos] = calculateChecksum(packet, 0, pos)
        return packet
    }

    fun buildRequestStatePacket(): ByteArray {
        return buildPacket(byteArrayOf(0x01, 0x01))
    }

    /**
     * Builds the SetSoundModes packet for Soundcore earbuds (A3947 7-byte body or A3952 6-byte body).
     */
    fun buildSetSoundModesPacket(
        mode: NoiseControlMode,
        subMode: Int? = null,
        isAdaptive: Boolean = false,
        model: SoundcoreModel = SoundcoreModel.A3947,
        cachedManualLevel: Int? = null,
        transparencyMode: Int = 0,
        windNoise: Boolean = true,
        environmentDetection: Boolean? = null,
        transportationMode: Int = 0,
    ): ByteArray {
        val effectiveEnvDetection = environmentDetection ?: isAdaptive
        val body = when (model) {
            SoundcoreModel.A3952 -> when (mode) {
                NoiseControlMode.NOISE_CANCELLATION -> {
                    if (isAdaptive) {
                        val adaptiveLevel = if (subMode != null && subMode in 0..2) subMode else 0
                        val manualLevel = (cachedManualLevel ?: 3).coerceIn(1, 3)
                        byteArrayOf(
                            0x00,
                            ((manualLevel shl 4) or adaptiveLevel).toByte(),
                            0x00,
                            0x01, // Adaptive (nc_mode = 1)
                            0x01,
                            0x00
                        )
                    } else {
                        val manualLevel = if (subMode != null && subMode in 1..3) subMode else (cachedManualLevel ?: 3).coerceIn(1, 3)
                        byteArrayOf(
                            0x00,
                            ((manualLevel shl 4) or 0x00).toByte(),
                            0x00,
                            0x00, // Manual (nc_mode = 0)
                            0x01,
                            0x00
                        )
                    }
                }
                NoiseControlMode.TRANSPARENCY -> byteArrayOf(
                    0x01, 0x00, 0x00, 0x00, 0x01, 0x00
                )
                NoiseControlMode.OFF, NoiseControlMode.UNKNOWN -> byteArrayOf(
                    0x02, 0x00, 0x00, 0x00, 0x00, 0x00
                )
            }
            SoundcoreModel.A3947 -> when (mode) {
                NoiseControlMode.NOISE_CANCELLATION -> {
                    if (isAdaptive) {
                        val adaptiveLevel = if (subMode != null && subMode in 1..5) subMode else 3
                        val manualLevel = (cachedManualLevel ?: 5).coerceIn(1, 5)
                        byteArrayOf(
                            0x00,
                            ((manualLevel shl 4) or adaptiveLevel).toByte(),
                            transparencyMode.toByte(),
                            0x01, // Adaptive (nc_mode = 1)
                            (if (windNoise) 0x01 else 0x00).toByte(),
                            (if (effectiveEnvDetection) 0x01 else 0x00).toByte(),
                            transportationMode.toByte()
                        )
                    } else {
                        // Manual noise cancelling
                        val manualLevel = if (subMode != null && subMode in 1..5) subMode else (cachedManualLevel ?: 5).coerceIn(1, 5)
                        byteArrayOf(
                            0x00,
                            ((manualLevel shl 4) or 0x00).toByte(),
                            transparencyMode.toByte(),
                            0x00, // Manual (nc_mode = 0)
                            (if (windNoise) 0x01 else 0x00).toByte(),
                            0x00, // environment_detection: false in manual mode
                            transportationMode.toByte()
                        )
                    }
                }
                NoiseControlMode.TRANSPARENCY -> byteArrayOf(
                    0x01,
                    (if (cachedManualLevel != null) ((cachedManualLevel.coerceIn(1, 5) shl 4)).toByte() else 0x00.toByte()),
                    transparencyMode.toByte(),
                    0x00,
                    (if (windNoise) 0x01 else 0x00).toByte(),
                    (if (effectiveEnvDetection) 0x01 else 0x00).toByte(),
                    transportationMode.toByte()
                )
                NoiseControlMode.OFF, NoiseControlMode.UNKNOWN -> byteArrayOf(
                    0x02,
                    (if (cachedManualLevel != null) ((cachedManualLevel.coerceIn(1, 5) shl 4)).toByte() else 0x00.toByte()),
                    transparencyMode.toByte(),
                    0x00,
                    (if (windNoise) 0x01 else 0x00).toByte(),
                    (if (effectiveEnvDetection) 0x01 else 0x00).toByte(),
                    transportationMode.toByte()
                )
            }
        }
        return buildPacket(byteArrayOf(0x06, 0x81.toByte()), body)
    }

    /**
     * Builds the SetSurroundSound (3D audio) packet for A3947 (cmd [0x02, 0x86]).
     */
    fun buildSetSurroundSoundPacket(enabled: Boolean): ByteArray {
        return buildPacket(byteArrayOf(0x02, 0x86.toByte()), byteArrayOf(if (enabled) 0x01 else 0x00))
    }

    /**
     * Builds the SetLdac packet for A3947 (cmd [0x01, 0xFF]).
     */
    fun buildSetLdacPacket(enabled: Boolean): ByteArray {
        return buildPacket(byteArrayOf(0x01, 0xFF.toByte()), byteArrayOf(if (enabled) 0x01 else 0x00))
    }

    /**
     * Builds the RequestLdacState query packet for A3947 (cmd [0x01, 0x7F]).
     */
    fun buildRequestLdacStatePacket(): ByteArray {
        return buildPacket(byteArrayOf(0x01, 0x7F))
    }

    /**
     * Builds the SetGamingMode (low latency) packet for A3947 (cmd [0x10, 0x85]).
     */
    fun buildSetGamingModePacket(enabled: Boolean): ByteArray {
        return buildPacket(byteArrayOf(0x10, 0x85.toByte()), byteArrayOf(if (enabled) 0x01 else 0x00))
    }

    /**
     * Builds the SetWearingDetection (auto play/pause) packet for A3947 (cmd [0x01, 0x81]).
     */
    fun buildSetWearingDetectionPacket(enabled: Boolean): ByteArray {
        return buildPacket(byteArrayOf(0x01, 0x81.toByte()), byteArrayOf(if (enabled) 0x01 else 0x00))
    }

    /**
     * Builds SetButtonConfiguration (cmd [0x04, 0x81]) for tap, double-tap, triple-tap, or hold.
     */
    fun buildSetButtonActionPacket(
        side: SoundcoreButtonSide,
        pressKind: SoundcoreButtonPressKind,
        encodedActionByte: Int,
    ): ByteArray = buildPacket(
        byteArrayOf(0x04, 0x81.toByte()),
        byteArrayOf(
            side.wireValue.toByte(),
            pressKind.wireButtonId.toByte(),
            (encodedActionByte and 0xFF).toByte(),
        ),
    )

    /**
     * Builds SetButtonConfigurationEnabled (cmd [0x04, 0x83]) for models using enabled bitmasks (e.g. A3952).
     */
    fun buildSetButtonEnabledPacket(
        side: SoundcoreButtonSide,
        pressKind: SoundcoreButtonPressKind,
        encodedEnabledByte: Int,
    ): ByteArray = buildPacket(
        byteArrayOf(0x04, 0x83.toByte()),
        byteArrayOf(
            side.wireValue.toByte(),
            pressKind.wireButtonId.toByte(),
            (encodedEnabledByte and 0xFF).toByte(),
        ),
    )

    /**
     * Builds ResetButtonConfigurationsToDefault (cmd [0x04, 0x82]).
     */
    fun buildResetButtonConfigPacket(): ByteArray =
        buildPacket(byteArrayOf(0x04, 0x82.toByte()))

    fun buildButtonWritePackets(writes: List<SoundcoreButtonWrite>): List<ByteArray> =
        writes.map { write ->
            when (write) {
                is SoundcoreButtonWrite.SetAction -> buildSetButtonActionPacket(
                    side = write.side,
                    pressKind = write.pressKind,
                    encodedActionByte = write.encodedActionByte,
                )
                is SoundcoreButtonWrite.SetEnabled -> buildSetButtonEnabledPacket(
                    side = write.side,
                    pressKind = write.pressKind,
                    encodedEnabledByte = write.encodedEnabledByte,
                )
            }
        }

    internal fun parseButtonConfiguration(
        body: ByteArray,
        model: SoundcoreModel,
        slotsOrder: List<SoundcoreButtonSlot>,
        startOffset: Int,
    ): SoundcoreButtonConfiguration? {
        val requiredLength = startOffset + slotsOrder.size * 2
        if (body.size < requiredLength) return null
        val twsConnected = body.size > 1 && (body[1].toInt() and 0xFF) == 1
        val slotMap = buildMap {
            slotsOrder.forEachIndexed { index, slot ->
                val base = startOffset + index * 2
                put(
                    slot,
                    SoundcoreButtonSlotState(
                        enabledByte = body[base].toInt() and 0xFF,
                        actionByte = body[base + 1].toInt() and 0xFF,
                    ),
                )
            }
        }
        return SoundcoreButtonConfiguration(
            model = model,
            twsConnected = twsConnected,
            slots = slotMap,
        )
    }

    /**
     * Attempts to parse an inbound packet from a buffer starting at offset 0.
     * Returns a pair of (parsed packet, consumed bytes count) or null if buffer is incomplete.
     */
    fun parseInbound(buffer: ByteArray, length: Int): Pair<SoundcoreInboundPacket, Int>? {
        return when (val step = parseInboundStep(buffer, length)) {
            is SoundcoreInboundParseResult.Packet -> Pair(step.packet, step.consumed)
            is SoundcoreInboundParseResult.Discard, SoundcoreInboundParseResult.NeedMore -> null
        }
    }

    /**
     * Streaming inbound packet parser that explicitly tells the reader loop when corrupt headers
     * or leading garbage bytes should be discarded so bad frames never stall subsequent packets.
     */
    fun parseInboundStep(buffer: ByteArray, length: Int): SoundcoreInboundParseResult {
        if (length <= 0) return SoundcoreInboundParseResult.NeedMore

        var searchFrom = 0
        while (searchFrom <= length - INBOUND_HEADER.size) {
            val headerIndex = findInboundHeader(buffer, searchFrom, length)
            if (headerIndex == -1) {
                val tailKeep = partialHeaderSuffixLength(buffer, length)
                val discard = length - tailKeep
                return if (discard > 0) {
                    SoundcoreInboundParseResult.Discard(discard)
                } else {
                    SoundcoreInboundParseResult.NeedMore
                }
            }

            val remaining = length - headerIndex
            if (remaining < 10) {
                return if (headerIndex > 0) {
                    SoundcoreInboundParseResult.Discard(headerIndex)
                } else {
                    SoundcoreInboundParseResult.NeedMore
                }
            }

            val cmd0 = buffer[headerIndex + 5].toInt() and 0xFF
            val cmd1 = buffer[headerIndex + 6].toInt() and 0xFF
            val command = cmd0 or (cmd1 shl 8)

            val packetLength = (buffer[headerIndex + 7].toInt() and 0xFF) or
                ((buffer[headerIndex + 8].toInt() and 0xFF) shl 8)

            if (packetLength < 10 || packetLength > 1024) {
                // Invalid length: advance past this header byte and keep scanning so stream recovers
                searchFrom = headerIndex + 1
                continue
            }

            if (remaining < packetLength) {
                return if (headerIndex > 0) {
                    SoundcoreInboundParseResult.Discard(headerIndex)
                } else {
                    SoundcoreInboundParseResult.NeedMore
                }
            }

            val expectedChecksum = buffer[headerIndex + packetLength - 1]
            val actualChecksum = calculateChecksum(buffer, headerIndex, packetLength - 1)
            if (expectedChecksum != actualChecksum) {
                // Corrupt packet or false-positive magic sequence: skip past this byte and keep scanning
                searchFrom = headerIndex + 1
                continue
            }

            val bodyLength = packetLength - 10
            val body = ByteArray(bodyLength)
            if (bodyLength > 0) {
                System.arraycopy(buffer, headerIndex + 9, body, 0, bodyLength)
            }

            val consumed = headerIndex + packetLength
            return SoundcoreInboundParseResult.Packet(SoundcoreInboundPacket(command, body), consumed)
        }

        val tailKeep = partialHeaderSuffixLength(buffer, length)
        val discard = length - tailKeep
        return if (discard > 0) {
            SoundcoreInboundParseResult.Discard(discard)
        } else {
            SoundcoreInboundParseResult.NeedMore
        }
    }

    private fun findInboundHeader(buffer: ByteArray, fromIndex: Int, length: Int): Int {
        val lastStart = length - INBOUND_HEADER.size
        for (i in fromIndex..lastStart) {
            if (buffer[i] == INBOUND_HEADER[0] &&
                buffer[i + 1] == INBOUND_HEADER[1] &&
                buffer[i + 2] == INBOUND_HEADER[2] &&
                buffer[i + 3] == INBOUND_HEADER[3] &&
                buffer[i + 4] == INBOUND_HEADER[4]
            ) {
                return i
            }
        }
        return -1
    }

    private fun partialHeaderSuffixLength(buffer: ByteArray, length: Int): Int {
        val maxPrefix = minOf(length, INBOUND_HEADER.size - 1)
        for (keep in maxPrefix downTo 1) {
            val start = length - keep
            var matched = true
            for (j in 0 until keep) {
                if (buffer[start + j] != INBOUND_HEADER[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return keep
        }
        return 0
    }

    private fun levelToPercent(level: Int, maxLevel: Int = 5): Int {
        if (level == 255 || level < 0) return 0
        return ((level.coerceIn(0, maxLevel) * 100) / maxLevel).coerceIn(0, 100)
    }

    /**
     * Parses the A3947 StateUpdate packet body (cmd [0x01, 0x01]).
     */
    fun parseA3947StateUpdate(
        body: ByteArray,
        currentBattery: BatteryParams? = null,
    ): SoundcoreStateUpdate? {
        if (body.size < 6) return null

        val leftRawLevel = body[2].toInt() and 0xFF
        val rightRawLevel = body[3].toInt() and 0xFF
        val leftCharging = (body[4].toInt() and 0xFF) == 1
        val rightCharging = (body[5].toInt() and 0xFF) == 1

        val leftConnected = leftRawLevel != 255
        val rightConnected = rightRawLevel != 255

        val leftPod = PodParams(
            battery = levelToPercent(leftRawLevel),
            isCharging = leftCharging,
            isConnected = leftConnected,
            rawStatus = leftRawLevel,
        )

        val rightPod = PodParams(
            battery = levelToPercent(rightRawLevel),
            isCharging = rightCharging,
            isConnected = rightConnected,
            rawStatus = rightRawLevel,
        )

        // Case battery is at body offset 139 for A3947 if body is long enough
        val casePod = if (body.size > 139) {
            val caseRawLevel = body[139].toInt() and 0xFF
            if (caseRawLevel != 255 && levelToPercent(caseRawLevel) > 0) {
                PodParams(
                    battery = levelToPercent(caseRawLevel),
                    isCharging = false,
                    isConnected = true,
                    rawStatus = caseRawLevel,
                )
            } else {
                currentBattery?.case
            }
        } else {
            currentBattery?.case
        }

        val battery = BatteryParams(
            left = leftPod,
            right = rightPod,
            case = casePod,
        )

        // Sound mode at offset 126 if present
        var ancMode = NoiseControlMode.UNKNOWN
        var ancSubMode: Int? = null
        var isAdaptiveAnc = false
        if (body.size > 126) {
            ancMode = when (body[126].toInt() and 0xFF) {
                0 -> NoiseControlMode.NOISE_CANCELLATION
                1 -> NoiseControlMode.TRANSPARENCY
                2 -> NoiseControlMode.OFF
                else -> NoiseControlMode.UNKNOWN
            }
            if (ancMode == NoiseControlMode.NOISE_CANCELLATION && body.size > 129) {
                val ncMode = body[129].toInt() and 0xFF
                if (ncMode == 0) {
                    val manual = (body[127].toInt() and 0xF0) shr 4
                    ancSubMode = if (manual in 1..5) manual else 5 // Manual level 5
                    isAdaptiveAnc = false
                } else {
                    val adaptive = body[127].toInt() and 0x0F
                    ancSubMode = if (adaptive in 1..5) adaptive else 3 // Adaptive level 3
                    isAdaptiveAnc = true
                }
            }
        }

        val transparencyMode = if (body.size > 128) body[128].toInt() and 0xFF else 0
        val windNoise = if (body.size > 130) (body[130].toInt() and 1) != 0 else true
        val environmentDetection = if (body.size > 131) (body[131].toInt() and 1) != 0 else false

        // Gaming mode at offset 143 if present
        val gamingMode = if (body.size > 143) {
            (body[143].toInt() and 0xFF) == 1
        } else null

        // Surround sound at offset 148 if present
        val surroundSound = if (body.size > 148) {
            (body[148].toInt() and 0xFF) == 1
        } else null

        // Auto play/pause (wear detection) at offset 152 if present
        val wearDetection = if (body.size > 152) {
            (body[152].toInt() and 0xFF) == 1
        } else null

        val buttonConfig = parseButtonConfiguration(
            body = body,
            model = SoundcoreModel.A3947,
            slotsOrder = SoundcoreButtonSlot.a3947Order,
            startOffset = 109,
        )

        return SoundcoreStateUpdate(
            battery = battery,
            ancMode = ancMode,
            ancSubMode = ancSubMode,
            isAdaptiveAnc = isAdaptiveAnc,
            gamingMode = gamingMode,
            wearDetection = wearDetection,
            surroundSound = surroundSound,
            transparencyMode = transparencyMode,
            windNoise = windNoise,
            environmentDetection = environmentDetection,
            buttonConfig = buttonConfig,
        )
    }

    /**
     * Parses the A3952 (Liberty 3 Pro) StateUpdate packet body (cmd [0x01, 0x01]).
     */
    fun parseA3952StateUpdate(
        body: ByteArray,
        currentBattery: BatteryParams? = null,
    ): SoundcoreStateUpdate? {
        if (body.size < 6) return null

        val leftRawLevel = body[2].toInt() and 0xFF
        val rightRawLevel = body[3].toInt() and 0xFF
        val leftCharging = (body[4].toInt() and 0xFF) == 1
        val rightCharging = (body[5].toInt() and 0xFF) == 1

        val leftConnected = leftRawLevel != 255
        val rightConnected = rightRawLevel != 255

        val leftPod = PodParams(
            battery = levelToPercent(leftRawLevel),
            isCharging = leftCharging,
            isConnected = leftConnected,
            rawStatus = leftRawLevel,
        )

        val rightPod = PodParams(
            battery = levelToPercent(rightRawLevel),
            isCharging = rightCharging,
            isConnected = rightConnected,
            rawStatus = rightRawLevel,
        )

        // Case battery is at body offset 130 for A3952
        val casePod = if (body.size > 130) {
            val caseRawLevel = body[130].toInt() and 0xFF
            if (caseRawLevel != 255 && levelToPercent(caseRawLevel) > 0) {
                PodParams(
                    battery = levelToPercent(caseRawLevel),
                    isCharging = false,
                    isConnected = true,
                    rawStatus = caseRawLevel,
                )
            } else {
                currentBattery?.case
            }
        } else {
            currentBattery?.case
        }

        val battery = BatteryParams(
            left = leftPod,
            right = rightPod,
            case = casePod,
        )

        // Sound mode at offset 121 for A3952
        var ancMode = NoiseControlMode.UNKNOWN
        var ancSubMode: Int? = null
        var isAdaptiveAnc = false
        if (body.size > 121) {
            ancMode = when (body[121].toInt() and 0xFF) {
                0 -> NoiseControlMode.NOISE_CANCELLATION
                1 -> NoiseControlMode.TRANSPARENCY
                2 -> NoiseControlMode.OFF
                else -> NoiseControlMode.UNKNOWN
            }
            if (ancMode == NoiseControlMode.NOISE_CANCELLATION && body.size > 124) {
                val ncMode = body[124].toInt() and 0xFF
                if (ncMode == 0) {
                    val manual = (body[122].toInt() and 0xF0) shr 4
                    ancSubMode = if (manual in 1..3) manual else 3
                    isAdaptiveAnc = false
                } else {
                    val adaptive = body[122].toInt() and 0x0F
                    ancSubMode = if (adaptive in 0..2) adaptive else 0
                    isAdaptiveAnc = true
                }
            }
        }

        // Wearing detection at offset 128 for A3952
        val wearDetection = if (body.size > 128) {
            (body[128].toInt() and 0xFF) == 1
        } else null

        val buttonConfig = parseButtonConfiguration(
            body = body,
            model = SoundcoreModel.A3952,
            slotsOrder = SoundcoreButtonSlot.a3952Order,
            startOffset = 104,
        )

        return SoundcoreStateUpdate(
            battery = battery,
            ancMode = ancMode,
            ancSubMode = ancSubMode,
            isAdaptiveAnc = isAdaptiveAnc,
            gamingMode = null,
            wearDetection = wearDetection,
            buttonConfig = buttonConfig,
        )
    }

    /**
     * Auto-detects model from serial number prefix in body (bytes 16..19) or falls back to provided model.
     */
    fun detectModelFromStateUpdate(body: ByteArray, fallback: SoundcoreModel = SoundcoreModel.A3947): SoundcoreModel {
        if (body.size >= 20) {
            val sn = runCatching { String(body, 16, 4, Charsets.US_ASCII) }.getOrNull()
            if (sn != null) {
                if (sn.startsWith("3952")) return SoundcoreModel.A3952
                if (sn.startsWith("3947")) return SoundcoreModel.A3947
            }
        }
        return fallback
    }

    fun parseStateUpdate(
        body: ByteArray,
        model: SoundcoreModel = SoundcoreModel.A3947,
        currentBattery: BatteryParams? = null,
    ): SoundcoreStateUpdate? {
        val effectiveModel = detectModelFromStateUpdate(body, model)
        return when (effectiveModel) {
            SoundcoreModel.A3952 -> parseA3952StateUpdate(body, currentBattery)
            SoundcoreModel.A3947 -> parseA3947StateUpdate(body, currentBattery)
        }
    }

    /**
     * Parses DualBatteryLevel update packet body (cmd [0x01, 0x03]).
     */
    fun parseDualBatteryLevel(
        body: ByteArray,
        currentBattery: BatteryParams,
    ): BatteryParams {
        if (body.size < 2) return currentBattery
        val leftRawLevel = body[0].toInt() and 0xFF
        val rightRawLevel = body[1].toInt() and 0xFF

        return currentBattery.copy(
            left = currentBattery.left?.copy(
                battery = levelToPercent(leftRawLevel),
                isConnected = leftRawLevel != 255,
                rawStatus = leftRawLevel,
            ) ?: PodParams(
                battery = levelToPercent(leftRawLevel),
                isConnected = leftRawLevel != 255,
                rawStatus = leftRawLevel,
            ),
            right = currentBattery.right?.copy(
                battery = levelToPercent(rightRawLevel),
                isConnected = rightRawLevel != 255,
                rawStatus = rightRawLevel,
            ) ?: PodParams(
                battery = levelToPercent(rightRawLevel),
                isConnected = rightRawLevel != 255,
                rawStatus = rightRawLevel,
            ),
        )
    }

    /**
     * Parses DualBatteryCharging update packet body (cmd [0x01, 0x04]).
     */
    fun parseDualBatteryCharging(
        body: ByteArray,
        currentBattery: BatteryParams,
    ): BatteryParams {
        if (body.size < 2) return currentBattery
        val leftCharging = (body[0].toInt() and 0xFF) == 1
        val rightCharging = (body[1].toInt() and 0xFF) == 1

        return currentBattery.copy(
            left = currentBattery.left?.copy(isCharging = leftCharging),
            right = currentBattery.right?.copy(isCharging = rightCharging),
        )
    }

    /**
     * Parses SoundModes update packet body (cmd [0x06, 0x01]).
     */
    fun parseSoundModes(body: ByteArray, model: SoundcoreModel = SoundcoreModel.A3947): NoiseControlMode =
        parseSoundModesWithSubMode(body, model).ancMode

    fun parseSoundModesWithSubMode(
        body: ByteArray,
        model: SoundcoreModel = SoundcoreModel.A3947,
    ): SoundcoreSoundModes {
        if (body.isEmpty()) return SoundcoreSoundModes(NoiseControlMode.UNKNOWN, null, false)
        val mode = when (body[0].toInt() and 0xFF) {
            0 -> NoiseControlMode.NOISE_CANCELLATION
            1 -> NoiseControlMode.TRANSPARENCY
            2 -> NoiseControlMode.OFF
            else -> NoiseControlMode.UNKNOWN
        }
        var isAdaptive = false
        val transparencyMode = if (body.size > 2) body[2].toInt() and 0xFF else 0
        val windNoise = if (body.size > 4) (body[4].toInt() and 1) != 0 else true
        val environmentDetection = if (body.size > 5) (body[5].toInt() and 1) != 0 else false
        val subMode = if (mode == NoiseControlMode.NOISE_CANCELLATION && body.size > 3) {
            val ncMode = body[3].toInt() and 0xFF
            if (ncMode == 0) {
                val manual = (body[1].toInt() and 0xF0) shr 4
                isAdaptive = false
                if (model == SoundcoreModel.A3952) {
                    if (manual in 1..3) manual else 3
                } else {
                    if (manual in 1..5) manual else 5
                }
            } else {
                val adaptive = body[1].toInt() and 0x0F
                isAdaptive = true
                if (model == SoundcoreModel.A3952) {
                    if (adaptive in 0..2) adaptive else 0
                } else {
                    if (adaptive in 1..5) adaptive else 3
                }
            }
        } else null
        return SoundcoreSoundModes(
            ancMode = mode,
            ancSubMode = subMode,
            isAdaptive = isAdaptive,
            transparencyMode = transparencyMode,
            windNoise = windNoise,
            environmentDetection = environmentDetection,
        )
    }
}
