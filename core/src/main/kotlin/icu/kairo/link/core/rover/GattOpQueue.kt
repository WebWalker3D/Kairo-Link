package icu.kairo.link.core.rover

import java.util.UUID

sealed interface GattOp {
    data class Read(val uuid: UUID) : GattOp
    class Write(val uuid: UUID, val value: ByteArray, val noResponse: Boolean) : GattOp
    object EnableStatus : GattOp
}

/**
 * The rover engine's pending GATT operations (one runs at a time).
 * STOP goes to the front, behind any STOP already there, so nothing queued delays it,
 * and it discards any queued DRIVE so STOP is always the last word.
 * A new DRIVE replaces a queued one in place: only the newest command matters.
 */
class GattOpQueue {
    private val ops = ArrayDeque<GattOp>()

    val size: Int get() = ops.size

    fun add(op: GattOp) {
        if (op is GattOp.Write && op.uuid == RoverUuids.STOP) {
            // Any DRIVE still queued is stale: sent after this STOP it would restart the rover.
            ops.removeAll { it is GattOp.Write && it.uuid == RoverUuids.DRIVE }
            val firstNonStop = ops.indexOfFirst { !(it is GattOp.Write && it.uuid == RoverUuids.STOP) }
            ops.add(if (firstNonStop < 0) ops.size else firstNonStop, op)
            return
        }
        if (op is GattOp.Write && op.uuid == RoverUuids.DRIVE) {
            val queued = ops.indexOfFirst { it is GattOp.Write && it.uuid == RoverUuids.DRIVE }
            if (queued >= 0) { ops[queued] = op; return }
        }
        ops.addLast(op)
    }

    fun poll(): GattOp? = ops.removeFirstOrNull()

    fun clear() = ops.clear()
}
