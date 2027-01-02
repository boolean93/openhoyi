(function () {
  'use strict';

  var VERSION_V1 = 1;
  var VERSION_V2 = 2;
  var VERSION_V3 = 3;
  var VERSION_V4 = 4;
  var MAX_SUPPORTED_VERSION = 4;
  var V3_CATEGORIES = ['深烘', '中烘', '浅烘', '超萃'];
  var V3_ACTIONS = ['pressure_constant', 'pressure_follow', 'flow', 'bloom'];
  var V3_EXIT_TYPES = ['weight', 'time', 'water'];
  var V4_EXIT_TYPES = ['weight', 'time', 'water', 'pressure_over', 'pressure_under', 'flow_over', 'flow_under'];
  var COLOR_PRESSURE = '#2563EB';
  var COLOR_FLOW = '#111315';
  var COLOR_BLOOM = '#9CA3AF';
  var FLOW_STAGE_SHADES = ['#111315', '#3E444D', '#6B7280', '#9CA3AF'];
  var SVG_NS = 'http://www.w3.org/2000/svg';
  var MAX_PAYLOAD_CHARS = 2048;
  var MAX_NAME_BYTES = 300;
  var MIN_SETTLE_SECONDS = 4;
  var HIGH_PRESSURE_WARNING_TENTHS_BAR = 20;

  function crc16(bytes, length) {
    var crc = 0xffff;
    for (var i = 0; i < length; i++) {
      crc ^= (bytes[i] & 0xff) << 8;
      for (var b = 0; b < 8; b++) {
        crc = (crc & 0x8000) !== 0 ? ((crc << 1) ^ 0x1021) & 0xffff : (crc << 1) & 0xffff;
      }
    }
    return crc;
  }

  function decodeBase64Url(input) {
    if (!input || input.length > MAX_PAYLOAD_CHARS || !/^[A-Za-z0-9_-]+$/.test(input)) {
      throw new Error('Invalid base64url payload');
    }
    var padded = input.replace(/-/g, '+').replace(/_/g, '/');
    while (padded.length % 4 !== 0) padded += '=';
    var binary = atob(padded);
    var out = new Uint8Array(binary.length);
    for (var i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i);
    var canonical = btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    if (canonical !== input) throw new Error('Non-canonical base64url payload');
    return out;
  }

  function decodeUtf8(bytes, offset, length) {
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(offset, offset + length));
  }

  function formatFixed(raw, decimals) {
    var sign = raw < 0 ? '-' : '';
    var abs = Math.abs(raw);
    if (decimals === 0) return sign + String(abs);
    var factor = decimals === 1 ? 10 : 100;
    var whole = Math.floor(abs / factor);
    var frac = String(abs % factor).padStart(decimals, '0').replace(/0+$/, '');
    return frac ? sign + whole + '.' + frac : sign + whole;
  }

  function formatDuration(seconds) {
    var total = Math.max(1, Math.round(seconds));
    if (total < 120) return total + 's';
    var mins = Math.floor(total / 60);
    var rem = total % 60;
    return rem > 0 ? mins + 'm ' + rem + 's' : mins + 'm';
  }

  function decodeV1Body(bytes, start, end) {
    if (end - start < 10) throw new Error('Payload too short');
    var offset = start;
    function need(n) {
      if (offset + n > end) throw new Error('Truncated payload');
    }
    function u8() { need(1); return bytes[offset++]; }
    function u16() { need(2); var v = (bytes[offset] << 8) | bytes[offset + 1]; offset += 2; return v; }
    function i16() { var v = u16(); return v >= 0x8000 ? v - 0x10000 : v; }

    var version = u8();
    if (version !== VERSION_V1) throw new Error('Invalid v1 curve version');

    var flags1 = u8();
    var schema = flags1 & 0x03;
    if (schema < 1 || schema > 3) throw new Error('Unsupported schema');
    var modeCode = (flags1 >>> 2) & 0x03;
    var controlMode = modeCode === 0 ? 'pressure' : modeCode === 1 ? 'flow' : modeCode === 2 ? 'flow-raw' : null;
    if (!controlMode) throw new Error('Unsupported mode');
    var stageCount = ((flags1 >>> 4) & 0x03) + 1;
    var hasLimit = (flags1 & 0x40) !== 0;
    var hasUuid = (flags1 & 0x80) !== 0;
    if (hasUuid) { need(16); offset += 16; }

    var temperatureC = u8();
    var targetHundredthsGram = u16();
    var totalWaterLimitMl = hasLimit ? u16() : null;
    if (schema === 1 && hasLimit) throw new Error('Invalid schema 1 limit');
    if (schema === 2 && !hasLimit) throw new Error('Missing schema 2 limit');

    var configuration = null;
    if (schema === 3) {
      var cfgFlags = u8();
      if ((cfgFlags & 0xf8) !== 0) throw new Error('Unknown config flags');
      configuration = {
        pressureLogic: (cfgFlags & 0x01) !== 0,
        variableFlowLogic: (cfgFlags & 0x02) !== 0,
        firstSegmentFlowMode: (cfgFlags & 0x04) !== 0,
        preinfusionSeconds: u8(),
        firstDurationSeconds: u8(),
        compensationHundredthsGram: i16(),
      };
    }

    var stageTotal = schema === 3 ? 4 : stageCount;
    var rawStages = [];
    for (var s = 0; s < stageTotal; s++) {
      rawStages.push({ target: u8(), waterTenthsMl: u16() });
    }
    var stages = rawStages.slice(0, stageCount);

    var nameLen = u16();
    if (nameLen < 1 || nameLen > MAX_NAME_BYTES) throw new Error('Invalid name length');
    need(nameLen);
    var name = decodeUtf8(bytes, offset, nameLen);
    offset += nameLen;
    if (offset !== end) throw new Error('Trailing bytes');

    if (!name.trim() || name.length > 100) throw new Error('Invalid name');
    if (temperatureC < 75 || temperatureC > 105) throw new Error('Temperature out of range');
    if (targetHundredthsGram > 20000) throw new Error('Weight out of range');
    if (controlMode === 'flow' && !configuration) throw new Error('Flow mode requires config');
    if (configuration) {
      if (controlMode === 'flow-raw') throw new Error('Invalid raw config');
      if ((controlMode === 'flow') !== configuration.variableFlowLogic) throw new Error('Mode mismatch');
      if (configuration.firstSegmentFlowMode && !configuration.variableFlowLogic) throw new Error('Invalid first stage');
      if (configuration.preinfusionSeconds > 127 || configuration.firstDurationSeconds > 255) throw new Error('Duration out of range');
      if (configuration.compensationHundredthsGram < -10000 || configuration.compensationHundredthsGram > 10000) throw new Error('Compensation out of range');
    }

    var assignedTenths = 0;
    for (var idx = 0; idx < stages.length; idx++) {
      var st = stages[idx];
      var flowSt = Boolean(configuration && configuration.variableFlowLogic && (idx > 0 || configuration.firstSegmentFlowMode));
      var minT = controlMode === 'flow-raw' ? 0 : (flowSt ? 10 : (controlMode === 'flow' ? 5 : 0));
      var maxT = controlMode === 'flow-raw' ? 255 : (flowSt || controlMode === 'flow' ? 100 : 120);
      if (st.target < minT || st.target > maxT) throw new Error('Stage target out of range');
      var minW = (controlMode === 'pressure' && !configuration) ? 1 : 0;
      var maxW = controlMode === 'flow' ? 9990 : 65535;
      if (st.waterTenthsMl < minW || st.waterTenthsMl > maxW) throw new Error('Stage water out of range');
      assignedTenths += st.waterTenthsMl;
    }
    if (controlMode === 'flow') {
      if (stages.length < 2 || stages.length > 4 || configuration.firstDurationSeconds > 254) {
        throw new Error('Invalid flow stage layout');
      }
      if (stages[0].waterTenthsMl <= 0 && configuration.firstDurationSeconds <= 0) {
        throw new Error('Invalid first flow stage');
      }
      for (var k = 1; k < stages.length; k++) {
        if (stages[k].waterTenthsMl <= 0) throw new Error('Flow stage water required');
      }
    }
    if (totalWaterLimitMl !== null) {
      var maxLimit = controlMode === 'flow-raw' ? 65535 : Math.max(Math.floor((assignedTenths + 9) / 10), 800);
      if (totalWaterLimitMl < 1 || totalWaterLimitMl > maxLimit) throw new Error('Water limit out of range');
    }

    return {
      kind: 'curve',
      version: VERSION_V1,
      schema: schema,
      name: name,
      temperatureC: temperatureC,
      targetHundredthsGram: targetHundredthsGram,
      controlMode: controlMode,
      stages: stages,
      totalWaterLimitMl: totalWaterLimitMl,
      configuration: configuration,
    };
  }

  function decodeV2Body(bytes, start, end) {
    if (end - start < 10) throw new Error('Sequence payload truncated');
    var offset = start;
    function need(n) {
      if (offset + n > end) throw new Error('Sequence payload truncated');
    }
    function u8() { need(1); return bytes[offset++]; }
    function u16() { need(2); var v = (bytes[offset] << 8) | bytes[offset + 1]; offset += 2; return v; }

    var version = u8();
    if (version !== VERSION_V2) throw new Error('Invalid v2 sequence version');
    var seqFlags = u8();
    if ((seqFlags & 0xfe) !== 0) throw new Error('Unknown sequence flag bits');
    var mode = (seqFlags & 0x01) === 0 ? 'auto-pour' : 'custom-group';
    var targetHundredthsGram = u16();
    var nameLen = u16();
    if (nameLen < 1 || nameLen > MAX_NAME_BYTES) throw new Error('Invalid sequence name length');
    need(nameLen);
    var name = decodeUtf8(bytes, offset, nameLen);
    offset += nameLen;

    if (!name.trim() || name.length > 100) throw new Error('Invalid sequence name');
    if (targetHundredthsGram > 60000 || targetHundredthsGram % 10 !== 0) {
      throw new Error('Invalid sequence target weight');
    }

    if (mode === 'auto-pour') {
      var apFlags = u8();
      if ((apFlags & 0xf8) !== 0) throw new Error('Unknown auto-pour flag bits');
      var pours = u8();
      var waterPerPourMl = u8();
      var firstPourMl = (apFlags & 0x01) !== 0 ? u8() : null;
      var flowTenthsMlPerSecond = u8();
      var cycleEverySeconds = u8();
      var firstCycleSeconds = (apFlags & 0x02) !== 0 ? u8() : null;
      var startTemperatureC = u8();
      var laterTemperatureC = (apFlags & 0x04) !== 0 ? u8() : null;
      var changeAtPour = u8();
      var doseTenthsGram = u16();
      if (offset !== end) throw new Error('Unexpected trailing bytes in sequence payload');

      if (pours < 2 || pours > 10) throw new Error('Pours out of range');
      if (waterPerPourMl < 10 || waterPerPourMl > 200) throw new Error('Water per pour out of range');
      if (firstPourMl !== null && (firstPourMl < 10 || firstPourMl > 200)) throw new Error('First pour out of range');
      if (flowTenthsMlPerSecond < 10 || flowTenthsMlPerSecond > 100) throw new Error('Flow out of range');
      if (cycleEverySeconds < 10 || cycleEverySeconds > 180) throw new Error('Cycle interval out of range');
      if (firstCycleSeconds !== null && (firstCycleSeconds < 10 || firstCycleSeconds > 180)) {
        throw new Error('First cycle out of range');
      }
      if (startTemperatureC < 75 || startTemperatureC > 105) throw new Error('Invalid start temperature');
      if (laterTemperatureC !== null && (laterTemperatureC < 75 || laterTemperatureC > 105)) {
        throw new Error('Invalid later temperature');
      }
      if (changeAtPour < 2 || changeAtPour > pours) throw new Error('changeAtPour out of range');
      if (doseTenthsGram < 50 || doseTenthsGram > 500) throw new Error('Dose out of range');
      var effectiveFirstPourMl = firstPourMl !== null ? firstPourMl : waterPerPourMl;
      var totalWaterMl = effectiveFirstPourMl + (pours - 1) * waterPerPourMl;
      if (totalWaterMl < 20 || totalWaterMl > 1600) throw new Error('Total water out of range');

      return {
        kind: 'sequence',
        version: VERSION_V2,
        mode: 'auto-pour',
        name: name,
        targetHundredthsGram: targetHundredthsGram,
        autoPour: {
          pours: pours,
          waterPerPourMl: waterPerPourMl,
          firstPourMl: firstPourMl,
          flowTenthsMlPerSecond: flowTenthsMlPerSecond,
          cycleEverySeconds: cycleEverySeconds,
          firstCycleSeconds: firstCycleSeconds,
          startTemperatureC: startTemperatureC,
          laterTemperatureC: laterTemperatureC,
          changeAtPour: changeAtPour,
          doseTenthsGram: doseTenthsGram,
        },
        customGroup: null,
      };
    }

    var groupRepeatCount = u8();
    var stepCount = u8();
    if (groupRepeatCount < 1 || groupRepeatCount > 5) throw new Error('Group repeat out of range');
    if (stepCount < 1 || stepCount > 10) throw new Error('Sequence step count out of range');

    var steps = [];
    var expanded = 0;
    for (var i = 0; i < stepCount; i++) {
      var repeatCount = u8();
      var restAfterSeconds = u8();
      var stepNameLen = u16();
      if (stepNameLen < 1 || stepNameLen > MAX_NAME_BYTES) throw new Error('Invalid step name length');
      need(stepNameLen);
      var stepName = decodeUtf8(bytes, offset, stepNameLen);
      offset += stepNameLen;
      var curveBodyLen = u16();
      if (curveBodyLen < 10) throw new Error('Invalid embedded curve length');
      need(curveBodyLen);
      var curve = decodeV1Body(bytes, offset, offset + curveBodyLen);
      offset += curveBodyLen;

      if (!stepName.trim() || stepName.length > 100) throw new Error('Invalid step name');
      if (repeatCount < 1 || repeatCount > 10) throw new Error('Step repeat out of range');
      if (restAfterSeconds < MIN_SETTLE_SECONDS || restAfterSeconds > 180) {
        throw new Error('Step rest out of range');
      }
      if (curve.controlMode === 'flow-raw') throw new Error('Step curve is not executable');
      expanded += repeatCount;
      steps.push({
        stepName: stepName,
        curve: curve,
        repeatCount: repeatCount,
        restAfterSeconds: restAfterSeconds,
      });
    }
    if (offset !== end) throw new Error('Unexpected trailing bytes in sequence payload');
    var totalRuns = expanded * groupRepeatCount;
    if (totalRuns < 2 || totalRuns > 20) throw new Error('Total sequence runs out of range');

    return {
      kind: 'sequence',
      version: VERSION_V2,
      mode: 'custom-group',
      name: name,
      targetHundredthsGram: targetHundredthsGram,
      autoPour: null,
      customGroup: {
        groupRepeatCount: groupRepeatCount,
        steps: steps,
      },
    };
  }

  function validateAdvancedExitCondition(exitType, exitValue) {
    if (exitType === 'weight') {
      if (exitValue < 50 || exitValue > 20000 || exitValue % 10 !== 0) {
        throw new Error('Weight exit out of range');
      }
    } else if (exitType === 'time') {
      if (exitValue < 1 || exitValue > 120) throw new Error('Time exit out of range');
    } else if (exitType === 'water') {
      if (exitValue < 50 || exitValue > 3000 || exitValue % 10 !== 0) {
        throw new Error('Water exit out of range');
      }
    } else if (exitType === 'pressure_over' || exitType === 'pressure_under') {
      if (exitValue < 5 || exitValue > 120) throw new Error('Pressure exit out of range');
    } else if (exitType === 'flow_over' || exitType === 'flow_under') {
      if (exitValue < 5 || exitValue > 100) throw new Error('Flow exit out of range');
    } else {
      throw new Error('Unknown exit condition');
    }
  }

  function stageWeightExitValue(stage) {
    if (stage.exitType === 'weight') return stage.exitValue;
    if (stage.secondaryExitCondition && stage.secondaryExitCondition.type === 'weight') {
      return stage.secondaryExitCondition.value;
    }
    return null;
  }

  function stagePrimaryConditionByType(stage, type) {
    if (stage.exitType === type) return stage.exitValue;
    if (stage.secondaryExitCondition && stage.secondaryExitCondition.type === type) {
      return stage.secondaryExitCondition.value;
    }
    return null;
  }

  function decodeAdvancedBody(bytes, start, end, expectedVersion) {
    if (end - start < 10) throw new Error('Advanced curve payload truncated');
    var offset = start;
    function need(n) {
      if (offset + n > end) throw new Error('Advanced curve payload truncated');
    }
    function u8() { need(1); return bytes[offset++]; }
    function u16() { need(2); var v = (bytes[offset] << 8) | bytes[offset + 1]; offset += 2; return v; }
    function i16() { var v = u16(); return v >= 0x8000 ? v - 0x10000 : v; }

    var version = u8();
    if (version !== expectedVersion) throw new Error('Invalid advanced curve version');
    var isV4 = version === VERSION_V4;
    var flags = u8();
    if ((flags & 0xfc) !== 0) throw new Error('Unknown advanced curve flag bits');
    var hasUuid = (flags & 0x01) !== 0;
    var hasCategory = (flags & 0x02) !== 0;
    if (hasUuid) { need(16); offset += 16; }

    var temperatureC = u8();
    var targetHundredthsGram = u16();
    var compensationHundredthsGram = i16();
    var category = null;
    if (hasCategory) {
      var catIdx = u8();
      if (catIdx >= V3_CATEGORIES.length) throw new Error('Invalid category index');
      category = V3_CATEGORIES[catIdx];
    }

    var stageCount = u8();
    if (stageCount < 1 || stageCount > 20) throw new Error('Advanced stage count out of range');

    var allowedExits = isV4 ? V4_EXIT_TYPES : V3_EXIT_TYPES;
    var stages = [];
    var lastWeight = 0;
    for (var i = 0; i < stageCount; i++) {
      var packed = u8();
      var actionCode = packed & 0x07;
      var exitCode = (packed >>> 3) & 0x07;
      var hasTimeout = (packed & 0x40) !== 0;
      var hasWater = (packed & 0x80) !== 0;
      if (actionCode >= V3_ACTIONS.length) throw new Error('Unknown stage action code');
      if (exitCode >= allowedExits.length) throw new Error('Unknown exit condition code');
      var action = V3_ACTIONS[actionCode];
      var exitType = allowedExits[exitCode];

      var hasSecondary = false;
      var secondaryType = null;
      if (isV4) {
        var extFlags = u8();
        if ((extFlags & 0xf0) !== 0) throw new Error('Unknown v4 stage extension flag bits');
        hasSecondary = (extFlags & 0x01) !== 0;
        var secCode = (extFlags >>> 1) & 0x07;
        if (!hasSecondary && secCode !== 0) throw new Error('Unexpected secondary exit code');
        if (hasSecondary) {
          if (secCode >= V4_EXIT_TYPES.length) throw new Error('Unknown secondary exit code');
          secondaryType = V4_EXIT_TYPES[secCode];
        }
      }

      var targetTenths = u8();
      var exitValue = u16();
      var secondaryExitCondition = null;
      if (hasSecondary) {
        var secondaryValue = u16();
        validateAdvancedExitCondition(secondaryType, secondaryValue);
        if (secondaryType === exitType) throw new Error('Duplicate exit condition type');
        secondaryExitCondition = { type: secondaryType, value: secondaryValue };
      }
      var safetyTimeoutSeconds = hasTimeout ? u8() : null;
      var safetyWaterMl = hasWater ? u16() : null;
      var stNameLen = u8();
      if (stNameLen > 120) throw new Error('Invalid stage name length');
      need(stNameLen);
      var stName = stNameLen === 0 ? '' : decodeUtf8(bytes, offset, stNameLen);
      offset += stNameLen;

      if (stName.length > 40) throw new Error('Stage name too long');
      if (action === 'pressure_constant' || action === 'pressure_follow') {
        if (targetTenths < 10 || targetTenths > 120) throw new Error('Pressure target out of range');
      } else if (action === 'flow') {
        if (targetTenths < 10 || targetTenths > 100) throw new Error('Flow target out of range');
      } else if (action === 'bloom') {
        if (targetTenths !== 0 || exitType !== 'time' || secondaryExitCondition !== null) {
          throw new Error('Invalid bloom stage');
        }
      }

      validateAdvancedExitCondition(exitType, exitValue);
      var stageObj = {
        name: stName,
        action: action,
        targetTenths: targetTenths,
        exitType: exitType,
        exitValue: exitValue,
        secondaryExitCondition: secondaryExitCondition,
        safetyTimeoutSeconds: safetyTimeoutSeconds,
        safetyWaterMl: safetyWaterMl,
      };
      var wVal = stageWeightExitValue(stageObj);
      if (wVal !== null) {
        if (wVal <= lastWeight) throw new Error('Weight exits must be strictly increasing');
        lastWeight = wVal;
      }

      if (safetyTimeoutSeconds !== null && (safetyTimeoutSeconds < 5 || safetyTimeoutSeconds > 180)) {
        throw new Error('Safety timeout out of range');
      }
      if (safetyWaterMl !== null && (safetyWaterMl < 10 || safetyWaterMl > 300)) {
        throw new Error('Safety water out of range');
      }

      stages.push(stageObj);
    }

    var nameLen = u16();
    if (nameLen < 1 || nameLen > MAX_NAME_BYTES) throw new Error('Invalid curve name length');
    need(nameLen);
    var name = decodeUtf8(bytes, offset, nameLen);
    offset += nameLen;
    if (offset !== end) throw new Error('Unexpected trailing bytes in advanced curve payload');

    if (!name.trim() || name.length > 100) throw new Error('Invalid curve name');
    if (temperatureC < 75 || temperatureC > 105) throw new Error('Temperature out of range');
    if (targetHundredthsGram > 20000) throw new Error('Weight out of range');
    if (compensationHundredthsGram < -10000 || compensationHundredthsGram > 10000 || compensationHundredthsGram % 10 !== 0) {
      throw new Error('Compensation out of range');
    }

    var lastStage = stages[stages.length - 1];
    var finalWeightVal = lastStage ? stageWeightExitValue(lastStage) : null;
    var finalTargetWeightHundredthsGram = finalWeightVal !== null ? finalWeightVal : 0;
    if (finalTargetWeightHundredthsGram > 0 && compensationHundredthsGram >= finalTargetWeightHundredthsGram) {
      throw new Error('Compensation must be less than final weight');
    }

    var requiresScale = stages.some(function (st) { return stageWeightExitValue(st) !== null; });
    var totalSafetyWater = 0;
    for (var idx = 0; idx < stages.length; idx++) {
      totalSafetyWater += effectiveAdvancedSafetyWaterMl(stages, idx);
    }
    var totalSafetyWaterBudgetMl = Math.max(30, Math.min(500, totalSafetyWater));

    return {
      kind: 'advanced_curve',
      version: version,
      schema: 4,
      name: name,
      category: category,
      temperatureC: temperatureC,
      targetHundredthsGram: targetHundredthsGram,
      compensationHundredthsGram: compensationHundredthsGram,
      requiresScale: requiresScale,
      finalTargetWeightHundredthsGram: finalTargetWeightHundredthsGram,
      totalSafetyWaterBudgetMl: totalSafetyWaterBudgetMl,
      stages: stages,
    };
  }

  function decodeV3Body(bytes, start, end) {
    return decodeAdvancedBody(bytes, start, end, VERSION_V3);
  }

  function decodeV4Body(bytes, start, end) {
    return decodeAdvancedBody(bytes, start, end, VERSION_V4);
  }

  function previousAdvancedWeightExit(stages, index) {
    for (var i = index - 1; i >= 0; i--) {
      var w = stageWeightExitValue(stages[i]);
      if (w !== null) return w;
    }
    return 0;
  }

  function effectiveAdvancedSafetyTimeoutSec(stages, index) {
    var st = stages[index];
    if (st.safetyTimeoutSeconds !== null) return st.safetyTimeoutSeconds;
    var timeVal = stagePrimaryConditionByType(st, 'time');
    if (timeVal !== null) return Math.max(10, Math.min(180, timeVal + 8));
    var waterVal = stagePrimaryConditionByType(st, 'water');
    if (waterVal !== null) {
      var ml = Math.floor(waterVal / 10);
      var estFlow = st.action === 'flow' ? Math.max(1, st.targetTenths / 10) : 2.0;
      return Math.max(15, Math.min(90, Math.round((ml / estFlow) * 1.8 + 10)));
    }
    var weightVal = stageWeightExitValue(st);
    if (weightVal !== null) {
      if (weightVal <= 200) return 18;
      var prev = previousAdvancedWeightExit(stages, index);
      var deltaG = Math.max(100, weightVal - prev) / 100;
      return Math.max(18, Math.min(60, Math.round(deltaG * 1.3 + 12)));
    }
    return index === stages.length - 1 ? 45 : 25;
  }

  function effectiveAdvancedSafetyWaterMl(stages, index) {
    var st = stages[index];
    if (st.safetyWaterMl !== null) return st.safetyWaterMl;
    if (st.action === 'bloom') return 15;
    var waterVal = stagePrimaryConditionByType(st, 'water');
    if (waterVal !== null) {
      return Math.max(20, Math.min(300, Math.floor(waterVal / 10) + 15));
    }
    var timeVal = stagePrimaryConditionByType(st, 'time');
    if (timeVal !== null) {
      var estFlow = st.action === 'flow' ? st.targetTenths / 10 : 2.5;
      return Math.max(20, Math.min(140, Math.round(timeVal * estFlow + 15)));
    }
    var weightVal = stageWeightExitValue(st);
    if (weightVal !== null) {
      if (weightVal <= 200) return 30;
      var prev = previousAdvancedWeightExit(stages, index);
      var deltaG = Math.max(100, weightVal - prev) / 100;
      var wetBonus = (index === 0 || prev === 0) ? 28 : 15;
      return Math.max(30, Math.min(150, Math.round(deltaG * 1.8 + wetBonus)));
    }
    var estSec = effectiveAdvancedSafetyTimeoutSec(stages, index);
    var estFlow2 = st.action === 'flow' ? st.targetTenths / 10 : 2.2;
    return Math.max(30, Math.min(120, Math.round(estSec * estFlow2 + 15)));
  }

  function decodePayload(payload) {
    var bytes = decodeBase64Url(payload.trim());
    // Permanent framing invariant: byte[0] is protocol version and trailing 2 bytes are CRC-16/CCITT-FALSE.
    if (bytes.length < 4) throw new Error('Payload too short');
    var limit = bytes.length - 2;
    var expectedCrc = ((bytes[limit] << 8) | bytes[limit + 1]) & 0xffff;
    if (expectedCrc !== crc16(bytes, limit)) throw new Error('Checksum mismatch');

    var version = bytes[0];
    if (version > MAX_SUPPORTED_VERSION) {
      var versionErr = new Error('Unsupported version: v' + version);
      versionErr.code = 'UNSUPPORTED_VERSION';
      versionErr.foundVersion = version;
      versionErr.maxSupportedVersion = MAX_SUPPORTED_VERSION;
      throw versionErr;
    }
    if (version === VERSION_V1) return decodeV1Body(bytes, 0, limit);
    if (version === VERSION_V2) return decodeV2Body(bytes, 0, limit);
    if (version === VERSION_V3) return decodeV3Body(bytes, 0, limit);
    if (version === VERSION_V4) return decodeV4Body(bytes, 0, limit);
    throw new Error('Invalid version');
  }

  function extractPayload() {
    var hash = (window.location.hash || '').replace(/^#/, '').trim();
    if (hash) return hash.replace(/^(c|d)=/, '');
    var params = new URLSearchParams(window.location.search || '');
    return (params.get('d') || params.get('c') || '').trim();
  }

  function isFlowStage(doc, index) {
    return Boolean(doc.configuration && doc.configuration.variableFlowLogic &&
      (index > 0 || doc.configuration.firstSegmentFlowMode));
  }

  function stageUnit(doc, index) {
    if (doc.controlMode === 'flow-raw') return 'raw';
    return isFlowStage(doc, index) ? 'flow' : 'pressure';
  }

  function stageAccent(unit, flowIndex) {
    if (unit === 'pressure') return COLOR_PRESSURE;
    return FLOW_STAGE_SHADES[Math.min(flowIndex, FLOW_STAGE_SHADES.length - 1)] || COLOR_FLOW;
  }

  function autoPourWaterMl(c, index) {
    return index === 0 ? (c.firstPourMl !== null ? c.firstPourMl : c.waterPerPourMl) : c.waterPerPourMl;
  }

  function autoPourDurationSec(c, index) {
    return Math.max(1, Math.round((autoPourWaterMl(c, index) * 10) / c.flowTenthsMlPerSecond));
  }

  function autoPourCycleSec(c, index) {
    return index === 0 ? (c.firstCycleSeconds !== null ? c.firstCycleSeconds : c.cycleEverySeconds) : c.cycleEverySeconds;
  }

  function autoPourTempC(c, index) {
    if (c.laterTemperatureC === null) return c.startTemperatureC;
    return index + 1 >= c.changeAtPour ? c.laterTemperatureC : c.startTemperatureC;
  }

  function stepWaterMl(curve) {
    if (curve.totalWaterLimitMl !== null) return curve.totalWaterLimitMl;
    var assigned = curve.stages.reduce(function (sum, s) { return sum + s.waterTenthsMl; }, 0);
    return Math.max(1, Math.floor(assigned / 10));
  }

  function estimateCurveDurationSeconds(curve) {
    var total = curve.configuration ? curve.configuration.preinfusionSeconds : 0;
    for (var i = 0; i < curve.stages.length; i++) {
      var st = curve.stages[i];
      var u = stageUnit(curve, i);
      if (u === 'flow') {
        total += st.waterTenthsMl / Math.max(10, st.target);
      } else {
        total += st.waterTenthsMl / 25;
      }
    }
    return Math.max(2, Math.round(total));
  }

  function expandGroupSteps(g) {
    var expanded = [];
    for (var r = 0; r < g.groupRepeatCount; r++) {
      for (var i = 0; i < g.steps.length; i++) {
        var step = g.steps[i];
        for (var k = 0; k < step.repeatCount; k++) {
          expanded.push(step);
        }
      }
    }
    return expanded;
  }

  function sequenceTimelineSegments(doc) {
    var segments = [];
    var cursor = 0;
    if (doc.mode === 'auto-pour') {
      var c = doc.autoPour;
      for (var i = 0; i < c.pours; i++) {
        var tempC = autoPourTempC(c, i);
        var pourSec = Math.max(1, (autoPourWaterMl(c, i) * 10) / c.flowTenthsMlPerSecond);
        segments.push({
          startSeconds: cursor,
          endSeconds: cursor + pourSec,
          unit: 'flow',
          targetTenths: c.flowTenthsMlPerSecond,
          temperatureC: tempC,
          runIndex: i,
          isRest: false,
        });
        cursor += pourSec;
        if (i < c.pours - 1) {
          var period = Math.max(pourSec + MIN_SETTLE_SECONDS, autoPourCycleSec(c, i));
          var restSec = Math.max(MIN_SETTLE_SECONDS, period - pourSec);
          segments.push({
            startSeconds: cursor,
            endSeconds: cursor + restSec,
            unit: 'flow',
            targetTenths: 0,
            temperatureC: tempC,
            runIndex: i,
            isRest: true,
          });
          cursor += restSec;
        }
      }
      return segments;
    }

    var expanded = expandGroupSteps(doc.customGroup);
    for (var runIndex = 0; runIndex < expanded.length; runIndex++) {
      var step = expanded[runIndex];
      var curve = step.curve;
      for (var stageIndex = 0; stageIndex < curve.stages.length; stageIndex++) {
        var st = curve.stages[stageIndex];
        var unit = stageUnit(curve, stageIndex);
        var stageSec = unit === 'flow'
          ? Math.max(1, st.waterTenthsMl / Math.max(10, st.target))
          : Math.max(2, st.waterTenthsMl / 25);
        segments.push({
          startSeconds: cursor,
          endSeconds: cursor + stageSec,
          unit: unit,
          targetTenths: st.target,
          temperatureC: curve.temperatureC,
          runIndex: runIndex,
          isRest: false,
        });
        cursor += stageSec;
      }
      if (runIndex < expanded.length - 1) {
        var lastUnit = curve.stages.length > 0 ? stageUnit(curve, curve.stages.length - 1) : 'flow';
        var rest = step.restAfterSeconds;
        segments.push({
          startSeconds: cursor,
          endSeconds: cursor + rest,
          unit: lastUnit,
          targetTenths: 0,
          temperatureC: curve.temperatureC,
          runIndex: runIndex,
          isRest: true,
        });
        cursor += rest;
      }
    }
    return segments;
  }

  function summarizeSequence(doc) {
    var segments = sequenceTimelineSegments(doc);
    if (doc.mode === 'auto-pour') {
      var c = doc.autoPour;
      var totalWater = 0;
      var estSeconds = 0;
      var minT = 999;
      var maxT = 0;
      for (var i = 0; i < c.pours; i++) {
        totalWater += autoPourWaterMl(c, i);
        var t = autoPourTempC(c, i);
        if (t < minT) minT = t;
        if (t > maxT) maxT = t;
        var pourSec = autoPourDurationSec(c, i);
        if (i < c.pours - 1) {
          estSeconds += Math.max(pourSec + MIN_SETTLE_SECONDS, autoPourCycleSec(c, i));
        } else {
          estSeconds += pourSec;
        }
      }
      return {
        totalRunsCount: c.pours,
        totalPlannedWaterMl: totalWater,
        initialTemperatureC: autoPourTempC(c, 0),
        finalTemperatureC: autoPourTempC(c, c.pours - 1),
        minTemperatureC: minT,
        maxTemperatureC: maxT,
        estimatedTotalSeconds: Math.max(1, estSeconds),
        maxPressureTenthsBar: 0,
        hasHighPressureChannelingRisk: false,
        segments: segments,
      };
    }

    var expanded = expandGroupSteps(doc.customGroup);
    var groupWater = 0;
    var groupSec = 0;
    var gMinT = 999;
    var gMaxT = 0;
    var maxPressure = 0;
    for (var j = 0; j < expanded.length; j++) {
      var step = expanded[j];
      var curve = step.curve;
      groupWater += stepWaterMl(curve);
      if (curve.temperatureC < gMinT) gMinT = curve.temperatureC;
      if (curve.temperatureC > gMaxT) gMaxT = curve.temperatureC;
      var est = estimateCurveDurationSeconds(curve);
      groupSec += est + (j < expanded.length - 1 ? step.restAfterSeconds : 0);
      for (var s = 0; s < curve.stages.length; s++) {
        if (stageUnit(curve, s) === 'pressure' && curve.stages[s].target > maxPressure) {
          maxPressure = curve.stages[s].target;
        }
      }
    }
    return {
      totalRunsCount: expanded.length,
      totalPlannedWaterMl: groupWater,
      initialTemperatureC: expanded[0].curve.temperatureC,
      finalTemperatureC: expanded[expanded.length - 1].curve.temperatureC,
      minTemperatureC: gMinT,
      maxTemperatureC: gMaxT,
      estimatedTotalSeconds: Math.max(1, groupSec),
      maxPressureTenthsBar: maxPressure,
      hasHighPressureChannelingRisk: maxPressure > HIGH_PRESSURE_WARNING_TENTHS_BAR,
      segments: segments,
    };
  }

  function el(tag, className, text) {
    var node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = text;
    return node;
  }

  function svgEl(tag, attrs) {
    var node = document.createElementNS(SVG_NS, tag);
    Object.keys(attrs).forEach(function (k) { node.setAttribute(k, String(attrs[k])); });
    return node;
  }

  function setupHero(payload) {
    var isWeChat = /MicroMessenger/i.test(navigator.userAgent || '');
    var hero = document.getElementById('import-hero');
    var heroEyebrow = document.getElementById('hero-eyebrow');
    var heroTitle = document.getElementById('hero-title');
    var wxArrow = document.getElementById('wx-arrow');
    var wxSteps = document.getElementById('wx-steps');
    var openBtn = document.getElementById('open-app-btn');
    var backupPrefix = document.getElementById('backup-prefix');
    var copyBtn = document.getElementById('copy-link-btn');

    hero.hidden = false;
    var shareUrl = window.location.href;

    if (isWeChat) {
      heroEyebrow.textContent = '微信内无法直接拉起应用';
      heroTitle.textContent = '点右上角「···」→ 浏览器打开，即可一键导入曲线';
      wxArrow.hidden = false;
      wxSteps.hidden = false;
      openBtn.hidden = true;
      backupPrefix.textContent = '不方便切换浏览器？';
    } else {
      heroEyebrow.textContent = '已安装 OpenHOYI？';
      heroTitle.textContent = '点击下方直接拉起 OpenHOYI 导入预览';
      wxArrow.hidden = true;
      wxSteps.hidden = true;
      openBtn.hidden = false;
      openBtn.href = 'openhoyi://curve#' + payload;
      backupPrefix.textContent = '无法自动拉起应用？';
    }

    copyBtn.addEventListener('click', function () {
      var done = function () {
        var original = copyBtn.textContent;
        copyBtn.textContent = '已复制 ✓';
        setTimeout(function () { copyBtn.textContent = original; }, 1600);
      };
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(shareUrl).then(done, function () { fallbackCopy(shareUrl, done); });
      } else {
        fallbackCopy(shareUrl, done);
      }
    });
  }

  function renderKpis(kpis) {
    var kpiHost = document.getElementById('curve-kpis');
    kpiHost.textContent = '';
    kpis.forEach(function (item) {
      var box = el('div', 'kpi-item');
      box.appendChild(el('dt', null, item.label));
      var dd = el('dd', null, item.val);
      if (item.unit) dd.appendChild(el('span', 'kpi-unit', item.unit));
      box.appendChild(dd);
      kpiHost.appendChild(box);
    });
  }

  function renderChart(doc, host, legendEl) {
    var units = doc.stages.map(function (_, i) { return stageUnit(doc, i); });
    var hasPressure = units.indexOf('pressure') !== -1;
    var hasFlow = units.indexOf('flow') !== -1;
    if (!hasPressure && !hasFlow) return false;

    legendEl.textContent = '';
    if (hasPressure) {
      var lp = el('span', 'legend-item');
      var sp = el('span', 'legend-swatch');
      sp.style.background = COLOR_PRESSURE;
      lp.appendChild(sp);
      lp.appendChild(document.createTextNode('压力'));
      legendEl.appendChild(lp);
    }
    if (hasFlow) {
      var lf = el('span', 'legend-item');
      var sf = el('span', 'legend-swatch');
      sf.style.background = COLOR_FLOW;
      lf.appendChild(sf);
      lf.appendChild(document.createTextNode('流速'));
      legendEl.appendChild(lf);
    }

    var svg = svgEl('svg', { viewBox: '0 0 320 96', width: '100%', height: '96', role: 'img', 'aria-label': '阶段目标预览图' });
    var defs = svgEl('defs', {});
    var gBlue = svgEl('linearGradient', { id: 'curveGradBlue', x1: '0', y1: '0', x2: '0', y2: '1' });
    gBlue.appendChild(svgEl('stop', { offset: '0%', 'stop-color': COLOR_PRESSURE, 'stop-opacity': '0.18' }));
    gBlue.appendChild(svgEl('stop', { offset: '100%', 'stop-color': COLOR_PRESSURE, 'stop-opacity': '0.01' }));
    defs.appendChild(gBlue);

    var gInk = svgEl('linearGradient', { id: 'curveGradInk', x1: '0', y1: '0', x2: '0', y2: '1' });
    gInk.appendChild(svgEl('stop', { offset: '0%', 'stop-color': COLOR_FLOW, 'stop-opacity': '0.15' }));
    gInk.appendChild(svgEl('stop', { offset: '100%', 'stop-color': COLOR_FLOW, 'stop-opacity': '0.01' }));
    defs.appendChild(gInk);
    svg.appendChild(defs);

    var left = 10, right = 310, top = 22, bottom = 78;
    var step = (right - left) / doc.stages.length;

    [26, 52].forEach(function (gy) {
      svg.appendChild(svgEl('line', { x1: left, y1: gy, x2: right, y2: gy, stroke: '#F0F1F4', 'stroke-width': 1 }));
    });
    svg.appendChild(svgEl('line', { x1: left, y1: bottom, x2: right, y2: bottom, stroke: '#E2E5EA', 'stroke-width': 1 }));

    var pMax = 12, fMax = 6;
    doc.stages.forEach(function (s, i) {
      var val = s.target / 10;
      if (units[i] === 'pressure' && val > pMax) pMax = val;
      if (units[i] === 'flow' && val > fMax) fMax = val;
    });

    function stageY(s, i) {
      var lim = units[i] === 'pressure' ? pMax : fMax;
      var ratio = Math.max(0, Math.min(1, (s.target / 10) / lim));
      return bottom - (bottom - top) * (0.1 + ratio * 0.84);
    }

    var gap = 6;
    var flowOrdinal = 0;
    doc.stages.forEach(function (s, i) {
      var rawX1 = left + step * i;
      var rawX2 = rawX1 + step;
      var x1 = i > 0 && units[i - 1] !== units[i] ? rawX1 + gap : rawX1;
      var x2 = i < doc.stages.length - 1 && units[i + 1] !== units[i] ? rawX2 - gap : rawX2;
      var y = stageY(s, i);
      var isPressure = units[i] === 'pressure';
      var color = isPressure ? COLOR_PRESSURE : COLOR_FLOW;
      var dotColor = stageAccent(units[i], flowOrdinal);
      if (!isPressure) flowOrdinal++;

      svg.appendChild(svgEl('rect', {
        x: x1,
        y: y,
        width: x2 - x1,
        height: bottom - y,
        fill: isPressure ? 'url(#curveGradBlue)' : 'url(#curveGradInk)',
      }));
      svg.appendChild(svgEl('line', { x1: x1, y1: y, x2: x2, y2: y, stroke: color, 'stroke-width': 2.7, 'stroke-linecap': 'round' }));
      if (i > 0 && units[i - 1] === units[i]) {
        svg.appendChild(svgEl('line', { x1: rawX1, y1: stageY(doc.stages[i - 1], i - 1), x2: rawX1, y2: y, stroke: color, 'stroke-width': 2.7, 'stroke-linecap': 'round' }));
      }
      var cx = (x1 + x2) / 2;
      svg.appendChild(svgEl('circle', { cx: cx, cy: y, r: 3.5, fill: dotColor, stroke: '#FFFFFF', 'stroke-width': 1.5 }));
      var label = svgEl('text', { x: cx, y: Math.max(12, y - 8), 'text-anchor': 'middle', 'font-size': 9.5, 'font-weight': 700, fill: color });
      label.textContent = formatFixed(s.target, 1) + (isPressure ? ' bar' : ' ml/s');
      svg.appendChild(label);

      var xLabel = svgEl('text', { x: cx, y: 92, 'text-anchor': 'middle', 'font-size': 8.5, fill: '#8E949E' });
      xLabel.textContent = '0' + (i + 1);
      svg.appendChild(xLabel);
    });

    host.textContent = '';
    host.appendChild(svg);
    return true;
  }

  function renderSequenceChart(summary, host, legendEl) {
    var segments = summary.segments;
    if (!segments || segments.length === 0) return false;

    var hasPressure = false;
    var hasFlow = false;
    var hasRest = false;
    var maxP = 0;
    var maxF = 0;
    segments.forEach(function (seg) {
      if (seg.isRest) {
        hasRest = true;
      } else if (seg.unit === 'pressure') {
        hasPressure = true;
        if (seg.targetTenths > maxP) maxP = seg.targetTenths;
      } else if (seg.unit === 'flow') {
        hasFlow = true;
        if (seg.targetTenths > maxF) maxF = seg.targetTenths;
      }
    });
    if (!hasPressure && !hasFlow) return false;

    legendEl.textContent = '';
    if (hasPressure) {
      var lp = el('span', 'legend-item');
      var sp = el('span', 'legend-swatch');
      sp.style.background = COLOR_PRESSURE;
      lp.appendChild(sp);
      lp.appendChild(document.createTextNode('压力'));
      legendEl.appendChild(lp);
    }
    if (hasFlow) {
      var lf = el('span', 'legend-item');
      var sf = el('span', 'legend-swatch');
      sf.style.background = COLOR_FLOW;
      lf.appendChild(sf);
      lf.appendChild(document.createTextNode('流速'));
      legendEl.appendChild(lf);
    }
    if (hasRest) {
      var lr = el('span', 'legend-item');
      lr.appendChild(el('span', 'legend-swatch-dash'));
      lr.appendChild(document.createTextNode('停顿'));
      legendEl.appendChild(lr);
    }

    var svg = svgEl('svg', { viewBox: '0 0 320 104', width: '100%', height: '104', role: 'img', 'aria-label': '注水节奏与分段波形图' });
    var defs = svgEl('defs', {});
    var gBlue = svgEl('linearGradient', { id: 'seqGradBlue', x1: '0', y1: '0', x2: '0', y2: '1' });
    gBlue.appendChild(svgEl('stop', { offset: '0%', 'stop-color': COLOR_PRESSURE, 'stop-opacity': '0.2' }));
    gBlue.appendChild(svgEl('stop', { offset: '100%', 'stop-color': COLOR_PRESSURE, 'stop-opacity': '0.02' }));
    defs.appendChild(gBlue);

    var gInk = svgEl('linearGradient', { id: 'seqGradInk', x1: '0', y1: '0', x2: '0', y2: '1' });
    gInk.appendChild(svgEl('stop', { offset: '0%', 'stop-color': COLOR_FLOW, 'stop-opacity': '0.16' }));
    gInk.appendChild(svgEl('stop', { offset: '100%', 'stop-color': COLOR_FLOW, 'stop-opacity': '0.02' }));
    defs.appendChild(gInk);
    svg.appendChild(defs);

    var left = 10, right = 310, top = 22, bottom = 82;
    var totalSeconds = Math.max(1, segments[segments.length - 1].endSeconds);
    var pMax = Math.max(3, (maxP / 10) * 1.18);
    var fMax = Math.max(5, (maxF / 10) * 1.18);

    function xOf(sec) {
      return left + (right - left) * Math.max(0, Math.min(1, sec / totalSeconds));
    }
    function yOf(seg) {
      var lim = seg.unit === 'pressure' ? pMax : fMax;
      var ratio = Math.max(0, Math.min(1, (seg.targetTenths / 10) / lim));
      return bottom - (bottom - top) * (0.08 + ratio * 0.86);
    }

    [34, 58].forEach(function (gy) {
      svg.appendChild(svgEl('line', { x1: left, y1: gy, x2: right, y2: gy, stroke: '#F0F1F4', 'stroke-width': 1 }));
    });
    svg.appendChild(svgEl('line', { x1: left, y1: bottom, x2: right, y2: bottom, stroke: '#E2E5EA', 'stroke-width': 1 }));

    // Peak target annotation at top-left
    var peakParts = [];
    if (hasFlow && maxF > 0) peakParts.push(formatFixed(maxF, 1) + ' ml/s');
    if (hasPressure && maxP > 0) peakParts.push(formatFixed(maxP, 1) + ' bar');
    if (peakParts.length > 0) {
      var peakText = svgEl('text', {
        x: left,
        y: 12,
        'text-anchor': 'start',
        'font-size': 9,
        'font-weight': 700,
        fill: hasFlow ? COLOR_FLOW : COLOR_PRESSURE,
      });
      peakText.textContent = '峰值 ' + peakParts.join(' · ');
      svg.appendChild(peakText);
    }

    // Subtle monochrome vertical marker where boiler temperature steps
    var prevTemp = segments[0].temperatureC;
    segments.forEach(function (seg) {
      if (!seg.isRest && seg.temperatureC !== prevTemp) {
        var mx = xOf(seg.startSeconds);
        svg.appendChild(svgEl('line', {
          x1: mx,
          y1: top - 2,
          x2: mx,
          y2: bottom,
          stroke: '#9CA3AF',
          'stroke-width': 1,
          'stroke-dasharray': '3 3',
        }));
        var alignRight = mx > (left + right) * 0.78;
        var tLabel = svgEl('text', {
          x: alignRight ? mx - 3 : mx + 3,
          y: 12,
          'text-anchor': alignRight ? 'end' : 'start',
          'font-size': 8.5,
          'font-weight': 700,
          fill: '#525862',
        });
        tLabel.textContent = seg.temperatureC + '°C';
        svg.appendChild(tLabel);
        prevTemp = seg.temperatureC;
      }
    });

    // Draw rest baseline dashes and filled pulses with continuous square-wave strokes per contiguous run
    var i = 0;
    while (i < segments.length) {
      var seg = segments[i];
      if (seg.isRest) {
        var rx1 = xOf(seg.startSeconds);
        var rx2 = xOf(seg.endSeconds);
        svg.appendChild(svgEl('line', {
          x1: rx1,
          y1: bottom - 0.5,
          x2: rx2,
          y2: bottom - 0.5,
          stroke: '#9CA3AF',
          'stroke-width': 1.8,
          'stroke-dasharray': '3 3',
          'stroke-linecap': 'round',
        }));
        i++;
        continue;
      }

      var groupRun = seg.runIndex;
      var groupUnit = seg.unit;
      var isPressure = groupUnit === 'pressure';
      var strokeColor = isPressure ? COLOR_PRESSURE : COLOR_FLOW;
      var fillUrl = isPressure ? 'url(#seqGradBlue)' : 'url(#seqGradInk)';
      var pathParts = [];
      var firstX = xOf(seg.startSeconds);
      pathParts.push('M ' + firstX.toFixed(2) + ' ' + bottom.toFixed(2));

      var lastX = firstX;
      while (i < segments.length && !segments[i].isRest && segments[i].runIndex === groupRun && segments[i].unit === groupUnit) {
        var cur = segments[i];
        var sx1 = xOf(cur.startSeconds);
        var sx2 = xOf(cur.endSeconds);
        var sy = yOf(cur);
        svg.appendChild(svgEl('rect', {
          x: sx1,
          y: sy,
          width: Math.max(1.2, sx2 - sx1),
          height: Math.max(0, bottom - sy),
          fill: fillUrl,
        }));
        pathParts.push('L ' + sx1.toFixed(2) + ' ' + sy.toFixed(2));
        pathParts.push('L ' + sx2.toFixed(2) + ' ' + sy.toFixed(2));
        lastX = sx2;
        i++;
      }
      pathParts.push('L ' + lastX.toFixed(2) + ' ' + bottom.toFixed(2));
      svg.appendChild(svgEl('path', {
        d: pathParts.join(' '),
        fill: 'none',
        stroke: strokeColor,
        'stroke-width': 2.1,
        'stroke-linejoin': 'round',
        'stroke-linecap': 'round',
      }));
    }

    // Time ticks: 0s, midpoint, total
    var ticks = [
      { x: left, anchor: 'start', text: '0s' },
      { x: (left + right) / 2, anchor: 'middle', text: Math.round(totalSeconds / 2) + 's' },
      { x: right, anchor: 'end', text: Math.round(totalSeconds) + 's' },
    ];
    ticks.forEach(function (tick) {
      var lbl = svgEl('text', {
        x: tick.x,
        y: 97,
        'text-anchor': tick.anchor,
        'font-size': 8.5,
        fill: '#8E949E',
      });
      lbl.textContent = tick.text;
      svg.appendChild(lbl);
    });

    host.textContent = '';
    host.appendChild(svg);
    return true;
  }

  function renderRecipe(doc, payload) {
    document.title = doc.name + ' · OpenHOYI 萃取配方';
    setupHero(payload);

    document.getElementById('curve-name').textContent = doc.name;
    var hasP = doc.stages.some(function (_, i) { return stageUnit(doc, i) === 'pressure'; });
    var hasF = doc.stages.some(function (_, i) { return stageUnit(doc, i) === 'flow'; });
    var modeText = doc.controlMode === 'flow-raw' ? '原始流量' : (hasP && hasF ? '混合' : (hasF ? '流量' : '压力'));
    document.getElementById('curve-mode').textContent = modeText;

    var metaParts = [doc.stages.length + ' 段配方'];
    if (doc.configuration) {
      if (doc.configuration.preinfusionSeconds > 0) metaParts.push('预浸 ' + doc.configuration.preinfusionSeconds + 's');
      if (doc.controlMode === 'flow') {
        metaParts.push(doc.configuration.firstSegmentFlowMode ? '首段变流' : '首段定压');
      }
    }
    document.getElementById('curve-meta').textContent = metaParts.join(' · ');

    var assignedTenths = doc.stages.reduce(function (sum, s) { return sum + s.waterTenthsMl; }, 0);
    renderKpis([
      { label: '萃取水温', val: String(doc.temperatureC), unit: '°C' },
      { label: '目标液重', val: doc.targetHundredthsGram === 0 ? '不限' : formatFixed(doc.targetHundredthsGram, 2), unit: doc.targetHundredthsGram === 0 ? '' : 'g' },
      { label: '总水量上限', val: doc.totalWaterLimitMl !== null ? String(doc.totalWaterLimitMl) : formatFixed(assignedTenths, 1), unit: doc.totalWaterLimitMl !== null ? 'ml' : 'ml (自动)' },
    ]);

    var chartTitle = document.getElementById('chart-title');
    if (chartTitle) chartTitle.textContent = 'EXTRACTION PROFILE · 阶段目标';
    var chartWrap = document.getElementById('chart-wrap');
    if (renderChart(doc, document.getElementById('chart-host'), document.getElementById('chart-legend'))) {
      chartWrap.hidden = false;
    }

    var stagesHost = document.getElementById('stages-grid');
    stagesHost.textContent = '';
    stagesHost.classList.toggle('single-col', doc.stages.length === 1);
    var flowOrdinal = 0;
    doc.stages.forEach(function (s, idx) {
      var u = stageUnit(doc, idx);
      var chip = el('div', 'stage-chip');
      var bar = el('span', 'stage-bar');
      bar.style.background = stageAccent(u, flowOrdinal);
      if (u !== 'pressure') flowOrdinal++;
      chip.appendChild(bar);

      var info = el('div');
      var targetText = u === 'raw' ? String(s.target) : formatFixed(s.target, 1) + (u === 'pressure' ? ' bar' : ' ml/s');
      info.appendChild(el('div', 'stage-main', '阶段 ' + (idx + 1) + ' · ' + targetText));
      var waterText = formatFixed(s.waterTenthsMl, 1) + ' ml';
      if (idx === 0 && doc.configuration && doc.configuration.firstDurationSeconds > 0) {
        waterText += ' · 首段 ' + doc.configuration.firstDurationSeconds + 's';
      }
      info.appendChild(el('div', 'stage-sub', waterText));
      chip.appendChild(info);
      stagesHost.appendChild(chip);
    });

    if (doc.configuration && doc.configuration.compensationHundredthsGram !== 0) {
      var note = document.getElementById('config-note');
      note.textContent = '重量补偿：' + formatFixed(doc.configuration.compensationHundredthsGram, 2) + ' g';
      note.hidden = false;
    }

    document.getElementById('recipe-card').hidden = false;
  }

  function groupAutoPours(c) {
    var groups = [];
    for (var i = 0; i < c.pours; i++) {
      var waterMl = autoPourWaterMl(c, i);
      var tempC = autoPourTempC(c, i);
      var pourSec = autoPourDurationSec(c, i);
      var cycleSec = Math.max(pourSec + MIN_SETTLE_SECONDS, autoPourCycleSec(c, i));
      var prev = groups.length > 0 ? groups[groups.length - 1] : null;
      var customFirstCycle = i === 1 && c.firstCycleSeconds !== null && c.firstCycleSeconds !== c.cycleEverySeconds;
      var canMerge = prev &&
        prev.waterMl === waterMl &&
        prev.tempC === tempC &&
        !customFirstCycle &&
        (i === c.pours - 1 || prev.cycleSec === cycleSec);
      if (canMerge) {
        prev.endIdx = i;
      } else {
        groups.push({
          startIdx: i,
          endIdx: i,
          waterMl: waterMl,
          tempC: tempC,
          cycleSec: cycleSec,
        });
      }
    }
    return groups;
  }

  function renderSequence(doc, payload) {
    document.title = doc.name + ' · OpenHOYI 萃取配方';
    setupHero(payload);

    var summary = summarizeSequence(doc);
    document.getElementById('curve-name').textContent = doc.name;
    document.getElementById('curve-mode').textContent = doc.mode === 'auto-pour' ? '自动手冲' : '多曲线编排';

    if (doc.mode === 'auto-pour') {
      var c = doc.autoPour;
      document.getElementById('curve-meta').textContent =
        c.pours + ' 段注水 · 粉量 ' + formatFixed(c.doseTenthsGram, 1) + 'g · 流速 ' + formatFixed(c.flowTenthsMlPerSecond, 1) + ' ml/s';
    } else {
      document.getElementById('curve-meta').textContent =
        doc.customGroup.steps.length + ' 个步骤 · 共 ' + summary.totalRunsCount + ' 轮执行';
    }

    var tempDisplay = summary.initialTemperatureC !== summary.finalTemperatureC
      ? summary.initialTemperatureC + '→' + summary.finalTemperatureC
      : (summary.minTemperatureC !== summary.maxTemperatureC
        ? summary.minTemperatureC + '–' + summary.maxTemperatureC
        : String(summary.initialTemperatureC));

    var thirdKpi = doc.targetHundredthsGram > 0
      ? { label: '目标液重', val: formatFixed(doc.targetHundredthsGram, 2), unit: 'g' }
      : { label: '预计时长', val: formatDuration(summary.estimatedTotalSeconds), unit: '' };

    renderKpis([
      { label: '萃取水温', val: tempDisplay, unit: '°C' },
      { label: '计划总水量', val: String(summary.totalPlannedWaterMl), unit: 'ml' },
      thirdKpi,
    ]);

    var chartTitle = document.getElementById('chart-title');
    if (chartTitle) chartTitle.textContent = 'TIMELINE PROFILE · 注水节奏';
    var chartWrap = document.getElementById('chart-wrap');
    if (renderSequenceChart(summary, document.getElementById('chart-host'), document.getElementById('chart-legend'))) {
      chartWrap.hidden = false;
    }

    var stagesHost = document.getElementById('stages-grid');
    stagesHost.textContent = '';

    if (doc.mode === 'auto-pour') {
      var ap = doc.autoPour;
      var groups = groupAutoPours(ap);
      stagesHost.classList.toggle('single-col', groups.length === 1);
      groups.forEach(function (grp, gIdx) {
        var count = grp.endIdx - grp.startIdx + 1;
        var isBloom = grp.startIdx === 0 && count === 1 &&
          ((ap.firstPourMl !== null && ap.firstPourMl !== ap.waterPerPourMl) ||
            (ap.firstCycleSeconds !== null && ap.firstCycleSeconds !== ap.cycleEverySeconds));
        var chip = el('div', 'stage-chip');
        var bar = el('span', 'stage-bar');
        bar.style.background = stageAccent('flow', gIdx);
        chip.appendChild(bar);

        var info = el('div');
        var mainText = count === 1
          ? '第 ' + (grp.startIdx + 1) + ' 段' + (isBloom ? ' · 闷蒸' : '')
          : '第 ' + (grp.startIdx + 1) + '–' + (grp.endIdx + 1) + ' 段 ×' + count;
        info.appendChild(el('div', 'stage-main', mainText));

        var subParts = [grp.waterMl + ' ml', grp.tempC + '°C'];
        if (grp.endIdx < ap.pours - 1 || count > 1) {
          subParts.push('每 ' + grp.cycleSec + 's');
        }
        info.appendChild(el('div', 'stage-sub', subParts.join(' · ')));
        chip.appendChild(info);
        stagesHost.appendChild(chip);
      });
    } else {
      var steps = doc.customGroup.steps;
      stagesHost.classList.toggle('single-col', steps.length === 1);
      var flowOrdinal = 0;
      steps.forEach(function (step, idx) {
        var hasPressure = step.curve.stages.some(function (_, sIdx) { return stageUnit(step.curve, sIdx) === 'pressure'; });
        var chip = el('div', 'stage-chip');
        var bar = el('span', 'stage-bar');
        bar.style.background = hasPressure ? COLOR_PRESSURE : stageAccent('flow', flowOrdinal++);
        chip.appendChild(bar);

        var info = el('div');
        var mainText = '步骤 ' + (idx + 1) + ' · ' + step.stepName + (step.repeatCount > 1 ? ' ×' + step.repeatCount : '');
        info.appendChild(el('div', 'stage-main', mainText));

        var subParts = [step.curve.temperatureC + '°C', stepWaterMl(step.curve) + ' ml'];
        if (idx < steps.length - 1 || step.repeatCount > 1 || doc.customGroup.groupRepeatCount > 1) {
          subParts.push('停顿 ' + step.restAfterSeconds + 's');
        }
        info.appendChild(el('div', 'stage-sub', subParts.join(' · ')));
        chip.appendChild(info);
        stagesHost.appendChild(chip);
      });
    }

    var notes = [];
    if (doc.mode === 'auto-pour' && doc.autoPour.laterTemperatureC !== null &&
        doc.autoPour.laterTemperatureC !== doc.autoPour.startTemperatureC) {
      notes.push({
        text: '分段变温：第 ' + doc.autoPour.changeAtPour + ' 段起目标水温调整为 ' + doc.autoPour.laterTemperatureC + '°C。',
        caution: false,
      });
    }
    if (doc.mode === 'custom-group') {
      if (doc.customGroup.groupRepeatCount > 1) {
        notes.push({
          text: '整组循环：以上步骤重复执行 ' + doc.customGroup.groupRepeatCount + ' 轮（共 ' + summary.totalRunsCount + ' 次注水）。',
          caution: false,
        });
      }
      if (summary.hasHighPressureChannelingRisk) {
        notes.push({
          text: '通道效应风险：编排含最高 ' + formatFixed(summary.maxPressureTenthsBar, 1) +
            ' bar 高压段。多曲线切换时电磁阀会泄压，超过 2.0 bar 易打散粉饼并造成通道效应，建议改用纯流量或 ≤2.0 bar 低压曲线。',
          caution: true,
        });
      }
    }

    var noteEl = document.getElementById('config-note');
    noteEl.textContent = '';
    noteEl.classList.remove('config-note-caution');
    if (notes.length > 0) {
      var hasCaution = notes.some(function (n) { return n.caution; });
      if (hasCaution) noteEl.classList.add('config-note-caution');
      notes.forEach(function (n) {
        noteEl.appendChild(el('span', n.caution ? 'note-line note-line-caution' : 'note-line', n.text));
      });
      noteEl.hidden = false;
    }

    document.getElementById('recipe-card').hidden = false;
  }

  function fallbackCopy(text, onDone) {
    var area = document.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.position = 'fixed';
    area.style.opacity = '0';
    document.body.appendChild(area);
    area.select();
    try { document.execCommand('copy'); onDone(); } catch (_) {}
    document.body.removeChild(area);
  }

  function showError(title, body) {
    document.getElementById('error-title').textContent = title;
    document.getElementById('error-body').textContent = body;
    document.getElementById('error-card').hidden = false;
  }

  function renderAdvancedChart(doc, host, legendEl) {
    var stages = doc.stages;
    if (!stages || stages.length === 0) return false;

    var hasPressure = stages.some(function (s) { return s.action === 'pressure_constant' || s.action === 'pressure_follow'; });
    var hasFlow = stages.some(function (s) { return s.action === 'flow'; });
    var hasBloom = stages.some(function (s) { return s.action === 'bloom'; });

    legendEl.textContent = '';
    if (hasPressure) {
      var lp = el('span', 'legend-item');
      var sp = el('span', 'legend-swatch');
      sp.style.background = COLOR_PRESSURE;
      lp.appendChild(sp);
      lp.appendChild(document.createTextNode('压力'));
      legendEl.appendChild(lp);
    }
    if (hasFlow) {
      var lf = el('span', 'legend-item');
      var sf = el('span', 'legend-swatch');
      sf.style.background = COLOR_FLOW;
      lf.appendChild(sf);
      lf.appendChild(document.createTextNode('流速'));
      legendEl.appendChild(lf);
    }
    if (hasBloom) {
      var lb = el('span', 'legend-item');
      lb.appendChild(el('span', 'legend-swatch-dash'));
      lb.appendChild(document.createTextNode('闷蒸'));
      legendEl.appendChild(lb);
    }

    var svg = svgEl('svg', { viewBox: '0 0 320 100', width: '100%', height: '100', role: 'img', 'aria-label': '高级多段目标预览图' });
    var defs = svgEl('defs', {});
    var gBlue = svgEl('linearGradient', { id: 'advGradBlue', x1: '0', y1: '0', x2: '0', y2: '1' });
    gBlue.appendChild(svgEl('stop', { offset: '0%', 'stop-color': COLOR_PRESSURE, 'stop-opacity': '0.18' }));
    gBlue.appendChild(svgEl('stop', { offset: '100%', 'stop-color': COLOR_PRESSURE, 'stop-opacity': '0.01' }));
    defs.appendChild(gBlue);

    var gInk = svgEl('linearGradient', { id: 'advGradInk', x1: '0', y1: '0', x2: '0', y2: '1' });
    gInk.appendChild(svgEl('stop', { offset: '0%', 'stop-color': COLOR_FLOW, 'stop-opacity': '0.15' }));
    gInk.appendChild(svgEl('stop', { offset: '100%', 'stop-color': COLOR_FLOW, 'stop-opacity': '0.01' }));
    defs.appendChild(gInk);
    svg.appendChild(defs);

    var left = 10, right = 310, top = 22, bottom = 80;
    var step = (right - left) / stages.length;

    [28, 54].forEach(function (gy) {
      svg.appendChild(svgEl('line', { x1: left, y1: gy, x2: right, y2: gy, stroke: '#F0F1F4', 'stroke-width': 1 }));
    });
    svg.appendChild(svgEl('line', { x1: left, y1: bottom, x2: right, y2: bottom, stroke: '#E2E5EA', 'stroke-width': 1 }));

    var pMax = 12, fMax = 6;
    stages.forEach(function (s) {
      var val = s.targetTenths / 10;
      if ((s.action === 'pressure_constant' || s.action === 'pressure_follow') && val > pMax) pMax = val;
      if (s.action === 'flow' && val > fMax) fMax = val;
    });

    function stageGroup(s) {
      if (s.action === 'bloom') return 'bloom';
      return s.action === 'flow' ? 'flow' : 'pressure';
    }
    function stageY(s) {
      if (s.action === 'bloom') return bottom - 1;
      var lim = s.action === 'flow' ? fMax : pMax;
      var ratio = Math.max(0, Math.min(1, (s.targetTenths / 10) / lim));
      return bottom - (bottom - top) * (0.1 + ratio * 0.84);
    }

    var gap = stages.length > 8 ? 2 : 5;
    var showValueLabels = stages.length <= 6;
    var showIndexEvery = stages.length <= 10 ? 1 : 2;
    stages.forEach(function (s, i) {
      var grp = stageGroup(s);
      var rawX1 = left + step * i;
      var rawX2 = rawX1 + step;
      var x1 = i > 0 && stageGroup(stages[i - 1]) !== grp ? rawX1 + gap : rawX1;
      var x2 = i < stages.length - 1 && stageGroup(stages[i + 1]) !== grp ? rawX2 - gap : rawX2;
      if (x2 <= x1 + 2) { x1 = rawX1 + 0.5; x2 = rawX2 - 0.5; }
      var y = stageY(s);
      var cx = (x1 + x2) / 2;

      if (grp === 'bloom') {
        svg.appendChild(svgEl('line', {
          x1: x1,
          y1: bottom - 1,
          x2: x2,
          y2: bottom - 1,
          stroke: COLOR_BLOOM,
          'stroke-width': 2.2,
          'stroke-dasharray': '3 3',
          'stroke-linecap': 'round',
        }));
        if (showValueLabels) {
          var bLbl = svgEl('text', { x: cx, y: bottom - 8, 'text-anchor': 'middle', 'font-size': 8.5, 'font-weight': 600, fill: '#6B7280' });
          bLbl.textContent = '闷蒸 ' + s.exitValue + 's';
          svg.appendChild(bLbl);
        }
      } else {
        var isPressure = grp === 'pressure';
        var color = isPressure ? COLOR_PRESSURE : COLOR_FLOW;
        svg.appendChild(svgEl('rect', {
          x: x1,
          y: y,
          width: Math.max(1, x2 - x1),
          height: Math.max(0, bottom - y),
          fill: isPressure ? 'url(#advGradBlue)' : 'url(#advGradInk)',
        }));
        var strokeAttrs = {
          x1: x1,
          y1: y,
          x2: x2,
          y2: y,
          stroke: color,
          'stroke-width': stages.length > 10 ? 2 : 2.6,
          'stroke-linecap': 'round',
        };
        if (s.action === 'pressure_follow') strokeAttrs['stroke-dasharray'] = '4 2.5';
        svg.appendChild(svgEl('line', strokeAttrs));
        if (i > 0 && stageGroup(stages[i - 1]) === grp) {
          svg.appendChild(svgEl('line', {
            x1: rawX1,
            y1: stageY(stages[i - 1]),
            x2: rawX1,
            y2: y,
            stroke: color,
            'stroke-width': stages.length > 10 ? 2 : 2.6,
            'stroke-linecap': 'round',
          }));
        }
        if (stages.length <= 12) {
          svg.appendChild(svgEl('circle', { cx: cx, cy: y, r: stages.length > 6 ? 2.4 : 3.3, fill: color, stroke: '#FFFFFF', 'stroke-width': 1.3 }));
        }
        if (showValueLabels) {
          var vLbl = svgEl('text', { x: cx, y: Math.max(12, y - 7), 'text-anchor': 'middle', 'font-size': 9, 'font-weight': 700, fill: color });
          vLbl.textContent = formatFixed(s.targetTenths, 1) + (isPressure ? ' bar' : ' ml/s');
          svg.appendChild(vLbl);
        }
      }

      if (i % showIndexEvery === 0 || i === stages.length - 1) {
        var xLbl = svgEl('text', { x: cx, y: 95, 'text-anchor': 'middle', 'font-size': 8.5, fill: '#8E949E' });
        xLbl.textContent = (i + 1 < 10 ? '0' : '') + (i + 1);
        svg.appendChild(xLbl);
      }
    });

    host.textContent = '';
    host.appendChild(svg);
    return true;
  }

  function formatAdvancedAction(stage) {
    if (stage.action === 'pressure_constant') return '恒压 ' + formatFixed(stage.targetTenths, 1) + ' bar';
    if (stage.action === 'pressure_follow') return '跟随压 ' + formatFixed(stage.targetTenths, 1) + ' bar';
    if (stage.action === 'flow') return '控流 ' + formatFixed(stage.targetTenths, 1) + ' ml/s';
    return '停泵闷蒸';
  }

  function formatAdvancedCondition(exitType, exitValue) {
    if (exitType === 'weight') {
      var prefix = exitValue <= 200 ? '首滴 ' : '液重达 ';
      return prefix + formatFixed(exitValue, 2) + ' g';
    }
    if (exitType === 'time') return '时长 ' + exitValue + ' s';
    if (exitType === 'water') return '水量 ' + formatFixed(exitValue, 1) + ' ml';
    if (exitType === 'pressure_over') return '压力 ≥ ' + formatFixed(exitValue, 1) + ' bar';
    if (exitType === 'pressure_under') return '压力 ≤ ' + formatFixed(exitValue, 1) + ' bar';
    if (exitType === 'flow_over') return '流速 ≥ ' + formatFixed(exitValue, 1) + ' ml/s';
    if (exitType === 'flow_under') return '流速 ≤ ' + formatFixed(exitValue, 1) + ' ml/s';
    return String(exitValue);
  }

  function formatAdvancedStageSubTokens(stage) {
    var tokens = [formatAdvancedCondition(stage.exitType, stage.exitValue)];
    if (stage.secondaryExitCondition) {
      tokens.push('或 ' + formatAdvancedCondition(stage.secondaryExitCondition.type, stage.secondaryExitCondition.value));
    }
    if (stage.safetyTimeoutSeconds !== null) tokens.push('超时 ' + stage.safetyTimeoutSeconds + 's');
    if (stage.safetyWaterMl !== null) tokens.push('限水 ' + stage.safetyWaterMl + 'ml');
    return tokens;
  }

  function appendNowrapSubTokens(container, tokens) {
    var sub = el('div', 'stage-sub');
    tokens.forEach(function (tok, i) {
      if (i > 0) {
        var sep = el('span', 'stage-sub-sep', '·');
        sep.setAttribute('aria-hidden', 'true');
        sub.appendChild(sep);
      }
      sub.appendChild(el('span', 'stage-sub-token', tok));
    });
    container.appendChild(sub);
  }

  function formatAdvancedExit(stage) {
    var primary = formatAdvancedCondition(stage.exitType, stage.exitValue);
    if (stage.secondaryExitCondition) {
      return primary + ' 或 ' + formatAdvancedCondition(stage.secondaryExitCondition.type, stage.secondaryExitCondition.value);
    }
    return primary;
  }

  function formatAdvancedStageHeading(stage, idx) {
    var numLabel = (idx + 1 < 10 ? '0' : '') + (idx + 1);
    var actionText = formatAdvancedAction(stage);
    var trimmedName = (stage.name || '').trim();
    if (!trimmedName) return numLabel + ' · ' + actionText;
    if (trimmedName === actionText || (stage.action === 'bloom' && (trimmedName === '停泵闷蒸' || trimmedName === '闷蒸'))) {
      return numLabel + ' · ' + actionText;
    }
    return numLabel + ' · ' + trimmedName + ' · ' + actionText;
  }

  function renderAdvancedRecipe(doc, payload) {
    document.title = doc.name + ' · OpenHOYI 高级曲线配方';
    setupHero(payload);

    document.getElementById('curve-name').textContent = doc.name;
    var modePill = document.getElementById('curve-mode');
    modePill.textContent = '高级 · 液重优先';
    modePill.classList.add('mode-pill-advanced');

    var hasP = doc.stages.some(function (s) { return s.action === 'pressure_constant' || s.action === 'pressure_follow'; });
    var hasF = doc.stages.some(function (s) { return s.action === 'flow'; });
    var hasBloom = doc.stages.some(function (s) { return s.action === 'bloom'; });
    var hasSensor = doc.stages.some(function (s) {
      var pSensor = s.exitType === 'pressure_over' || s.exitType === 'pressure_under' || s.exitType === 'flow_over' || s.exitType === 'flow_under';
      var sSensor = s.secondaryExitCondition && (
        s.secondaryExitCondition.type === 'pressure_over' || s.secondaryExitCondition.type === 'pressure_under' ||
        s.secondaryExitCondition.type === 'flow_over' || s.secondaryExitCondition.type === 'flow_under'
      );
      return pSensor || sSensor;
    });
    var metaParts = [doc.stages.length + ' 段高级配方'];
    if (doc.category) metaParts.push(doc.category);
    if (hasP && hasF) metaParts.push('压流混搭');
    else if (hasF) metaParts.push('纯流速');
    else if (hasP) metaParts.push('纯压力');
    if (hasBloom) metaParts.push('含闷蒸');
    if (hasSensor) metaParts.push('压/流切段');
    if (doc.requiresScale) metaParts.push('支持蓝牙秤');
    document.getElementById('curve-meta').textContent = metaParts.join(' · ');

    var targetWeight = doc.finalTargetWeightHundredthsGram > 0 ? doc.finalTargetWeightHundredthsGram : doc.targetHundredthsGram;
    renderKpis([
      { label: '萃取水温', val: String(doc.temperatureC), unit: '°C' },
      { label: '目标液重', val: targetWeight === 0 ? '按段结束' : formatFixed(targetWeight, 2), unit: targetWeight === 0 ? '' : 'g' },
      { label: '安全水量', val: String(doc.totalSafetyWaterBudgetMl), unit: 'ml' },
    ]);

    var chartTitle = document.getElementById('chart-title');
    if (chartTitle) chartTitle.textContent = 'ADVANCED PROFILE · 1–20 段液重优先配方';
    var chartWrap = document.getElementById('chart-wrap');
    if (renderAdvancedChart(doc, document.getElementById('chart-host'), document.getElementById('chart-legend'))) {
      chartWrap.hidden = false;
    }

    var stagesHost = document.getElementById('stages-grid');
    stagesHost.textContent = '';
    stagesHost.classList.toggle('single-col', doc.stages.length === 1);
    var flowOrdinal = 0;
    doc.stages.forEach(function (s, idx) {
      var chip = el('div', 'stage-chip');
      var bar = el('span', 'stage-bar');
      if (s.action === 'bloom') {
        bar.style.background = COLOR_BLOOM;
      } else if (s.action === 'flow') {
        bar.style.background = stageAccent('flow', flowOrdinal++);
      } else {
        bar.style.background = COLOR_PRESSURE;
      }
      chip.appendChild(bar);

      var info = el('div');
      info.appendChild(el('div', 'stage-main', formatAdvancedStageHeading(s, idx)));
      appendNowrapSubTokens(info, formatAdvancedStageSubTokens(s));
      chip.appendChild(info);
      stagesHost.appendChild(chip);
    });

    var notes = [];
    if (doc.compensationHundredthsGram !== 0) {
      var sign = doc.compensationHundredthsGram > 0 ? '+' : '';
      notes.push('重量补偿：' + sign + formatFixed(doc.compensationHundredthsGram, 2) + ' g');
    }
    if (doc.requiresScale) {
      notes.push('液重优先切段：连接蓝牙秤时按液重实时切段，未连秤时自动按各段兜底时长/水量执行。');
    }
    notes.push('高级模式通过 OpenHOYI App 实时热切执行，不写入咖啡机机身手柄。');

    var noteEl = document.getElementById('config-note');
    noteEl.textContent = '';
    noteEl.classList.remove('config-note-caution');
    notes.forEach(function (line) {
      noteEl.appendChild(el('span', 'note-line', line));
    });
    noteEl.hidden = false;

    document.getElementById('recipe-card').hidden = false;
  }

  function boot() {
    var payload = extractPayload();
    if (!payload) {
      showError('未检测到曲线配方', '请通过 OpenHOYI 分享的配方卡片二维码或完整曲线链接打开此页面。');
      return;
    }
    try {
      var doc = decodePayload(payload);
      if (doc.kind === 'sequence') {
        renderSequence(doc, payload);
      } else if (doc.kind === 'advanced_curve') {
        renderAdvancedRecipe(doc, payload);
      } else {
        renderRecipe(doc, payload);
      }
    } catch (err) {
      if (err && err.code === 'UNSUPPORTED_VERSION') {
        showError(
          '需要更新页面或 OpenHOYI',
          '这条曲线使用了较新的分享协议（v' + err.foundVersion + '），当前页面最高支持 v' + err.maxSupportedVersion + '。请刷新页面或更新到最新版 OpenHOYI 后再导入。'
        );
      } else {
        showError('配方链接无效或已损坏', '无法解析这条曲线数据。请确认链接完整，或让分享者重新导出分享卡片。');
      }
    }
  }

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = {
      decodePayload: decodePayload,
      crc16: crc16,
      VERSION_V1: VERSION_V1,
      VERSION_V2: VERSION_V2,
      VERSION_V3: VERSION_V3,
      VERSION_V4: VERSION_V4,
      MAX_SUPPORTED_VERSION: MAX_SUPPORTED_VERSION,
      sequenceTimelineSegments: sequenceTimelineSegments,
      summarizeSequence: summarizeSequence,
      formatAdvancedStageHeading: formatAdvancedStageHeading,
      formatAdvancedExit: formatAdvancedExit,
      formatAdvancedStageSubTokens: formatAdvancedStageSubTokens,
    };
  } else if (typeof window !== 'undefined') {
    window.addEventListener('DOMContentLoaded', boot);
  }
})();
