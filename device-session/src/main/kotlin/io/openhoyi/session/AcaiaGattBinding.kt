package io.openhoyi.session

/** Immutable connection-local Acaia GATT profile selection based on discovered UUIDs. Never probes by writing. */
internal object AcaiaGattBinding {
    fun resolve(discovered: List<CharacteristicInfo>): AcaiaScaleProtocolAdapter? {
        val apService = AcaiaPearlScaleProtocolAdapter.writeEndpoint.service
        val legacyService = AcaiaLegacyScaleProtocolAdapter.writeEndpoint.service
        val knownServices = setOf(apService, legacyService)
        val known = discovered.filter { it.endpoint.service in knownServices }
        // Android addresses characteristics by UUID, not instance. Require uniqueness before property checks.
        if (known.groupBy { it.endpoint }.any { it.value.size != 1 }) return null

        val candidates = mutableListOf<AcaiaScaleProtocolAdapter>()

        val apWrite = known.singleOrNull {
            it.endpoint == AcaiaPearlScaleProtocolAdapter.writeEndpoint && (it.write || it.writeWithoutResponse)
        }
        val apNotify = known.singleOrNull {
            it.endpoint == AcaiaPearlScaleProtocolAdapter.notifyEndpoint && (it.notify || it.indicate)
        }
        if (apWrite != null && apNotify != null) {
            candidates += AcaiaPearlScaleProtocolAdapter
        }

        val legacyChar = known.singleOrNull {
            it.endpoint == AcaiaLegacyScaleProtocolAdapter.writeEndpoint &&
                (it.write || it.writeWithoutResponse) && (it.notify || it.indicate)
        }
        if (legacyChar != null) {
            candidates += AcaiaLegacyScaleProtocolAdapter
        }

        return candidates.singleOrNull()
    }
}
