package moe.chenxy.huaweipods.backend.soundcore

import android.content.Intent

enum class SoundcoreButtonSide(val wireValue: Int) {
    LEFT(0),
    RIGHT(1),
    ;

    companion object {
        fun fromKey(key: String?): SoundcoreButtonSide? = entries.firstOrNull {
            it.name.equals(key, ignoreCase = true)
        }
    }
}

enum class SoundcoreButtonPressKind(val wireButtonId: Int) {
    SINGLE(2),
    DOUBLE(0),
    LONG(1),
    TRIPLE(5),
    ;

    companion object {
        fun fromKey(key: String?): SoundcoreButtonPressKind? = entries.firstOrNull {
            it.name.equals(key, ignoreCase = true)
        }
    }
}

enum class SoundcoreButtonSlot(
    val side: SoundcoreButtonSide,
    val pressKind: SoundcoreButtonPressKind,
    val key: String,
) {
    LEFT_SINGLE(SoundcoreButtonSide.LEFT, SoundcoreButtonPressKind.SINGLE, "left_single"),
    RIGHT_SINGLE(SoundcoreButtonSide.RIGHT, SoundcoreButtonPressKind.SINGLE, "right_single"),
    LEFT_DOUBLE(SoundcoreButtonSide.LEFT, SoundcoreButtonPressKind.DOUBLE, "left_double"),
    RIGHT_DOUBLE(SoundcoreButtonSide.RIGHT, SoundcoreButtonPressKind.DOUBLE, "right_double"),
    LEFT_LONG(SoundcoreButtonSide.LEFT, SoundcoreButtonPressKind.LONG, "left_long"),
    RIGHT_LONG(SoundcoreButtonSide.RIGHT, SoundcoreButtonPressKind.LONG, "right_long"),
    LEFT_TRIPLE(SoundcoreButtonSide.LEFT, SoundcoreButtonPressKind.TRIPLE, "left_triple"),
    RIGHT_TRIPLE(SoundcoreButtonSide.RIGHT, SoundcoreButtonPressKind.TRIPLE, "right_triple"),
    ;

    fun peer(): SoundcoreButtonSlot = forSideAndKind(
        side = if (side == SoundcoreButtonSide.LEFT) SoundcoreButtonSide.RIGHT else SoundcoreButtonSide.LEFT,
        pressKind = pressKind,
    )

    companion object {
        val a3947Order: List<SoundcoreButtonSlot> = listOf(
            LEFT_SINGLE,
            RIGHT_SINGLE,
            LEFT_DOUBLE,
            RIGHT_DOUBLE,
            LEFT_LONG,
            RIGHT_LONG,
            LEFT_TRIPLE,
            RIGHT_TRIPLE,
        )

        val a3952Order: List<SoundcoreButtonSlot> = listOf(
            LEFT_SINGLE,
            RIGHT_SINGLE,
            LEFT_DOUBLE,
            RIGHT_DOUBLE,
            LEFT_LONG,
            RIGHT_LONG,
        )

        fun orderFor(model: SoundcoreModel): List<SoundcoreButtonSlot> = when (model) {
            SoundcoreModel.A3952 -> a3952Order
            SoundcoreModel.A3947 -> a3947Order
        }

        fun forSideAndKind(
            side: SoundcoreButtonSide,
            pressKind: SoundcoreButtonPressKind,
        ): SoundcoreButtonSlot = entries.first { it.side == side && it.pressKind == pressKind }

        fun fromKey(key: String?): SoundcoreButtonSlot? = entries.firstOrNull {
            it.key.equals(key, ignoreCase = true) || it.name.equals(key, ignoreCase = true)
        }
    }
}

enum class SoundcoreButtonAction(
    val wireId: Int,
    val extraName: String,
) {
    VOLUME_UP(0x00, "VolumeUp"),
    VOLUME_DOWN(0x01, "VolumeDown"),
    PREVIOUS_SONG(0x02, "PreviousSong"),
    NEXT_SONG(0x03, "NextSong"),
    AMBIENT_SOUND_MODE(0x04, "AmbientSoundMode"),
    VOICE_ASSISTANT(0x05, "VoiceAssistant"),
    PLAY_PAUSE(0x06, "PlayPause"),
    NONE(0x0F, "None"),
    ;

    companion object {
        val selectableActions: List<SoundcoreButtonAction> = listOf(
            PLAY_PAUSE,
            NEXT_SONG,
            PREVIOUS_SONG,
            VOLUME_UP,
            VOLUME_DOWN,
            AMBIENT_SOUND_MODE,
            VOICE_ASSISTANT,
            NONE,
        )

        fun fromWireId(wireId: Int): SoundcoreButtonAction? = when (wireId and 0x0F) {
            in 0x00..0x06 -> entries.firstOrNull { it.wireId == (wireId and 0x0F) }
            0x0F -> NONE
            else -> null
        }

        fun fromExtra(value: String?): SoundcoreButtonAction? {
            val trimmed = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
            return entries.firstOrNull {
                it.extraName.equals(trimmed, ignoreCase = true) ||
                    it.name.equals(trimmed, ignoreCase = true)
            }
        }
    }
}

data class SoundcoreButtonSlotState(
    val enabledByte: Int,
    val actionByte: Int,
) {
    fun isEnabled(twsConnected: Boolean): Boolean = if (twsConnected) {
        (enabledByte and 0x0F) == 1
    } else {
        ((enabledByte ushr 4) and 0x0F) == 1
    }

    fun withEnabled(twsConnected: Boolean, enabled: Boolean): SoundcoreButtonSlotState {
        val bit = if (enabled) 1 else 0
        val nextEnabled = if (twsConnected) {
            (enabledByte and 0xF0) or bit
        } else {
            (bit shl 4) or (enabledByte and 0x0F)
        }
        return copy(enabledByte = nextEnabled and 0xFF)
    }

    fun actionWireId(twsConnected: Boolean): Int = if (twsConnected) {
        actionByte and 0x0F
    } else {
        (actionByte ushr 4) and 0x0F
    }

    fun withActionWireId(twsConnected: Boolean, wireId: Int): SoundcoreButtonSlotState {
        val nibble = wireId and 0x0F
        val nextAction = if (twsConnected) {
            (actionByte and 0xF0) or nibble
        } else {
            (nibble shl 4) or (actionByte and 0x0F)
        }
        return copy(actionByte = nextAction and 0xFF)
    }
}

sealed interface SoundcoreButtonWrite {
    val side: SoundcoreButtonSide
    val pressKind: SoundcoreButtonPressKind

    data class SetAction(
        override val side: SoundcoreButtonSide,
        override val pressKind: SoundcoreButtonPressKind,
        val encodedActionByte: Int,
    ) : SoundcoreButtonWrite

    data class SetEnabled(
        override val side: SoundcoreButtonSide,
        override val pressKind: SoundcoreButtonPressKind,
        val encodedEnabledByte: Int,
    ) : SoundcoreButtonWrite
}

data class SoundcoreButtonMutation(
    val updatedConfig: SoundcoreButtonConfiguration,
    val writes: List<SoundcoreButtonWrite>,
)

data class SoundcoreButtonConfiguration(
    val model: SoundcoreModel,
    val twsConnected: Boolean = true,
    val slots: Map<SoundcoreButtonSlot, SoundcoreButtonSlotState>,
) {
    val ignoreEnabledFlag: Boolean
        get() = model == SoundcoreModel.A3947

    fun supportedSlots(): List<SoundcoreButtonSlot> =
        SoundcoreButtonSlot.orderFor(model).filter { it in slots }

    fun supportsPressKind(pressKind: SoundcoreButtonPressKind): Boolean =
        SoundcoreButtonSlot.orderFor(model).any { it.pressKind == pressKind && it in slots }

    fun actionFor(slot: SoundcoreButtonSlot): SoundcoreButtonAction? {
        val state = slots[slot] ?: return null
        if (!ignoreEnabledFlag && !state.isEnabled(twsConnected)) {
            return SoundcoreButtonAction.NONE
        }
        return SoundcoreButtonAction.fromWireId(state.actionWireId(twsConnected))
            ?: SoundcoreButtonAction.NONE
    }

    fun withAction(
        slot: SoundcoreButtonSlot,
        action: SoundcoreButtonAction,
    ): SoundcoreButtonMutation? {
        val current = slots[slot] ?: return null
        val updatedSlots = slots.toMutableMap()
        val writes = mutableListOf<SoundcoreButtonWrite>()

        if (ignoreEnabledFlag) {
            // Models like A3947 encode disabled as 0xF in the action nibble and ignore enabledByte.
            val next = current.withActionWireId(twsConnected, action.wireId)
            updatedSlots[slot] = next
            if (next.actionByte != current.actionByte) {
                writes += SoundcoreButtonWrite.SetAction(slot.side, slot.pressKind, next.actionByte)
            }
            return SoundcoreButtonMutation(copy(slots = updatedSlots), writes)
        }

        // Models like A3952 keep action nibbles and toggle enabledByte (with paired enable/disable).
        val peerSlot = slot.peer()
        val peerCurrent = slots[peerSlot]

        if (action == SoundcoreButtonAction.NONE) {
            val next = current.withEnabled(twsConnected, false)
            updatedSlots[slot] = next
            if (next.enabledByte != current.enabledByte) {
                writes += SoundcoreButtonWrite.SetEnabled(slot.side, slot.pressKind, next.enabledByte)
            }
            if (peerCurrent != null && peerCurrent.isEnabled(twsConnected)) {
                val peerNext = peerCurrent.withEnabled(twsConnected, false)
                updatedSlots[peerSlot] = peerNext
                if (peerNext.enabledByte != peerCurrent.enabledByte) {
                    writes += SoundcoreButtonWrite.SetEnabled(peerSlot.side, peerSlot.pressKind, peerNext.enabledByte)
                }
            }
        } else {
            var next = current.withActionWireId(twsConnected, action.wireId)
            if (next.actionByte != current.actionByte) {
                writes += SoundcoreButtonWrite.SetAction(slot.side, slot.pressKind, next.actionByte)
            }
            if (!next.isEnabled(twsConnected)) {
                val withEn = next.withEnabled(twsConnected, true)
                writes += SoundcoreButtonWrite.SetEnabled(slot.side, slot.pressKind, withEn.enabledByte)
                next = withEn
            }
            updatedSlots[slot] = next

            if (peerCurrent != null && !peerCurrent.isEnabled(twsConnected)) {
                val peerFallbackId = peerCurrent.actionWireId(twsConnected)
                    .takeIf { it != SoundcoreButtonAction.NONE.wireId }
                    ?: action.wireId
                var peerNext = peerCurrent.withActionWireId(twsConnected, peerFallbackId)
                if (peerNext.actionByte != peerCurrent.actionByte) {
                    writes += SoundcoreButtonWrite.SetAction(peerSlot.side, peerSlot.pressKind, peerNext.actionByte)
                }
                val peerEn = peerNext.withEnabled(twsConnected, true)
                if (peerEn.enabledByte != peerNext.enabledByte) {
                    writes += SoundcoreButtonWrite.SetEnabled(peerSlot.side, peerSlot.pressKind, peerEn.enabledByte)
                    peerNext = peerEn
                }
                updatedSlots[peerSlot] = peerNext
            }
        }

        return SoundcoreButtonMutation(copy(slots = updatedSlots), writes)
    }

    fun toExtras(): Map<String, Any> = buildMap {
        put(EXTRA_MODEL, model.modelCode)
        put(EXTRA_TWS_CONNECTED, twsConnected)
        SoundcoreButtonSlot.entries.forEach { slot ->
            slots[slot]?.let { state ->
                put(EXTRA_ENABLED_PREFIX + slot.key, state.enabledByte)
                put(EXTRA_ACTION_PREFIX + slot.key, state.actionByte)
            }
        }
    }

    fun writeToIntent(intent: Intent) {
        toExtras().forEach { (key, value) ->
            when (value) {
                is String -> intent.putExtra(key, value)
                is Boolean -> intent.putExtra(key, value)
                is Int -> intent.putExtra(key, value)
            }
        }
    }

    companion object {
        const val EXTRA_MODEL = "soundcore_button_model"
        const val EXTRA_TWS_CONNECTED = "soundcore_button_tws_connected"
        const val EXTRA_SLOT = "soundcore_button_slot"
        const val EXTRA_ACTION = "soundcore_button_action"
        const val EXTRA_WRITE_SUCCESS = "soundcore_button_write_success"
        private const val EXTRA_ENABLED_PREFIX = "soundcore_button_enabled_"
        private const val EXTRA_ACTION_PREFIX = "soundcore_button_raw_"

        fun fromExtras(extras: Map<String, Any?>): SoundcoreButtonConfiguration? = fromLookup(
            hasExtra = { key -> extras.containsKey(key) },
            getString = { key -> extras[key] as? String },
            getBoolean = { key, default -> (extras[key] as? Boolean) ?: default },
            getInt = { key, default -> (extras[key] as? Int) ?: default },
        )

        fun fromIntent(intent: Intent): SoundcoreButtonConfiguration? = fromLookup(
            hasExtra = intent::hasExtra,
            getString = intent::getStringExtra,
            getBoolean = intent::getBooleanExtra,
            getInt = intent::getIntExtra,
        )

        internal fun fromLookup(
            hasExtra: (String) -> Boolean,
            getString: (String) -> String?,
            getBoolean: (String, Boolean) -> Boolean,
            getInt: (String, Int) -> Int,
        ): SoundcoreButtonConfiguration? {
            val modelCode = getString(EXTRA_MODEL) ?: return null
            val model = SoundcoreModel.entries.firstOrNull { it.modelCode == modelCode } ?: return null
            val twsConnected = getBoolean(EXTRA_TWS_CONNECTED, true)
            val parsedSlots = buildMap {
                SoundcoreButtonSlot.orderFor(model).forEach { slot ->
                    val enKey = EXTRA_ENABLED_PREFIX + slot.key
                    val actKey = EXTRA_ACTION_PREFIX + slot.key
                    if (hasExtra(enKey) && hasExtra(actKey)) {
                        put(
                            slot,
                            SoundcoreButtonSlotState(
                                enabledByte = getInt(enKey, 0),
                                actionByte = getInt(actKey, 0),
                            ),
                        )
                    }
                }
            }
            if (parsedSlots.isEmpty()) return null
            return SoundcoreButtonConfiguration(model = model, twsConnected = twsConnected, slots = parsedSlots)
        }
    }
}
