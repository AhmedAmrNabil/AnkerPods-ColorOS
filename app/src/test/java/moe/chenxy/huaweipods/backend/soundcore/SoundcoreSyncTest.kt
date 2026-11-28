package moe.chenxy.huaweipods.backend.soundcore

import moe.chenxy.huaweipods.pods.NoiseControlMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SoundcoreSyncTest {

    @Before
    fun setUp() {
        SoundcoreStateManager.onDisconnect()
    }

    @After
    fun tearDown() {
        SoundcoreStateManager.onDisconnect()
    }

    private fun buildInboundFrame(cmd0: Int, cmd1: Int, body: ByteArray, corruptChecksum: Boolean = false): ByteArray {
        val totalLen = 5 + 2 + 2 + body.size + 1
        val out = ByteArray(totalLen)
        System.arraycopy(SoundcorePacket.INBOUND_HEADER, 0, out, 0, 5)
        out[5] = cmd0.toByte()
        out[6] = cmd1.toByte()
        out[7] = (totalLen and 0xFF).toByte()
        out[8] = ((totalLen shr 8) and 0xFF).toByte()
        if (body.isNotEmpty()) {
            System.arraycopy(body, 0, out, 9, body.size)
        }
        val checksum = SoundcorePacket.calculateChecksum(out, 0, totalLen - 1)
        out[totalLen - 1] = if (corruptChecksum) (checksum.toInt() xor 0xFF).toByte() else checksum
        return out
    }

    @Test
    fun `parseInboundStep skips bad checksum frame and recovers following valid packet`() {
        val bad = buildInboundFrame(0x01, 0x03, byteArrayOf(0x03, 0x04), corruptChecksum = true)
        val valid = buildInboundFrame(0x01, 0x03, byteArrayOf(0x04, 0x05))
        val stream = bad + valid

        val step = SoundcorePacket.parseInboundStep(stream, stream.size)
        assertTrue(step is SoundcoreInboundParseResult.Packet)
        val packetStep = step as SoundcoreInboundParseResult.Packet
        assertEquals(SoundcorePacket.CMD_BATTERY_LEVEL, packetStep.packet.command)
        assertEquals(stream.size, packetStep.consumed)
    }

    @Test
    fun `parseInboundStep discards standalone corrupt frame instead of stalling buffer`() {
        val bad = buildInboundFrame(0x01, 0x03, byteArrayOf(0x03, 0x04), corruptChecksum = true)
        val step = SoundcorePacket.parseInboundStep(bad, bad.size)
        assertTrue(step is SoundcoreInboundParseResult.Discard)
        assertEquals(bad.size, (step as SoundcoreInboundParseResult.Discard).count)
    }

    @Test
    fun `parseInboundStep skips invalid length header and preserves trailing partial header`() {
        val fakeHeaderBadLen = byteArrayOf(
            0x09, 0xFF.toByte(), 0x00, 0x00, 0x01,
            0x01, 0x01,
            0x05, 0x00, // length=5 (<10 invalid)
            0x00,
        )
        val trailingPartialHeader = byteArrayOf(0x09, 0xFF.toByte(), 0x00)
        val stream = fakeHeaderBadLen + trailingPartialHeader

        val step = SoundcorePacket.parseInboundStep(stream, stream.size)
        assertTrue(step is SoundcoreInboundParseResult.Discard)
        assertEquals(fakeHeaderBadLen.size, (step as SoundcoreInboundParseResult.Discard).count)
    }

    @Test
    fun `parseInboundStep drops leading garbage before incomplete valid packet`() {
        val garbage = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val valid = buildInboundFrame(0x01, 0x02, byteArrayOf(0x00, 0x01))
        val incompleteValid = valid.copyOfRange(0, valid.size - 2)
        val stream = garbage + incompleteValid

        val step = SoundcorePacket.parseInboundStep(stream, stream.size)
        assertTrue(step is SoundcoreInboundParseResult.Discard)
        assertEquals(garbage.size, (step as SoundcoreInboundParseResult.Discard).count)

        val nextStep = SoundcorePacket.parseInboundStep(incompleteValid, incompleteValid.size)
        assertEquals(SoundcoreInboundParseResult.NeedMore, nextStep)

        val fullStep = SoundcorePacket.parseInboundStep(valid, valid.size)
        assertTrue(fullStep is SoundcoreInboundParseResult.Packet)
        assertEquals(SoundcorePacket.CMD_TWS_STATUS, (fullStep as SoundcoreInboundParseResult.Packet).packet.command)
    }

    @Test
    fun `updateFromDualBatteryLevel preserves charging and case state`() {
        assertTrue(SoundcoreStateManager.processBatteryReading(
            rawL = 3,
            rawR = 4,
            rawCase = 5,
            leftChg = true,
            rightChg = false,
            caseChg = true,
        ))
        assertTrue(SoundcoreStateManager.isLeftCharging)
        assertFalse(SoundcoreStateManager.isRightCharging)
        assertTrue(SoundcoreStateManager.isCaseCharging)
        assertEquals(100, SoundcoreStateManager.caseBattery)

        assertTrue(SoundcoreStateManager.updateFromDualBatteryLevel(byteArrayOf(0x02, 0x05)))
        assertEquals(40, SoundcoreStateManager.leftBattery)
        assertEquals(100, SoundcoreStateManager.rightBattery)
        assertTrue(SoundcoreStateManager.isLeftCharging)
        assertFalse(SoundcoreStateManager.isRightCharging)
        assertTrue(SoundcoreStateManager.isCaseCharging)
        assertEquals(100, SoundcoreStateManager.caseBattery)
    }

    @Test
    fun `single earbud connected does not report fake 100 percent for absent side or unseen case`() {
        assertTrue(SoundcoreStateManager.processBatteryReading(
            rawL = 255,
            rawR = 3,
            rawCase = 255,
            leftChg = false,
            rightChg = false,
            caseChg = false,
        ))
        val battery = SoundcoreStateManager.toBatteryParams()
        assertFalse(battery.left?.isConnected ?: true)
        assertEquals(0, battery.left?.battery)
        assertTrue(battery.right?.isConnected ?: false)
        assertEquals(60, battery.right?.battery)
        assertFalse(battery.case?.isConnected ?: true)
    }

    @Test
    fun `a3952 state update extracts ldac flag at offset 133`() {
        val body = ByteArray(140)
        body[0] = 0x00
        body[1] = 0x01
        body[2] = 0x04 // L 80%
        body[3] = 0x05 // R 100%
        "3952".toByteArray(Charsets.US_ASCII).copyInto(body, destinationOffset = 16)
        body[121] = 0x00 // ANC
        body[130] = 0x03 // Case 60%
        body[133] = 0x01 // LDAC enabled

        assertTrue(SoundcoreStateManager.updateFromStateUpdate(body, SoundcoreModel.A3952))
        assertEquals(SoundcoreModel.A3952, SoundcoreStateManager.activeModel)
        assertEquals(true, SoundcoreStateManager.ldac)
        assertNotNull(SoundcoreStateManager.toBatteryParams().case)
        assertEquals(60, SoundcoreStateManager.toBatteryParams().case?.battery)
    }

    @Test
    fun `sync policy relaxes throttle before first ready state and gates ldac to a3947`() {
        assertTrue(
            SoundcoreSyncPolicy.shouldAllowRequestState(
                force = false,
                hasReceivedStateUpdate = false,
                isReady = false,
                elapsedSinceLastMs = 300L,
            ),
        )
        assertFalse(
            SoundcoreSyncPolicy.shouldAllowRequestState(
                force = false,
                hasReceivedStateUpdate = true,
                isReady = true,
                elapsedSinceLastMs = 300L,
            ),
        )
        assertEquals(
            SoundcoreSyncPolicy.UNREADY_HEARTBEAT_INTERVAL_MS,
            SoundcoreSyncPolicy.heartbeatIntervalMs(hasReceivedStateUpdate = false, isReady = false),
        )
        assertEquals(
            SoundcoreSyncPolicy.STEADY_HEARTBEAT_INTERVAL_MS,
            SoundcoreSyncPolicy.heartbeatIntervalMs(hasReceivedStateUpdate = true, isReady = true),
        )
        assertTrue(
            SoundcoreSyncPolicy.shouldRequestLdacAfterStateUpdate(
                model = SoundcoreModel.A3947,
                ldac = null,
                hasRequestedLdac = false,
            ),
        )
        assertFalse(
            SoundcoreSyncPolicy.shouldRequestLdacAfterStateUpdate(
                model = SoundcoreModel.A3952,
                ldac = null,
                hasRequestedLdac = false,
            ),
        )
        assertFalse(SoundcoreSyncPolicy.shouldBroadcastAnc(NoiseControlMode.UNKNOWN))
        assertTrue(SoundcoreSyncPolicy.shouldBroadcastAnc(NoiseControlMode.OFF))
    }

    @Test
    fun `a3947 surround sound packet ack and state update offset 148`() {
        val onPacket = SoundcorePacket.buildSetSurroundSoundPacket(true)
        assertEquals(
            listOf(0x08, 0xEE, 0x00, 0x00, 0x00, 0x02, 0x86, 0x0B, 0x00, 0x01, 0x8A),
            onPacket.map { it.toInt() and 0xFF },
        )
        val offPacket = SoundcorePacket.buildSetSurroundSoundPacket(false)
        assertEquals(
            listOf(0x08, 0xEE, 0x00, 0x00, 0x00, 0x02, 0x86, 0x0B, 0x00, 0x00, 0x89),
            offPacket.map { it.toInt() and 0xFF },
        )

        val ack = buildInboundFrame(0x02, 0x86, byteArrayOf())
        val parsedAck = SoundcorePacket.parseInboundStep(ack, ack.size)
        assertTrue(parsedAck is SoundcoreInboundParseResult.Packet)
        assertEquals(
            SoundcorePacket.CMD_SET_SURROUND_SOUND,
            (parsedAck as SoundcoreInboundParseResult.Packet).packet.command,
        )

        val body = ByteArray(159)
        body[0] = 0x01
        body[1] = 0x01
        body[2] = 0x05 // L 100%
        body[3] = 0x05 // R 100%
        "3947".toByteArray(Charsets.US_ASCII).copyInto(body, destinationOffset = 16)
        body[126] = 0x00
        body[139] = 0x05
        body[148] = 0x01
        assertTrue(SoundcoreStateManager.updateFromStateUpdate(body, SoundcoreModel.A3947))
        assertEquals(true, SoundcoreStateManager.surroundSound)

        body[148] = 0x00
        assertTrue(SoundcoreStateManager.updateFromStateUpdate(body, SoundcoreModel.A3947))
        assertEquals(false, SoundcoreStateManager.surroundSound)
    }
}
