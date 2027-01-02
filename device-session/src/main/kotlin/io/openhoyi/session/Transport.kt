package io.openhoyi.session

data class Endpoint(val service: String, val characteristic: String)
data class CharacteristicInfo(val endpoint: Endpoint, val write: Boolean, val writeWithoutResponse: Boolean, val notify: Boolean, val indicate: Boolean, val read: Boolean = false)
sealed interface GattOperation {
    data class Connect(val address: String) : GattOperation
    data object Discover : GattOperation
    data class RequestMtu(val mtu: Int) : GattOperation
    data class Subscribe(val endpoint: Endpoint, val indication: Boolean = false) : GattOperation
    data class Read(val endpoint: Endpoint) : GattOperation
    class Write(val endpoint: Endpoint, bytes: ByteArray, val withResponse: Boolean = true) : GattOperation {
        private val payload=bytes.copyOf()
        val bytes: ByteArray get()=payload.copyOf()
        override fun toString()="Write(endpoint=$endpoint, length=${payload.size}, withResponse=$withResponse)"
    }
}
sealed interface OperationResult {
    class Success(
        val characteristics: List<CharacteristicInfo> = emptyList(),
        readBytes: ByteArray? = null,
    ) : OperationResult {
        private val payload: ByteArray? = readBytes?.copyOf()
        val readBytes: ByteArray? get() = payload?.copyOf()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Success) return false
            return characteristics == other.characteristics && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int =
            31 * characteristics.hashCode() + payload.contentHashCode()

        override fun toString(): String =
            "Success(characteristics=$characteristics, readBytesLength=${payload?.size})"
    }
    data class Failed(val reason: String) : OperationResult
    data class Unknown(val reason: String) : OperationResult
    data class Cancelled(val reason: String) : OperationResult
}
/** One driver instance belongs to exactly one device connection owner. Callbacks are marshalled to the owner's thread. */
interface GattDriver {
    /** false means definitely not submitted; an exception leaves submission uncertain. */
    fun execute(generation: Long, token: Long, operation: GattOperation): Boolean
    fun close(generation: Long)
}
