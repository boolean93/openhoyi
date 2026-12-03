(function () {
  'use strict';

  var VERSION_V1 = 1;
  var VERSION_V2 = 2;
  var MAX_SUPPORTED_VERSION = 2;
  var COLOR_PRESSURE = '#2563EB';
  var COLOR_FLOW = '#111315';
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
      heroTitle.textContent = '点击下方按钮直接拉起 OpenHOYI 导入预览';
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
      MAX_SUPPORTED_VERSION: MAX_SUPPORTED_VERSION,
      sequenceTimelineSegments: sequenceTimelineSegments,
      summarizeSequence: summarizeSequence,
    };
  } else if (typeof window !== 'undefined') {
    window.addEventListener('DOMContentLoaded', boot);
  }
})();
