(function () {
  'use strict';

  var STAGE_COLORS = ['#006B64', '#3066D1', '#A34B00', '#7941A5'];
  var COLOR_PRESSURE = '#3066D1';
  var COLOR_FLOW = '#006B64';
  var SVG_NS = 'http://www.w3.org/2000/svg';
  var MAX_PAYLOAD_CHARS = 1024;
  var MAX_NAME_BYTES = 300;
  var REPOSITORY = 'boolean93/openhoyi';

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

  function formatFixed(raw, decimals) {
    var sign = raw < 0 ? '-' : '';
    var abs = Math.abs(raw);
    if (decimals === 0) return sign + String(abs);
    var factor = decimals === 1 ? 10 : 100;
    var whole = Math.floor(abs / factor);
    var frac = String(abs % factor).padStart(decimals, '0').replace(/0+$/, '');
    return frac ? sign + whole + '.' + frac : sign + whole;
  }

  function decodePayload(payload) {
    var bytes = decodeBase64Url(payload.trim());
    if (bytes.length < 12) throw new Error('Payload too short');
    var limit = bytes.length - 2;
    var expectedCrc = ((bytes[limit] << 8) | bytes[limit + 1]) & 0xffff;
    if (expectedCrc !== crc16(bytes, limit)) throw new Error('Checksum mismatch');

    var offset = 0;
    function need(n) {
      if (offset + n > limit) throw new Error('Truncated payload');
    }
    function u8() { need(1); return bytes[offset++]; }
    function u16() { need(2); var v = (bytes[offset] << 8) | bytes[offset + 1]; offset += 2; return v; }
    function i16() { var v = u16(); return v >= 0x8000 ? v - 0x10000 : v; }

    var version = u8();
    if (version !== 1) throw new Error('Unsupported version');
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
    var nameBytes = bytes.slice(offset, offset + nameLen);
    offset += nameLen;
    if (offset !== limit) throw new Error('Trailing bytes');

    var name = new TextDecoder('utf-8', { fatal: true }).decode(nameBytes);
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

    return {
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
      lp.appendChild(document.createTextNode('压力 bar'));
      legendEl.appendChild(lp);
    }
    if (hasFlow) {
      var lf = el('span', 'legend-item');
      var sf = el('span', 'legend-swatch');
      sf.style.background = COLOR_FLOW;
      lf.appendChild(sf);
      lf.appendChild(document.createTextNode('流速 ml/s'));
      legendEl.appendChild(lf);
    }

    var svg = svgEl('svg', { viewBox: '0 0 320 96', width: '100%', height: '96', role: 'img', 'aria-label': '阶段目标预览图' });
    var left = 10, right = 310, top = 22, bottom = 78;
    var step = (right - left) / doc.stages.length;

    [26, 52].forEach(function (gy) {
      svg.appendChild(svgEl('line', { x1: left, y1: gy, x2: right, y2: gy, stroke: '#E6EDE5', 'stroke-width': 1 }));
    });
    svg.appendChild(svgEl('line', { x1: left, y1: bottom, x2: right, y2: bottom, stroke: '#D5DFD4', 'stroke-width': 1 }));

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

    var gap = 5;
    doc.stages.forEach(function (s, i) {
      var rawX1 = left + step * i;
      var rawX2 = rawX1 + step;
      var x1 = i > 0 && units[i - 1] !== units[i] ? rawX1 + gap : rawX1;
      var x2 = i < doc.stages.length - 1 && units[i + 1] !== units[i] ? rawX2 - gap : rawX2;
      var y = stageY(s, i);
      var color = units[i] === 'pressure' ? COLOR_PRESSURE : COLOR_FLOW;

      if (i > 0) {
        svg.appendChild(svgEl('line', { x1: rawX1, y1: 12, x2: rawX1, y2: bottom, stroke: '#E6EDE5', 'stroke-dasharray': '3 3' }));
      }
      svg.appendChild(svgEl('rect', { x: x1, y: y, width: x2 - x1, height: bottom - y, fill: color, opacity: '0.1' }));
      svg.appendChild(svgEl('line', { x1: x1, y1: y, x2: x2, y2: y, stroke: color, 'stroke-width': 2.6, 'stroke-linecap': 'round' }));
      if (i > 0 && units[i - 1] === units[i]) {
        svg.appendChild(svgEl('line', { x1: rawX1, y1: stageY(doc.stages[i - 1], i - 1), x2: rawX1, y2: y, stroke: color, 'stroke-width': 2.6, 'stroke-linecap': 'round' }));
      }
      var cx = (x1 + x2) / 2;
      svg.appendChild(svgEl('circle', { cx: cx, cy: y, r: 3.4, fill: STAGE_COLORS[i] || color, stroke: '#FFFFFF', 'stroke-width': 1.4 }));
      var label = svgEl('text', { x: cx, y: Math.max(12, y - 8), 'text-anchor': 'middle', 'font-size': 9.5, 'font-weight': 600, fill: color });
      label.textContent = formatFixed(s.target, 1) + (units[i] === 'pressure' ? ' bar' : ' ml/s');
      svg.appendChild(label);

      var xLabel = svgEl('text', { x: cx, y: 92, 'text-anchor': 'middle', 'font-size': 9, fill: '#66766B' });
      xLabel.textContent = '阶段 ' + (i + 1);
      svg.appendChild(xLabel);
    });

    host.textContent = '';
    host.appendChild(svg);
    return true;
  }

  function renderRecipe(doc, payload) {
    document.title = doc.name + ' · OpenHOYI 萃取配方';
    var isWeChat = /MicroMessenger/i.test(navigator.userAgent || '');
    var quickBar = document.getElementById('quick-bar');
    var quickTitle = document.getElementById('quick-title');
    var quickHint = document.getElementById('quick-hint');
    var openBtn = document.getElementById('open-app-btn');
    var copyBtn = document.getElementById('copy-link-btn');

    quickBar.hidden = false;
    var shareUrl = window.location.href;

    if (isWeChat) {
      quickTitle.textContent = '已安装 OpenHOYI？';
      quickHint.textContent = '复制链接回 App 粘贴导入，或点右上角在浏览器打开直跳。';
      openBtn.hidden = true;
      copyBtn.className = 'btn btn-primary';
      copyBtn.textContent = '复制曲线链接';
    } else {
      quickTitle.textContent = '已安装 OpenHOYI？';
      quickHint.textContent = '直接拉起应用预览并确认保存，数据纯离线解析。';
      openBtn.hidden = false;
      openBtn.href = 'openhoyi://curve#' + payload;
      copyBtn.className = 'btn btn-secondary';
      copyBtn.textContent = '复制链接';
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
    var kpis = [
      { label: '萃取水温', val: String(doc.temperatureC), unit: '°C' },
      { label: '目标液重', val: doc.targetHundredthsGram === 0 ? '不限' : formatFixed(doc.targetHundredthsGram, 2), unit: doc.targetHundredthsGram === 0 ? '' : 'g' },
      { label: '总水量上限', val: doc.totalWaterLimitMl !== null ? String(doc.totalWaterLimitMl) : formatFixed(assignedTenths, 1), unit: doc.totalWaterLimitMl !== null ? 'ml' : 'ml (自动)' },
    ];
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

    var chartWrap = document.getElementById('chart-wrap');
    if (renderChart(doc, document.getElementById('chart-host'), document.getElementById('chart-legend'))) {
      chartWrap.hidden = false;
    }

    var stagesHost = document.getElementById('stages-grid');
    stagesHost.textContent = '';
    doc.stages.forEach(function (s, idx) {
      var chip = el('div', 'stage-chip');
      var dot = el('span', 'stage-dot');
      dot.style.background = STAGE_COLORS[idx] || COLOR_FLOW;
      chip.appendChild(dot);

      var info = el('div');
      var u = stageUnit(doc, idx);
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

  function hydrateDownload() {
    var isWeChat = /MicroMessenger/i.test(navigator.userAgent || '');
    var direct = document.getElementById('direct-apk-btn');
    var fallback = document.getElementById('release-btn');
    var note = document.getElementById('download-note');
    if (isWeChat) {
      note.textContent = '微信内可能拦截 APK 下载；如无法下载，请点右上角在浏览器中打开。';
      return;
    }
    if (!direct || !fallback || typeof fetch !== 'function' || typeof AbortController !== 'function') return;
    var controller = new AbortController();
    var timer = setTimeout(function () { controller.abort(); }, 3500);
    fetch('../updates/dev.json', { signal: controller.signal, cache: 'no-cache', redirect: 'error' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (index) {
        if (!index || index.available !== true || typeof index.releaseTag !== 'string' || typeof index.assetName !== 'string') return;
        if (!/^dev-[1-9][0-9]*$/.test(index.releaseTag) || !/^[A-Za-z0-9._-]+\.apk$/.test(index.assetName)) return;
        var expected = 'https://github.com/' + REPOSITORY + '/releases/download/' + index.releaseTag + '/' + index.assetName;
        if (index.downloadUrl !== expected) return;
        direct.href = expected;
        direct.textContent = '下载 OpenHOYI APK (' + index.releaseTag + ')';
        direct.hidden = false;
        fallback.hidden = true;
      })
      .catch(function () {})
      .finally(function () { clearTimeout(timer); });
  }

  function showError(title, body) {
    document.getElementById('error-title').textContent = title;
    document.getElementById('error-body').textContent = body;
    document.getElementById('error-card').hidden = false;
  }

  function boot() {
    hydrateDownload();
    var payload = extractPayload();
    if (!payload) {
      showError('未检测到曲线配方', '请通过 OpenHOYI 分享的配方卡片二维码或完整曲线链接打开此页面。');
      return;
    }
    try {
      var doc = decodePayload(payload);
      renderRecipe(doc, payload);
    } catch (_) {
      showError('配方链接无效或已损坏', '无法解析这条曲线数据。请确认链接完整，或让分享者重新导出分享卡片。');
    }
  }

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = { decodePayload: decodePayload, crc16: crc16 };
  } else if (typeof window !== 'undefined') {
    window.addEventListener('DOMContentLoaded', boot);
  }
})();
