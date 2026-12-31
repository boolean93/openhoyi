package io.openhoyi.protocol

internal fun verifyHotSwitchFramePolicy() {
    val constant = HotSwitchFrameBuilder.build(
        mode = HotSwitchStageMode.PRESSURE_CONSTANT,
        targetTenths = 90,
        temperatureC = 93,
        remainingSafetyWaterMl = 80,
    )
    check(constant.slot == 7)
    check(!constant.variableFlowLogic)
    check(!constant.pressureLogic)
    check(constant.segmentCount == 2)
    check(constant.firstDurationSeconds == 254)
    check(constant.target1 == 90 && constant.target2 == 90)
    check(constant.maximumWaterMl == 80)
    check(constant.firstFlowTenths == 800 && constant.secondFlowTenths == 800)
    check(HotSwitchFramePolicy.permits(constant))
    check(CustomCurveStartPolicy.permits(constant))
    check(CoffeeCommands.start(constant).frame.size == 20)

    val follow = HotSwitchFrameBuilder.build(
        mode = HotSwitchStageMode.PRESSURE_FOLLOW,
        targetTenths = 60,
        temperatureC = 93,
        remainingSafetyWaterMl = 45,
    )
    check(follow.pressureLogic && !follow.variableFlowLogic)
    check(follow.firstDurationSeconds == 254 && follow.target1 == 60 && follow.target2 == 60)
    check(HotSwitchFramePolicy.permits(follow))

    val flow = HotSwitchFrameBuilder.build(
        mode = HotSwitchStageMode.FLOW,
        targetTenths = 20,
        temperatureC = 94,
        remainingSafetyWaterMl = 60,
    )
    check(flow.variableFlowLogic && flow.firstSegmentFlowMode)
    check(flow.segmentCount == 2 && flow.firstDurationSeconds == 254)
    check(flow.target1 == 20 && flow.target2 == 20)
    check(HotSwitchFramePolicy.permits(flow))
    check(CustomCurveStartPolicy.permits(flow))

    val bloom = HotSwitchFrameBuilder.build(
        mode = HotSwitchStageMode.BLOOM,
        targetTenths = 0,
        temperatureC = 94,
        remainingSafetyWaterMl = 50,
        bloomSeconds = 18,
    )
    check(!bloom.variableFlowLogic && bloom.segmentCount == 2)
    check(bloom.firstDurationSeconds == 0 && bloom.preinfusionSeconds == 21)
    check(bloom.target1 == 5 && bloom.target2 == 10)
    check(HotSwitchFramePolicy.permits(bloom))
    check(CustomCurveStartPolicy.permits(bloom))

    // Unsafe shapes must be rejected.
    check(!HotSwitchFramePolicy.permits(constant.copy(firstDurationSeconds = 0)))
    check(!HotSwitchFramePolicy.permits(constant.copy(firstDurationSeconds = 30)))
    check(!HotSwitchFramePolicy.permits(constant.copy(segmentCount = 1)))
    check(!HotSwitchFramePolicy.permits(constant.copy(target2 = 60)))
    check(!HotSwitchFramePolicy.permits(constant.copy(slot = 1)))
    check(!HotSwitchFramePolicy.permits(constant.copy(maximumWaterMl = 0)))
    check(!HotSwitchFramePolicy.permits(constant.copy(maximumWaterMl = 501)))
    println("PASS hot-switch frame builder and policy invariants")
}
