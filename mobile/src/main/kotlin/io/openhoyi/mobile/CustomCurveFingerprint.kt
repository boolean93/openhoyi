package io.openhoyi.mobile

internal object CustomCurveFingerprint {
    /** Only recipe parameters, not the editable display name or live scale connection. */
    fun of(document: CustomCurveDocument): String {
        document.validate()
        val normalized = buildString {
            append("custom-curve-parameters-v1|")
            append(document.temperatureC).append('|')
            append(document.targetHundredthsGram).append('|')
            append(document.controlMode.name).append('|')
            append(document.stages.size).append('|')
            document.stages.forEach { append(it.target).append(',').append(it.waterTenthsMl).append(';') }
            // Keep historical schema-1 fingerprints stable until an explicit ceiling is saved.
            document.totalWaterLimitMl?.let { append("|totalWaterLimitMl=").append(it) }
            document.configuration?.let { c ->
                append("|configuration-v3=").append(c.pressureLogic).append(',').append(c.variableFlowLogic)
                    .append(',').append(c.firstSegmentFlowMode).append(',').append(c.preinfusionSeconds)
                    .append(',').append(c.firstDurationSeconds).append(',').append(c.compensationHundredthsGram)
                c.inactiveStages.forEach { append(';').append(it.target).append(',').append(it.waterTenthsMl) }
            }
            document.advancedProfile?.let { adv ->
                append("|advanced-v4=").append(adv.compensationHundredthsGram)
                adv.stages.forEach { s ->
                    append(';').append(s.action.name).append(',').append(s.targetTenths)
                        .append(',').append(s.exitType.name).append(',').append(s.exitValue)
                        .append(',').append(s.safetyTimeoutSeconds ?: -1)
                        .append(',').append(s.safetyWaterMl ?: -1)
                }
            }
        }
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
