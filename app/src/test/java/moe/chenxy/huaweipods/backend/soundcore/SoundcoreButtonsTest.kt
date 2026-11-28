package moe.chenxy.huaweipods.backend.soundcore

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundcoreButtonsTest {

    // Known-good A3947 StateUpdate payload from OpenSCQ30 tests (`a3947::tests::test_with_known_good_packet`).
    private val a3947SampleBody: ByteArray = intArrayOf(
        1, 1, 2, 4, 0, 0, 48, 53, 46, 56, 56, 48, 53, 46, 56, 56, 51, 57, 52,
        55, 66, 54, 54, 50, 70, 68, 67, 67, 69, 69, 69, 56, 48, 48, 46, 48, 48,
        254, 254, 120, 120, 120, 120, 120, 120, 120, 120, 120, 120, 255, 255,
        255, 255, 255, 255, 255, 255, 255, 255, 0, 1, 112, 117, 140, 148, 150,
        142, 134, 131, 60, 60, 112, 117, 140, 148, 150, 142, 134, 131, 60, 60,
        104, 100, 34, 64, 0, 112, 117, 140, 148, 150, 142, 134, 131, 60, 60,
        112, 117, 140, 148, 150, 142, 134, 131, 60, 60, 0, 0, 18, 17, 102, 17,
        101, 17, 50, 17, 51, 17, 68, 17, 68, 0, 33, 0, 32, 0x35, 0, 0x50, 1, 0,
        1, 1, 3, 0, 0, 0, 0, 255, 1, 2, 49, 1, 0, 0, 1, 0, 0, 1, 0, 1, 80, 1,
        0, 0, 1, 1, 1, 1, 255,
    ).map { it.toByte() }.toByteArray()

    // Known-good A3952 StateUpdate payload from OpenSCQ30 tests (`a3952::tests::test_with_packet_from_github_issue_134`).
    private val a3952SampleBody: ByteArray = intArrayOf(
        1, 1, 4, 4, 0, 0, 48, 52, 46, 57, 54, 48, 52, 46, 57, 54, 51, 57, 53, 50,
        50, 48, 54, 54, 51, 49, 67, 67, 69, 69, 69, 56, 0, 0, 60, 60, 60, 60, 60,
        60, 60, 60, 60, 60, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 2, 1,
        120, 150, 180, 180, 120, 120, 120, 180, 0, 0, 120, 180, 180, 180, 120, 150,
        180, 180, 0, 0, 101, 86, 138, 244, 0, 120, 150, 180, 180, 120, 120, 120,
        180, 0, 0, 120, 180, 180, 180, 120, 150, 180, 180, 0, 0, 0, 0, 18, 0, 97,
        0, 96, 17, 99, 17, 102, 17, 84, 17, 84, 0, 65, 0, 64, 3, 2, 48, 0, 0, 1, 1,
        1, 1, 0, 4, 0, 0, 0, 0, 1, 0, 0, 1, 0, 58, 255, 255, 255, 255, 255, 255,
        101, 86, 137, 249, 70, 9,
    ).map { it.toByte() }.toByteArray()

    @Test
    fun `parses A3947 tap double hold and triple actions accurately`() {
        val update = SoundcorePacket.parseStateUpdate(a3947SampleBody)
        assertNotNull(update)
        val buttons = update!!.buttonConfig
        assertNotNull(buttons)
        assertEquals(SoundcoreModel.A3947, buttons!!.model)
        assertTrue(buttons.twsConnected)

        assertEquals(SoundcoreButtonAction.PLAY_PAUSE, buttons.actionFor(SoundcoreButtonSlot.LEFT_SINGLE))
        assertEquals(SoundcoreButtonAction.VOICE_ASSISTANT, buttons.actionFor(SoundcoreButtonSlot.RIGHT_SINGLE))
        assertEquals(SoundcoreButtonAction.PREVIOUS_SONG, buttons.actionFor(SoundcoreButtonSlot.LEFT_DOUBLE))
        assertEquals(SoundcoreButtonAction.NEXT_SONG, buttons.actionFor(SoundcoreButtonSlot.RIGHT_DOUBLE))
        assertEquals(SoundcoreButtonAction.AMBIENT_SOUND_MODE, buttons.actionFor(SoundcoreButtonSlot.LEFT_LONG))
        assertEquals(SoundcoreButtonAction.AMBIENT_SOUND_MODE, buttons.actionFor(SoundcoreButtonSlot.RIGHT_LONG))
        // Triple press has enabled byte 0x00 on A3947, which is ignored because ignoreEnabledFlag=true.
        assertEquals(SoundcoreButtonAction.VOLUME_DOWN, buttons.actionFor(SoundcoreButtonSlot.LEFT_TRIPLE))
        assertEquals(SoundcoreButtonAction.VOLUME_UP, buttons.actionFor(SoundcoreButtonSlot.RIGHT_TRIPLE))
    }

    @Test
    fun `parses A3952 tap double and hold with enabled bitmask`() {
        val update = SoundcorePacket.parseStateUpdate(a3952SampleBody)
        assertNotNull(update)
        val buttons = update!!.buttonConfig
        assertNotNull(buttons)
        assertEquals(SoundcoreModel.A3952, buttons!!.model)
        assertFalse(buttons.ignoreEnabledFlag)

        assertEquals(SoundcoreButtonAction.NONE, buttons.actionFor(SoundcoreButtonSlot.LEFT_SINGLE))
        assertEquals(SoundcoreButtonAction.NONE, buttons.actionFor(SoundcoreButtonSlot.RIGHT_SINGLE))
        assertEquals(SoundcoreButtonAction.NEXT_SONG, buttons.actionFor(SoundcoreButtonSlot.LEFT_DOUBLE))
        assertEquals(SoundcoreButtonAction.PLAY_PAUSE, buttons.actionFor(SoundcoreButtonSlot.RIGHT_DOUBLE))
        assertEquals(SoundcoreButtonAction.AMBIENT_SOUND_MODE, buttons.actionFor(SoundcoreButtonSlot.LEFT_LONG))
        assertEquals(SoundcoreButtonAction.AMBIENT_SOUND_MODE, buttons.actionFor(SoundcoreButtonSlot.RIGHT_LONG))
        assertFalse(buttons.supportsPressKind(SoundcoreButtonPressKind.TRIPLE))
    }

    @Test
    fun `mutating A3947 button preserves high nibble and emits exact SetButtonConfiguration packet`() {
        val config = SoundcorePacket.parseStateUpdate(a3947SampleBody)!!.buttonConfig!!
        // Right Single currently has actionByte = 101 = 0x65 (disconnected=0x6, connected=0x5 VoiceAssistant).
        val mutation = config.withAction(SoundcoreButtonSlot.RIGHT_SINGLE, SoundcoreButtonAction.NEXT_SONG)!!
        assertEquals(1, mutation.writes.size)
        val write = mutation.writes.single() as SoundcoreButtonWrite.SetAction
        assertEquals(SoundcoreButtonSide.RIGHT, write.side)
        assertEquals(SoundcoreButtonPressKind.SINGLE, write.pressKind)
        assertEquals(0x63, write.encodedActionByte)
        assertEquals(
            SoundcoreButtonAction.NEXT_SONG,
            mutation.updatedConfig.actionFor(SoundcoreButtonSlot.RIGHT_SINGLE),
        )

        val packets = SoundcorePacket.buildButtonWritePackets(mutation.writes)
        assertEquals(1, packets.size)
        val packet = packets.single()
        val expected = SoundcorePacket.buildPacket(
            byteArrayOf(0x04, 0x81.toByte()),
            byteArrayOf(0x01, 0x02, 0x63),
        )
        assertArrayEquals(expected, packet)
    }

    @Test
    fun `mutating A3947 disable uses 0xF nibble in action byte`() {
        val config = SoundcorePacket.parseStateUpdate(a3947SampleBody)!!.buttonConfig!!
        // Left Long currently has actionByte = 68 = 0x44 -> setting NONE yields 0x4F.
        val mutation = config.withAction(SoundcoreButtonSlot.LEFT_LONG, SoundcoreButtonAction.NONE)!!
        val write = mutation.writes.single() as SoundcoreButtonWrite.SetAction
        assertEquals(SoundcoreButtonPressKind.LONG, write.pressKind)
        assertEquals(0x4F, write.encodedActionByte)
        assertEquals(SoundcoreButtonAction.NONE, mutation.updatedConfig.actionFor(SoundcoreButtonSlot.LEFT_LONG))
        // Right Long stays unaffected (IndividualDisable).
        assertEquals(
            SoundcoreButtonAction.AMBIENT_SOUND_MODE,
            mutation.updatedConfig.actionFor(SoundcoreButtonSlot.RIGHT_LONG),
        )
    }

    @Test
    fun `mutating A3952 disabling double tap disables both sides via SetButtonEnabled`() {
        val config = SoundcorePacket.parseStateUpdate(a3952SampleBody)!!.buttonConfig!!
        val mutation = config.withAction(SoundcoreButtonSlot.LEFT_DOUBLE, SoundcoreButtonAction.NONE)!!
        assertEquals(2, mutation.writes.size)
        val leftEn = mutation.writes[0] as SoundcoreButtonWrite.SetEnabled
        val rightEn = mutation.writes[1] as SoundcoreButtonWrite.SetEnabled
        assertEquals(SoundcoreButtonSide.LEFT, leftEn.side)
        assertEquals(SoundcoreButtonSide.RIGHT, rightEn.side)
        assertEquals(0x10, leftEn.encodedEnabledByte)
        assertEquals(0x10, rightEn.encodedEnabledByte)
        assertEquals(SoundcoreButtonAction.NONE, mutation.updatedConfig.actionFor(SoundcoreButtonSlot.LEFT_DOUBLE))
        assertEquals(SoundcoreButtonAction.NONE, mutation.updatedConfig.actionFor(SoundcoreButtonSlot.RIGHT_DOUBLE))
    }

    @Test
    fun `reset button config packet has expected command and length`() {
        val pkt = SoundcorePacket.buildResetButtonConfigPacket()
        val expected = SoundcorePacket.buildPacket(byteArrayOf(0x04, 0x82.toByte()))
        assertArrayEquals(expected, pkt)
    }

    @Test
    fun `extras serialization round trips configuration accurately`() {
        val original = SoundcorePacket.parseStateUpdate(a3947SampleBody)!!.buttonConfig!!
        val extras = original.toExtras()
        val restored = SoundcoreButtonConfiguration.fromExtras(extras)
        assertEquals(original, restored)
    }
}
