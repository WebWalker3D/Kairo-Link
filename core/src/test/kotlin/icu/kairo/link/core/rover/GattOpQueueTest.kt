package icu.kairo.link.core.rover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class GattOpQueueTest {
    private fun write(uuid: java.util.UUID, b: Int) = GattOp.Write(uuid, byteArrayOf(b.toByte()), false)

    @Test fun stop_jumps_ahead_of_queued_writes() {
        val q = GattOpQueue()
        val read = GattOp.Read(RoverUuids.STATUS)
        val light = write(RoverUuids.LIGHT, 1)
        val stop = write(RoverUuids.STOP, 1)
        q.add(read); q.add(light); q.add(stop)
        assertSame(stop, q.poll())
        assertSame(read, q.poll())
        assertSame(light, q.poll())
        assertNull(q.poll())
    }

    @Test fun two_stops_keep_order() {
        val q = GattOpQueue()
        val light = write(RoverUuids.LIGHT, 1)
        val stop1 = write(RoverUuids.STOP, 1)
        val stop2 = write(RoverUuids.STOP, 2)
        q.add(light); q.add(stop1); q.add(stop2)
        assertSame(stop1, q.poll())
        assertSame(stop2, q.poll())
        assertSame(light, q.poll())
    }

    @Test fun drive_coalesces_in_place() {
        val q = GattOpQueue()
        val a = write(RoverUuids.DRIVE, 1)
        val light = write(RoverUuids.LIGHT, 1)
        val b = write(RoverUuids.DRIVE, 2)
        q.add(a); q.add(light); q.add(b)
        assertEquals(2, q.size)
        assertSame(b, q.poll())
        assertSame(light, q.poll())
    }

    @Test fun clear_empties() {
        val q = GattOpQueue()
        q.add(GattOp.EnableStatus); q.add(write(RoverUuids.STOP, 1))
        q.clear()
        assertEquals(0, q.size)
        assertNull(q.poll())
    }

    @Test fun stop_discards_queued_drives() {
        // A DRIVE still queued when STOP arrives is stale: sent after STOP it would restart the rover.
        val q = GattOpQueue()
        val light = write(RoverUuids.LIGHT, 1)
        q.add(write(RoverUuids.DRIVE, 1)); q.add(light)
        val stop = write(RoverUuids.STOP, 1)
        q.add(stop)
        assertSame(stop, q.poll())
        assertSame(light, q.poll())
        assertNull(q.poll())
    }
}
