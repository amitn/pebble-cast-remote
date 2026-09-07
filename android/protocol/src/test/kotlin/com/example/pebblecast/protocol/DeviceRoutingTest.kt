package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Device enumeration and selection, protocol.md §13.
 *
 * The cases here are the §10 matrix rows this revision added, plus the two invariants §13.2
 * exists to protect: an entry reply is still a complete STATUS, and `DEVICE_LIST_NAME` never
 * collides with `DEVICE_NAME`.
 */
class DeviceRoutingTest {

    private val cast = FakeCastCommands()
    private val router = CommandRouter(cast)

    private fun listDevices(index: Int, requestId: Int = 1): Map<Int, Any> =
        router.handle(commandFields(Protocol.CMD_LIST_DEVICES, requestId, index))

    private fun selectDevice(index: Int, requestId: Int = 1): Map<Int, Any> =
        router.handle(commandFields(Protocol.CMD_SELECT_DEVICE, requestId, index))

    private fun errorCodeOf(reply: Map<Int, Any>): Int = reply[Protocol.KEY_ERROR_CODE] as Int

    // ---- §13.1 one entry per message ----------------------------------------------------

    @Test
    fun `an entry carries count, index and name`() {
        cast.discoveredDevices = listOf("Kitchen Speakers", "Living Room TV", "Bedroom Group")

        val reply = listDevices(1)

        assertEquals(3, reply[Protocol.KEY_DEVICE_COUNT])
        assertEquals(1, reply[Protocol.KEY_DEVICE_INDEX])
        assertEquals("Living Room TV", reply[Protocol.KEY_DEVICE_LIST_NAME])
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply))
    }

    @Test
    fun `an entry reply is still a complete STATUS`() {
        cast.discoveredDevices = listOf("Kitchen Speakers")

        val reply = listDevices(0)

        // §13.2 - the three device keys are additive; every §6.4 key still has to be there, so
        // the picker keeps getting playback updates while it is open.
        assertTrue(
            reply.keys.containsAll(COMPLETE_STATUS_KEYS),
            "an entry reply dropped a STATUS key: ${COMPLETE_STATUS_KEYS - reply.keys}",
        )
        assertEquals(Protocol.MSG_STATUS, reply[Protocol.KEY_MESSAGE_TYPE])
    }

    @Test
    fun `the listed name never overwrites the current device name`() {
        // §13.2 - the whole reason key 30 exists rather than reusing key 17.
        cast.currentSnapshot = sampleSnapshot(deviceName = "Living Room TV")
        cast.discoveredDevices = listOf("Kitchen Speakers", "Living Room TV")

        val reply = listDevices(0)

        assertEquals("Living Room TV", reply[Protocol.KEY_DEVICE_NAME], "current device")
        assertEquals("Kitchen Speakers", reply[Protocol.KEY_DEVICE_LIST_NAME], "listed device")
        assertNotEquals(reply[Protocol.KEY_DEVICE_NAME], reply[Protocol.KEY_DEVICE_LIST_NAME])
    }

    @Test
    fun `a listed name is truncated on a UTF-8 boundary`() {
        // Four-byte code points, so a naive byte cut would split one and produce U+FFFD.
        cast.discoveredDevices = listOf("📺".repeat(20))

        val name = listDevices(0)[Protocol.KEY_DEVICE_LIST_NAME] as String

        assertTrue(name.utf8Size() <= Protocol.DEVICE_NAME_MAX_BYTES - 1, "budget overrun")
        assertTrue(name.isWellFormedUtf8(), "truncation split a code point")
    }

    // ---- §13.3 rule 1, the cap ----------------------------------------------------------

    @Test
    fun `the reported count is capped at DEVICE_LIST_MAX`() {
        cast.discoveredDevices = (1..40).map { "Device $it" }

        val reply = listDevices(0)

        assertEquals(Protocol.DEVICE_LIST_MAX, reply[Protocol.KEY_DEVICE_COUNT])
    }

    @Test
    fun `an index past the cap is refused even though the device exists`() {
        cast.discoveredDevices = (1..40).map { "Device $it" }

        val reply = listDevices(Protocol.DEVICE_LIST_MAX)

        // The watch has no room for it, so the phone must not describe it (§13.3 rule 1).
        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
    }

    // ---- §13.3 rule 2, LIST_DEVICES is exempt from dedup --------------------------------

    @Test
    fun `a repeated list request is answered again`() {
        cast.discoveredDevices = listOf("Kitchen Speakers", "Living Room TV")

        val first = listDevices(1, requestId = 7)
        val second = listDevices(1, requestId = 7)

        assertEquals("Living Room TV", first[Protocol.KEY_DEVICE_LIST_NAME])
        assertEquals(
            "Living Room TV",
            second[Protocol.KEY_DEVICE_LIST_NAME],
            "a retried entry must be answered, not swallowed by the deduplicator",
        )
    }

    @Test
    fun `listing devices is not a state change`() {
        cast.discoveredDevices = listOf("Kitchen Speakers")

        listDevices(0)

        assertEquals(0, cast.totalCommandCalls, "listing must touch no state-changing verb")
    }

    // ---- §13.3 rule 3, SELECT_DEVICE is deduplicated -------------------------------------

    @Test
    fun `selecting a device dispatches once`() {
        cast.discoveredDevices = listOf("Kitchen Speakers", "Living Room TV")

        selectDevice(1, requestId = 9)

        assertEquals(1, cast.selectDeviceCalls)
        assertEquals(listOf(1), cast.selectedIndices)
    }

    @Test
    fun `a retried select does not rebuild the session twice`() {
        cast.discoveredDevices = listOf("Kitchen Speakers", "Living Room TV")

        selectDevice(1, requestId = 9)
        val retry = selectDevice(1, requestId = 9)

        assertEquals(1, cast.selectDeviceCalls, "a retry must not tear the session down again")
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(retry), "a suppressed retry is not an error")
    }

    @Test
    fun `selecting a device does not stop what is playing`() {
        cast.currentSnapshot = sampleSnapshot(title = "Big Buck Bunny", durationSeconds = 596L)
        cast.discoveredDevices = listOf("Kitchen Speakers", "Living Room TV")

        val reply = selectDevice(1)

        // §13.3 rule 6 - selecting joins the application already running on the device. The
        // watch points somewhere new; the media is untouched. A reply that blanked the title
        // would mean the phone had taken the device over, which is the bug this asserts against.
        assertEquals("Living Room TV", reply[Protocol.KEY_DEVICE_NAME])
        assertEquals("Big Buck Bunny", reply[Protocol.KEY_TITLE])
        assertEquals(596L, reply[Protocol.KEY_DURATION_SECONDS])
    }

    // ---- §13.3 rule 4 and 7, a list that shrinks -----------------------------------------

    @Test
    fun `an out of range index fails with COMMAND_FAILED, not MALFORMED`() {
        cast.discoveredDevices = listOf("Kitchen Speakers")

        val reply = listDevices(5)

        // The message was well formed; the device is simply gone (§13.3 rule 4).
        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
    }

    @Test
    fun `a refused entry still reports the live count`() {
        cast.discoveredDevices = listOf("Kitchen Speakers", "Living Room TV", "Bedroom Group")
        assertEquals(3, listDevices(2, requestId = 1)[Protocol.KEY_DEVICE_COUNT])

        // Two devices drop off the network between one entry and the next.
        cast.discoveredDevices = listOf("Kitchen Speakers")
        val reply = listDevices(2, requestId = 2)

        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
        assertEquals(
            1,
            reply[Protocol.KEY_DEVICE_COUNT],
            "the count is how the watch learns to discard entries past the new end",
        )
    }

    @Test
    fun `selecting a device that has gone fails without dispatching`() {
        cast.discoveredDevices = listOf("Kitchen Speakers")

        val reply = selectDevice(3)

        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
        assertEquals(0, cast.selectDeviceCalls, "no session may be torn down for a missing device")
        assertEquals(1, reply[Protocol.KEY_DEVICE_COUNT])
    }

    @Test
    fun `a negative index is refused rather than wrapped`() {
        cast.discoveredDevices = listOf("Kitchen Speakers")

        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(listDevices(-1)))
        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(selectDevice(-1, requestId = 2)))
        assertEquals(0, cast.selectDeviceCalls)
    }

    @Test
    fun `no devices discovered yet reports a count of zero rather than an empty name`() {
        cast.discoveredDevices = emptyList()

        val reply = listDevices(0)

        assertEquals(0, reply[Protocol.KEY_DEVICE_COUNT])
        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
    }

    // ---- the Cast SDK throwing -----------------------------------------------------------

    @Test
    fun `a throw from devices degrades to a count of zero`() {
        // devices() reaches into the Cast SDK, so it can throw exactly like snapshot() can, and
        // handle() must still answer (§11 - it never throws).
        cast.throwOnDevices = IllegalStateException("Cast not ready")

        val reply = listDevices(0)

        assertEquals(0, reply[Protocol.KEY_DEVICE_COUNT])
        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
    }

    @Test
    fun `a throw from selectDevice becomes COMMAND_FAILED`() {
        cast.discoveredDevices = listOf("Kitchen Speakers")
        cast.throwOnCommand = IllegalStateException("route vanished")

        val reply = selectDevice(0)

        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
    }
}
