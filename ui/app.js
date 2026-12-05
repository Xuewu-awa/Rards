'use strict';
/* ============================================================================
   RARDS · NIKO OS
   ----------------------------------------------------------------------------
   界面只做三件事：把 kmod 的状态读出来、把操作送回去、把话说得像夜里该说的。
   与 Java 的约定（不要改名）：
     Java → JS: kmodOnList / kmodOnStatus / kmodOnCrash / kmodOnLog /
                kmodOnToggled / kmodOnDeleted / kmodOnInstalled /
                kmodOnPakChanged / kmodOnPakOrdered / kmodOnPakDeleted /
                kmodOnSettings / kmodOnSettingsSaved / kmodOnCrashAcked /
                kmodOnSafeCleared / kmodOnUnquarantined / kmodOnLauncherResume /
                kmodOnVerify / kmodOnCatalog / kmodOnCatalogInstalled /
                catalogOnProgress / kmodOnReload /
                selfUpdateResult /
                updateOnStatus / updateOnProbe / updateOnProgress / updateOnStage /
                updateOnInstalled / updateOnError /
                radsOnCheck / radsOnStage / radsOnProgress / radsOnInstalled / radsOnError
     JS → Java: Android.<method>.apply(Android, args)
     Java 直接调: loadSavedSettings / showModList / window.__radsRefresh
   ========================================================================= */

var S = {
  tab: 'home',
  filter: 'all',
  mods: [], paks: [],
  status: {}, crash: null,
  detailKey: null,
  catalog: null, catalogAt: 0, catalogBusy: false, catalogError: '',
  discoverQuery: '',
  update: {},
  rads: {},
  changelog: null,
  appVersion: '', rardsVersion: '', kmodVersion: '', gameVersion: '',
  debug: [],
  suppressCrashModal: false
};

var TABS = { home: 1, mods: 1, discover: 1, logs: 1, settings: 1 };
/* 不是底栏窗口、但可以是「当前页」的页：详情 / 游戏更新 / 更新日志。
   这些页用一个返回按钮回到底栏那五页，底栏保持五格。 */
var SUBPAGES = { detail: 'mods', update: 'settings', changelog: 'settings' };
var DEFAULT_LINE = '夜里很安静。\n灯给你留着了。';
var PHASE = { starting: '启动中', stable: '稳定', loading: '载入中', init: '初始化', boot: '启动中' };

function $(s) { return document.querySelector(s); }
function $$(s) { return Array.prototype.slice.call(document.querySelectorAll(s)); }

/* ============================================================================
   桥
   ========================================================================= */
function bridge(name) {
  var args = Array.prototype.slice.call(arguments, 1);
  try {
    if (window.Android && typeof Android[name] === 'function') {
      Android[name].apply(Android, args);
      return true;
    }
  } catch (e) { dbg('bridge ' + name + ' 失败: ' + e); }
  dbg('无桥 ' + name);
  return false;
}

function dbg() {
  var line = Array.prototype.slice.call(arguments).join(' ');
  S.debug.push(line);
  if (S.debug.length > 240) S.debug.shift();
  var el = $('#dbgBody');
  if (el && $('#dbgPanel') && $('#dbgPanel').classList.contains('on')) {
    el.textContent = S.debug.slice(-70).join('\n');
    el.scrollTop = el.scrollHeight;
  }
  try { if (window.Android && Android.logToDebug) Android.logToDebug('[ui] ' + line); } catch (e) {}
}

var toastTimer = null;
function toast(msg) {
  var el = $('#toast');
  if (!el) return;
  el.textContent = msg;
  el.classList.add('on');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(function () { el.classList.remove('on'); }, 1900);
}

function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

function fmtBytes(n) {
  n = Number(n) || 0;
  if (n < 1024) return n + ' B';
  if (n < 1048576) return (n / 1024).toFixed(n < 10240 ? 1 : 0) + ' KB';
  if (n < 1073741824) return (n / 1048576).toFixed(1) + ' MB';
  return (n / 1073741824).toFixed(2) + ' GB';
}

function parse(json, fb) {
  try { return typeof json === 'string' ? JSON.parse(json) : json; }
  catch (e) { dbg('parse: ' + String(json).slice(0, 120)); return fb; }
}

function setText(sel, v) {
  var el = $(sel);
  if (el) el.textContent = v == null ? '—' : String(v);
}

/* ============================================================================
   像素字
   ----------------------------------------------------------------------------
   只给英文小标签用：5×7 点阵，整数倍放大，跟大幅插画 / 中文标题分开。
   <span class="pix" data-pix="LAST RUN" data-pix-scale="1"></span>
   ========================================================================= */
var PIX = {
  A: '01110 10001 10001 11111 10001 10001 10001',
  B: '11110 10001 10001 11110 10001 10001 11110',
  C: '01110 10001 10000 10000 10000 10001 01110',
  D: '11110 10001 10001 10001 10001 10001 11110',
  E: '11111 10000 10000 11110 10000 10000 11111',
  F: '11111 10000 10000 11110 10000 10000 10000',
  G: '01110 10001 10000 10111 10001 10001 01110',
  H: '10001 10001 10001 11111 10001 10001 10001',
  I: '11111 00100 00100 00100 00100 00100 11111',
  J: '00111 00010 00010 00010 00010 10010 01100',
  K: '10001 10010 10100 11000 10100 10010 10001',
  L: '10000 10000 10000 10000 10000 10000 11111',
  M: '10001 11011 10101 10101 10001 10001 10001',
  N: '10001 11001 10101 10011 10001 10001 10001',
  O: '01110 10001 10001 10001 10001 10001 01110',
  P: '11110 10001 10001 11110 10000 10000 10000',
  Q: '01110 10001 10001 10001 10101 10010 01101',
  R: '11110 10001 10001 11110 10100 10010 10001',
  S: '01111 10000 10000 01110 00001 00001 11110',
  T: '11111 00100 00100 00100 00100 00100 00100',
  U: '10001 10001 10001 10001 10001 10001 01110',
  V: '10001 10001 10001 10001 10001 01010 00100',
  W: '10001 10001 10001 10101 10101 11011 10001',
  X: '10001 10001 01010 00100 01010 10001 10001',
  Y: '10001 10001 01010 00100 00100 00100 00100',
  Z: '11111 00001 00010 00100 01000 10000 11111',
  '0': '01110 10001 10011 10101 11001 10001 01110',
  '1': '00100 01100 00100 00100 00100 00100 01110',
  '2': '01110 10001 00001 00010 00100 01000 11111',
  '3': '11111 00010 00100 00010 00001 10001 01110',
  '4': '00010 00110 01010 10010 11111 00010 00010',
  '5': '11111 10000 11110 00001 00001 10001 01110',
  '6': '00110 01000 10000 11110 10001 10001 01110',
  '7': '11111 00001 00010 00100 01000 01000 01000',
  '8': '01110 10001 10001 01110 10001 10001 01110',
  '9': '01110 10001 10001 01111 00001 00010 01100',
  '.': '00000 00000 00000 00000 00000 01100 01100',
  '/': '00001 00010 00010 00100 01000 01000 10000',
  '-': '00000 00000 00000 11111 00000 00000 00000',
  ':': '00000 01100 01100 00000 01100 01100 00000',
  '?': '01110 10001 00001 00010 00100 00000 00100',
  ' ': '00000 00000 00000 00000 00000 00000 00000'
};

function pixSvg(text, scale) {
  scale = scale || 1;
  var chars = String(text == null ? '' : text).toUpperCase().split('');
  if (!chars.length) return '';
  var cw = 6 * scale, ch = 7 * scale;
  var width = chars.length * cw - scale;
  var d = '';
  for (var i = 0; i < chars.length; i++) {
    var rows = String(PIX[chars[i]] || PIX['?']).split(' ');
    for (var y = 0; y < 7; y++) {
      var row = rows[y] || '';
      for (var x = 0; x < 5; x++) {
        if (row.charAt(x) === '1') {
          d += 'M' + (i * cw + x * scale) + ' ' + (y * scale) +
            'h' + scale + 'v' + scale + 'h-' + scale + 'z';
        }
      }
    }
  }
  return '<svg viewBox="0 0 ' + width + ' ' + ch + '" width="' + width + '" height="' + ch +
    '" shape-rendering="crispEdges" aria-hidden="true" focusable="false"><path d="' +
    d + '" fill="currentColor"/></svg>';
}

function renderPix(root) {
  var scope = root || document;
  Array.prototype.forEach.call(scope.querySelectorAll('[data-pix]'), function (el) {
    var scale = Number(el.getAttribute('data-pix-scale') || 1);
    el.innerHTML = pixSvg(el.getAttribute('data-pix'), scale);
  });
}

/* ============================================================================
   导航
   ========================================================================= */
function go(tab) {
  // 只认底栏四页和四个子页；子页的「当前页」仍然记成它自己，底栏高亮回父页
  var isTab = !!TABS[tab];
  var parent = isTab ? tab : SUBPAGES[tab];
  if (!isTab && !parent) return;
  // 已经在当前页：不要重复触发页面刷新（设置页的空响会重新打字）
  var cur = $('#page-' + tab);
  if (S.tab === tab && cur && cur.classList.contains('on')) { dbg('tab ' + tab + '（已在此页）'); return; }
  S.tab = tab;
  var os = $('#os');
  if (os) os.setAttribute('data-tab', parent);
  $$('.page').forEach(function (p) { p.classList.toggle('on', p.id === 'page-' + tab); });
  $$('.tab').forEach(function (t) { t.classList.toggle('on', t.getAttribute('data-tab') === parent); });
  if (cur) cur.scrollTop = 0;
  if (tab === 'mods') renderMods();
  if (tab === 'detail') renderDetail();
  if (tab === 'discover') { renderDiscover(); if (!S.catalog && !S.catalogBusy) loadCatalog(false); }
  if (tab === 'update') {
    bridge('kmodUpdateStatus');
    renderUpdate();
  }
  if (tab === 'changelog') loadChangelog();
  if (tab === 'logs') { bridge('kmodCrash'); bridge('kmodLog', 200); }
  if (tab === 'settings') { bridge('kmodStatus'); bridge('kmodUpdateStatus'); radsRender(); typeKongxiang(); }
  dbg('tab ' + tab);
}

/** 开详情页（P2-1：独立一页，不再在卡片里展开） */
function openDetail(key) {
  if (!key) return;
  S.detailKey = key;
  go('detail');
}

function closeDetail() {
  S.detailKey = null;
  go('mods');
}

/* ============================================================================
   夜空 / 时钟
   ========================================================================= */
function makeStars() {
  var host = $('#stars');
  if (!host) return;
  var html = '';
  for (var i = 0; i < 46; i++) {
    var big = Math.random() < 0.14;
    html += '<i class="star' + (big ? ' big' : '') + '" style="left:' +
      (Math.random() * 100).toFixed(2) + '%;top:' + (Math.random() * 100).toFixed(2) +
      '%;animation-delay:' + (Math.random() * 6).toFixed(2) +
      's;animation-duration:' + (4 + Math.random() * 5).toFixed(2) + 's"></i>';
  }
  host.innerHTML = html;
}

function pad2(n) { return (n < 10 ? '0' : '') + n; }

function tickClock() {
  var el = $('#clock');
  if (!el) return;
  var d = new Date();
  el.textContent = pad2(d.getHours()) + ':' + pad2(d.getMinutes());
}

/* ============================================================================
   计数
   ========================================================================= */
function enabledCount() {
  return S.mods.filter(function (m) { return m.enabled; }).length +
         S.paks.filter(function (p) { return p.enabled; }).length;
}
function totalCount() { return S.mods.length + S.paks.length; }

/* ============================================================================
   版本 / 问候
   ========================================================================= */
function applyInfo(json) {
  var d = parse(json, {}) || {};
  if (d.version) S.appVersion = d.version;
  if (d.rardsVersion) S.rardsVersion = d.rardsVersion;
  if (d.kmodVersion) S.kmodVersion = d.kmodVersion;
  if (d.gameVersion) S.gameVersion = d.gameVersion;

  setText('#aboutVer', (S.rardsVersion ? 'V' + S.rardsVersion + ' · ' : '') + (S.appVersion || '—'));
  setText('#aboutGame', S.gameVersion || '—');
  setText('#kmodVersion', S.kmodVersion || '—');
  setText('#gameVersion', S.gameVersion || '—');
  setText('#changelogVer', changelogLatest());
  setText('#wcFootVer', S.appVersion || '—');
  setText('#wcKmod', S.kmodVersion || '—');
  setText('#wcGame', S.gameVersion || '—');
  if (d.modsDir) setText('#modsPath', d.modsDir);
  radsRender();
}

function greet() {
  // 开屏不再放随机长句；空响留给设置页的打字机
}

/* ============================================================================
   模组
   ========================================================================= */
function allItems() {
  var out = [];
  S.paks.forEach(function (p) {
    out.push({
      key: 'p:' + p.name,
      kind: 'pak',
      name: String(p.name).replace(/\.disabled$/i, ''),
      enabled: !!p.enabled,
      size: p.size,
      raw: p
    });
  });
  S.mods.forEach(function (m) {
    out.push({
      key: 'm:' + m.id,
      kind: m.hasNative ? 'cpp' : 'lua',
      name: m.name || m.id,
      enabled: !!m.enabled,
      size: m.size,
      raw: m
    });
  });
  // 固定顺序：pak 按 pak-order.txt，模组按 mtime 倒序（新装的在上）再按 id。
  // 绝不能按 enabled 排：一开关卡片就换位置（R-1 回归）。
  out.sort(function (a, b) {
    if (a.kind === 'pak' && b.kind === 'pak') return (a.raw.order || 0) - (b.raw.order || 0);
    if (a.kind === 'pak') return -1;
    if (b.kind === 'pak') return 1;
    var ma = Number(a.raw.mtime) || 0, mb = Number(b.raw.mtime) || 0;
    if (ma !== mb) return mb - ma;
    return String(a.key).localeCompare(String(b.key));
  });
  return out;
}

function updateCounts(all) {
  all = all || allItems();
  setText('#nAll', all.length);
  setText('#nOn', all.filter(function (x) { return x.enabled; }).length);
  setText('#nOff', all.filter(function (x) { return !x.enabled; }).length);
  setText('#modsCount', all.length);
}

function filtered() {
  var arr = allItems(), f = S.filter;
  if (f === 'on') return arr.filter(function (x) { return x.enabled; });
  if (f === 'off') return arr.filter(function (x) { return !x.enabled; });
  if (f === 'pak' || f === 'lua' || f === 'cpp') return arr.filter(function (x) { return x.kind === f; });
  return arr;
}

function tagOf(kind) {
  if (kind === 'pak') return 'PAK';
  if (kind === 'cpp') return 'CPP';
  return 'LUA';
}

function metaOf(it) {
  var bits = [];
  if (it.kind === 'pak') {
    var p = it.raw || {};
    bits.push(fmtBytes(it.size));
    if (p.fileCount) bits.push(p.fileCount + ' 文件');
    if (p.pakVersion) bits.push('v' + p.pakVersion);
    if (p.order != null) bits.push('第 ' + (p.order + 1) + ' 位');
  } else {
    var m = it.raw || {};
    bits.push('v' + (m.version || '?'));
    if (m.author) bits.push(m.author);
    bits.push(fmtBytes(it.size));
    if (m.pakCount) bits.push(m.pakCount + ' 个 pak');
  }
  return bits;
}

/** 卡片右下角那串小旗子：问题 / 隔离 / 索引坏 / 冲突 */
function flagsOf(it) {
  var raw = it.raw || {};
  var html = '';
  var probs = raw.problems || [];
  if (probs.length) html += '<span class="sep">·</span><span class="bad">' + esc(probs[0]) + '</span>';
  if (raw.quarantined) html += '<span class="sep">·</span><span class="bad">已隔离</span>';
  if (it.kind === 'pak' && raw.indexHashOk === false) {
    html += '<span class="sep">·</span><span class="bad">索引校验失败</span>';
  }
  if (raw.encrypted) html += '<span class="sep">·</span><span class="warn">加密索引</span>';
  if (Number(raw.conflictCount) > 0) {
    html += '<span class="sep">·</span><span class="warn">撞 ' +
      ((raw.conflicts || []).length || 1) + ' 个 pak</span>';
  }
  return html;
}

function renderMods() {
  var host = $('#modList');
  if (!host) return;

  var all = allItems();
  updateCounts(all);

  var arr = filtered();
  if (!arr.length) {
    var first = !all.length;
    var html = '<div class="empty">' +
      '<img class="empty-pet" src="niko/pet.png" alt="">' +
      '<span class="empty-k" data-pix="EMPTY BAG"></span>' +
      '<div class="ep"><b>' + (first ? '行囊是空的' : '这个抽屉是空的') + '</b></div>';
    if (first) {
      html += '<ol class="steps">' +
        '<li><i>01</i><span>拿到一个模组文件</span></li>' +
        '<li><i>02</i><span>点右下角 +，选中它</span></li>' +
        '<li><i>03</i><span>回来把灯点亮</span></li>' +
        '</ol>';
    }
    html += '</div>';
    host.innerHTML = html;
    renderPix(host);
    return;
  }

  var html = '';
  arr.forEach(function (it) {
    html += '<article class="mod ' + (it.enabled ? 'on' : 'off') + '" data-key="' + esc(it.key) + '">';
    html += '<div class="mod-row" data-act="open">';
    html += '<div class="kind ' + it.kind + '"><span>' + tagOf(it.kind) + '</span></div>';
    html += '<div class="mod-main">';
    html += '<div class="mod-name">' + esc(it.name) + '</div>';
    html += '<div class="mod-meta">' + esc(metaOf(it).join(' · ')) + flagsOf(it) + '</div>';
    html += '</div>';
    // pak 的顺序按钮直接放在卡片上，不用先展开（R-3）
    if (it.kind === 'pak') html += orderButtons(it);
    html += '<button class="sw' + (it.enabled ? ' on' : '') + '" data-act="toggle" aria-pressed="' +
      (it.enabled ? 'true' : 'false') + '" aria-label="开关"><i class="sw-t">' +
      (it.enabled ? 'ON' : 'OFF') + '</i></button>';
    html += '</div>';
    html += '</article>';
  });
  host.innerHTML = html;
}

/**
 * pak 卡上的上 / 下移。
 * 顺序是 pak-order.txt 的行序：越靠后优先级越高，所以「下移」= 把它往后放。
 */
function orderButtons(it) {
  var paks = S.paks || [];
  var at = -1;
  for (var i = 0; i < paks.length; i++) if (paks[i].name === (it.raw || {}).name) at = i;
  var upOff = at <= 0 ? ' disabled' : '';
  var downOff = (at < 0 || at >= paks.length - 1) ? ' disabled' : '';
  return '<div class="ord">' +
    '<button class="ord-b" data-act="up" aria-label="上移"' + upOff + '>' +
      '<svg class="ic"><use href="#i-sort-up"/></svg></button>' +
    '<button class="ord-b" data-act="down" aria-label="下移"' + downOff + '>' +
      '<svg class="ic"><use href="#i-sort-down"/></svg></button>' +
    '</div>';
}

/* ============================================================================
   模组详情页（P2-1）
   ========================================================================= */
function findItem(key) {
  var arr = allItems();
  for (var i = 0; i < arr.length; i++) if (arr[i].key === key) return arr[i];
  return null;
}

function renderDetail() {
  var host = $('#detailBody');
  if (!host) return;
  var it = findItem(S.detailKey);
  if (!it) {
    setText('#detailTitle', '找不到这个模组');
    setText('#detailKind', '—');
    host.innerHTML = '<div class="empty"><div class="ep"><b>它可能已经被删掉了</b>' +
      '回模组页刷新一下。</div></div>';
    return;
  }
  var raw = it.raw || {};
  setText('#detailTitle', it.name);
  setText('#detailKind', tagOf(it.kind));
  var kindEl = $('#detailKind');
  if (kindEl) kindEl.className = 'det-kind ' + it.kind;

  var h = '';

  // ---- 状态条 ----
  h += '<section class="plate det-state">';
  h += '<div class="state-tiles">';
  h += tile('灯', it.enabled ? '亮着' : '熄了', it.enabled ? 'ok' : '');
  h += tile('类型', tagOf(it.kind), '');
  if (raw.quarantined) h += tile('隔离', '是', 'bad');
  if (raw.platformOk === false) h += tile('平台', '不支持 Android', 'bad');
  if (raw.hasNative) h += tile('原生', '含 .so', '');
  if (it.kind === 'pak') h += tile('顺序', '第 ' + ((raw.order || 0) + 1) + ' 位', '');
  h += '</div>';
  var detail = raw.statusDetail || '';
  if (detail) h += '<p class="det-hint">' + esc(detail) + '</p>';
  h += '</section>';

  // ---- 说明 ----
  if (raw.description) {
    h += '<section class="plate"><header class="plate-h">' +
      '<span class="ph-k" data-pix="ABOUT"></span><b>说明</b></header>' +
      '<p class="desc">' + esc(raw.description) + '</p></section>';
  }

  // ---- 元信息 ----
  h += '<section class="plate"><header class="plate-h">' +
    '<span class="ph-k" data-pix="META"></span><b>信息</b></header><dl class="kv">';
  if (it.kind === 'pak') {
    h += '<dt>文件</dt><dd class="small">' + esc(raw.name || '') + '</dd>';
    h += '<dt>大小</dt><dd>' + esc(fmtBytes(it.size)) + '</dd>';
    if (raw.fileCount) h += '<dt>内容</dt><dd>' + raw.fileCount + ' 个文件 · pak v' + esc(raw.pakVersion || '?') + '</dd>';
    if (raw.indexSize) h += '<dt>索引</dt><dd>' + esc(fmtBytes(raw.indexSize)) + '</dd>';
    h += '<dt>加密</dt><dd>' + (raw.encrypted ? '索引加密（读不了文件列表）' : '没加密') + '</dd>';
    h += '<dt>顺序</dt><dd>第 ' + ((raw.order || 0) + 1) + ' 位 · 越靠后优先级越高</dd>';
  } else {
    h += '<dt>ID</dt><dd class="small">' + esc(raw.id) + '</dd>';
    if (raw.file) h += '<dt>文件</dt><dd class="small">' + esc(raw.file) + '</dd>';
    h += '<dt>版本</dt><dd>' + esc(raw.version || '?') + (raw.author ? ' · ' + esc(raw.author) : '') + '</dd>';
    h += '<dt>大小</dt><dd>' + esc(fmtBytes(it.size)) + '</dd>';
    if (raw.mtime) h += '<dt>装入</dt><dd>' + esc(fmtTime(raw.mtime)) + '</dd>';
    if (raw.depends && raw.depends.length) h += '<dt>依赖</dt><dd class="small">' + esc(raw.depends.join(', ')) + '</dd>';
    if (raw.permissions && raw.permissions.length) h += '<dt>权限</dt><dd class="small">' + esc(raw.permissions.join(', ')) + '</dd>';
  }
  h += '</dl></section>';

  // ---- 包里的 pak（P1-3） ----
  if (it.kind !== 'pak' && Number(raw.pakCount) > 0) {
    h += '<section class="plate"><header class="plate-h">' +
      '<span class="ph-k" data-pix="PAKS"></span><b>包含 ' + raw.pakCount + ' 个 pak</b></header>' +
      '<div class="rows">';
    (raw.paks || []).forEach(function (name) {
      h += '<div class="row"><span class="row-i"><svg class="ic"><use href="#i-cards"/></svg></span>' +
        '<span class="row-t"><b class="mono">' + esc(name) + '</b></span></div>';
    });
    h += '</div><p class="det-hint">' +
      esc(raw.pakNote || '更新这个模组会覆盖同名 pak；装好后按这里的名字在 kmod/paks 里挂载。') +
      '</p></section>';
  }

  // ---- pak 的校验 / 冲突 ----
  if (it.kind === 'pak') {
    var v = (S.verify && S.verify.name === raw.name) ? S.verify.data : null;
    h += '<section class="plate"><header class="plate-h">' +
      '<span class="ph-k" data-pix="CHECK"></span><b>校验</b>' +
      '<span class="ph-r' + (raw.indexHashOk === false ? ' warn' : '') + '">' +
      (raw.indexHashOk === false ? '索引不一致' : (raw.indexHashOk ? '索引一致' : '没校验')) +
      '</span></header><div class="rows">';
    h += vrow('索引哈希', raw.indexHashOk === false ? '不一致（文件可能坏了）' : (raw.indexHashOk ? '一致' : '—'),
      raw.indexHashOk === false);
    if (v) {
      h += vrow('逐文件哈希', v.fileHashChecked
        ? (v.fileHashOk ? ('全部通过（' + v.fileHashCount + ' 个文件）')
                        : ('有 ' + (v.mismatch || []).length + ' 个文件对不上'))
        : '没做（' + (v.note || '格式不认识') + '）',
        v.fileHashChecked && !v.fileHashOk);
      if (v.fileHashChecked) h += vrow('抽查文件', String(v.fileHashCount || 0), false);
      if (v.note) h += vrow('说明', v.note, false);
      if (v.mismatch && v.mismatch.length) {
        h += '<div class="mismatch"><b>对不上的文件</b><ul>';
        v.mismatch.forEach(function (n) { h += '<li>' + esc(n) + '</li>'; });
        h += '</ul></div>';
      }
    }
    h += '</div>';
    h += '<div class="acts">' +
      '<button class="btn sm" data-act="verify"><svg class="ic"><use href="#i-shield"/></svg>' +
      (v ? '再校验一次' : '深度校验') + '</button>' +
      (Number(raw.conflictCount) > 0
        ? '<button class="btn sm" data-act="conflicts"><svg class="ic"><use href="#i-warn"/></svg>冲突 ' + raw.conflictCount + '</button>'
        : '') +
      '</div></section>';

    if (Number(raw.conflictCount) > 0) {
      h += '<section class="plate"><header class="plate-h">' +
        '<span class="ph-k" data-pix="CONFLICT"></span><b>撞了同一个资源</b></header>' +
        '<p class="det-hint">和 ' + esc((raw.conflicts || []).join('、')) +
        ' 改了同一批资源路径。点「冲突」看具体是哪些。</p></section>';
    }
    if (raw.pakError) {
      h += '<section class="plate"><header class="plate-h">' +
        '<span class="ph-k" data-pix="ERROR"></span><b>解析问题</b></header>' +
        '<p class="det-hint bad">' + esc(raw.pakError) + '</p></section>';
    }
  }

  // ---- 操作 ----
  h += '<div class="det-acts">';
  h += '<button class="btn amber" data-act="toggle">' + (it.enabled ? '熄灯' : '点亮') + '</button>';
  if (it.kind === 'pak') {
    h += '<button class="btn" data-act="up">上移</button>';
    h += '<button class="btn" data-act="down">下移</button>';
  } else {
    if (raw.hasSettings) h += '<button class="btn" data-act="settings"><svg class="ic"><use href="#i-sliders"/></svg>设置项</button>';
    if (raw.quarantined) h += '<button class="btn" data-act="unquarantine"><svg class="ic"><use href="#i-shield"/></svg>解除隔离</button>';
    h += '<button class="btn" data-act="reload"><svg class="ic"><use href="#i-refresh"/></svg>重载</button>';
  }
  h += '<button class="btn danger" data-act="delete"><svg class="ic"><use href="#i-trash"/></svg>删除</button>';
  h += '</div>';

  host.innerHTML = h;
  renderPix(host);
}

function tile(k, v, cls) {
  return '<div class="tile ' + (cls || '') + '"><i>' + esc(k) + '</i><b>' + esc(v) + '</b></div>';
}

function vrow(k, v, bad) {
  return '<div class="row"><span class="row-t"><b>' + esc(k) + '</b></span>' +
    '<span class="row-v' + (bad ? ' warn' : '') + '" title="' + esc(v) + '">' + esc(v) + '</span></div>';
}

function fmtTime(ms) {
  try {
    var d = new Date(Number(ms));
    if (isNaN(d.getTime())) return '—';
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) +
      ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes());
  } catch (e) { return '—'; }
}

function toggleOpen(key) { openDetail(key); }

function paintCard(key, enabled) {
  var card = null;
  $$('#modList .mod').forEach(function (c) {
    if (c.getAttribute('data-key') === key) card = c;
  });
  if (!card) return;
  card.classList.toggle('on', enabled);
  card.classList.toggle('off', !enabled);
  var sw = card.querySelector('.sw');
  if (sw) {
    sw.classList.toggle('on', enabled);
    sw.setAttribute('aria-pressed', enabled ? 'true' : 'false');
    var t = sw.querySelector('.sw-t');
    if (t) t.textContent = enabled ? 'ON' : 'OFF';
  }
}

function onModAction(key, act) {
  if (act === 'install') { bridge('kmodInstall'); return; }
  if (act === 'open') { openDetail(key); return; }
  var it = key ? findItem(key) : null;
  if (!it) return;
  var raw = it.raw || {};

  if (act === 'toggle') {
    var now = !it.enabled;
    if (it.kind === 'pak') {
      for (var i = 0; i < S.paks.length; i++) if (S.paks[i].name === raw.name) S.paks[i].enabled = now;
    } else {
      for (var j = 0; j < S.mods.length; j++) if (S.mods[j].id === raw.id) S.mods[j].enabled = now;
    }
    // 开关只改这张卡，不重排列表（R-1：卡片不能换位置）
    paintCard(key, now);
    updateCounts();
    if (S.tab === 'detail') renderDetail();
    if (S.filter === 'on' || S.filter === 'off') renderMods();   // 当前筛选下这张卡该消失
    if (it.kind === 'pak') bridge('setPakEnabled', raw.name, now);
    else bridge('kmodToggle', raw.id, now);
    dbg('toggle ' + key + ' -> ' + now);
    return;
  }
  if (act === 'delete') {
    if (it.kind === 'pak') {
      if (confirm('删掉 pak「' + it.name + '」？')) { bridge('deletePak', raw.name); closeDetail(); }
    } else if (confirm('删掉模组「' + it.name + '」？\n它的数据会一起删除。')) {
      bridge('kmodDelete', raw.id, true);
      closeDetail();
    }
    return;
  }
  if (act === 'settings') {
    openSheet(it.name, '正在读取设置…');
    bridge('kmodSettings', raw.id);
    return;
  }
  if (act === 'unquarantine') { bridge('kmodUnquarantine', 'mod', raw.id); return; }
  if (act === 'up' || act === 'down') {
    movePak(raw.name, act === 'up' ? -1 : 1);
    if (S.tab === 'detail') renderDetail();
    return;
  }
  if (act === 'verify') {
    S.verify = { name: raw.name, data: null };
    toast('正在逐文件校验…（大包要一会儿）');
    bridge('kmodVerifyPak', raw.name);
    return;
  }
  if (act === 'conflicts') { openConflicts(raw); return; }
  if (act === 'reload') { bridge('kmodReload', raw.id || ''); return; }
}

/** 冲突下钻：卡片 / 详情里点「冲突」，把撞在一起的具体资源路径摊开 */
function openConflicts(raw) {
  var names = (raw.conflicts || []);
  var paths = (raw.conflictPaths || []);
  var h = '<div class="pf"><p class="pf-d">' +
    '和 ' + esc(names.join('、') || '（未知）') + ' 改了同一批资源路径。' +
    'pak 越靠后优先级越高，两张卡都在时以后挂载的那张为准。</p></div>';
  h += '<div class="pf"><div class="pf-h"><b>撞在一起的路径</b><span>' +
    (raw.conflictCount || paths.length) + ' 条</span></div>';
  if (!paths.length) {
    h += '<p class="pf-d">索引里没留下完整路径（只算了哈希），换「深度校验」也看不到更多。</p>';
  } else {
    h += '<ul class="pathlist">';
    paths.forEach(function (p) { h += '<li>' + esc(p) + '</li>'; });
    h += '</ul>';
    if ((raw.conflictCount || 0) > paths.length) {
      h += '<p class="pf-d">只显示前 ' + paths.length + ' 条，一共 ' + raw.conflictCount + ' 条。</p>';
    }
  }
  h += '</div>';
  var card = $('#sheetCard');
  setText('#sheetTitle', '资源冲突');
  if (card) card.innerHTML = h + '<div class="sheet-acts"><button class="pbtn solid" data-close="1">知道了</button></div>';
  $('#sheet').classList.add('on');
}

function movePak(name, delta) {
  var paks = S.paks.slice();
  var i = -1, k;
  for (k = 0; k < paks.length; k++) if (paks[k].name === name) i = k;
  if (i < 0) return;
  var j = i + delta;
  if (j < 0 || j >= paks.length) return;
  var tmp = paks[i]; paks[i] = paks[j]; paks[j] = tmp;
  paks.forEach(function (p, idx) { p.order = idx; });
  S.paks = paks;
  renderMods();
  bridge('setPakOrder', JSON.stringify(paks.map(function (p) { return p.name; })));
}

/* ============================================================================
   Java → JS 回调
   ========================================================================= */
function kmodOnList(json) {
  var d = parse(json, null);
  if (!d) return;
  if (d.ok === false) { toast('读取模组失败: ' + (d.error || '')); return; }

  S.mods = d.mods || [];
  S.paks = d.paks || [];
  if (d.kmodVersion) S.kmodVersion = d.kmodVersion;
  if (d.gameVersion) S.gameVersion = d.gameVersion;

  var total = totalCount();

  setText('#modsCount', total);
  setText('#aboutVer', (S.rardsVersion ? 'V' + S.rardsVersion + ' · ' : '') + (S.appVersion || '—'));
  setText('#aboutGame', S.gameVersion || '—');
  setText('#kmodVersion', S.kmodVersion || '—');
  setText('#gameVersion', S.gameVersion || '—');
  setText('#changelogVer', changelogLatest());
  radsRender();

  renderMods();
  // 详情页开着的时候（比如刚装完 / 刚重载）跟着刷新；模组没了就退回列表
  if (S.tab === 'detail') {
    if (findItem(S.detailKey)) renderDetail();
    else closeDetail();
  }
  if (S.tab === 'discover') renderDiscover();
}

function kmodOnStatus(json) {
  var d = parse(json, {});
  if (d.ok === false) return;
  S.status = d;
  if (d.kmodVersion) S.kmodVersion = d.kmodVersion;
  if (d.gameVersion) S.gameVersion = d.gameVersion;
  if (d.modsDir) setText('#modsPath', d.modsDir);

  var safe = !!d.safe;
  var q = d.quarantine || [];

  setText('#safeState', safe ? '开' : '关');
  var safeEl = $('#safeState');
  if (safeEl) { safeEl.classList.toggle('warn', safe); safeEl.classList.toggle('on', !safe); }
  setText('#quarantState', q.length ? (q.length + ' 条') : '无');
  var qEl = $('#quarantState');
  if (qEl) qEl.classList.toggle('warn', q.length > 0);

  setText('#stPhase', PHASE[d.phase] || d.phase || '—');
  setText('#stCrash', d.crashes == null ? 0 : d.crashes);
  setText('#stSafe', safe ? '开' : '关');
  setText('#stQuar', q.length ? (q.length + ' 条') : '无');
  var stCrash = $('#stCrash');
  if (stCrash) stCrash.parentNode.classList.toggle('warn', Number(d.crashes || 0) > 0);
  var stSafe = $('#stSafe');
  if (stSafe) stSafe.parentNode.classList.toggle('warn', safe);
  var stQuar = $('#stQuar');
  if (stQuar) stQuar.parentNode.classList.toggle('warn', q.length > 0);

  setText('#stateHint', 'kmod ' + (S.kmodVersion || '—'));
  setText('#aboutGame', d.gameVersion || S.gameVersion || '—');
  setText('#kmodVersion', S.kmodVersion || '—');
  setText('#gameVersion', d.gameVersion || S.gameVersion || '—');

  var rows = '';
  rows += srow('加载器', S.kmodVersion || '—');
  rows += srow('游戏', d.gameVersion || S.gameVersion || '—');
  rows += srow('阶段', d.phase || '—');
  rows += srow('连续异常', String(d.crashes == null ? 0 : d.crashes) + ' 次');
  rows += srow('日志', fmtBytes(d.logSize || 0));
  if (d.modsDir) rows += srow('目录', d.modsDir, true);
  var host = $('#statusRows');
  if (host) host.innerHTML = rows;
}

function srow(k, v, path) {
  if (path) {
    return '<div class="row"><span class="row-t"><b>' + esc(k) + '</b><i class="path">' +
      esc(v) + '</i></span></div>';
  }
  return '<div class="row"><span class="row-t"><b>' + esc(k) + '</b></span>' +
    '<span class="row-v" title="' + esc(v) + '">' + esc(v) + '</span></div>';
}

/* 日志着色：时间戳压暗，E/W/I 上色 */
function renderLogText(text) {
  var raw = String(text == null ? '' : text).replace(/\r/g, '').replace(/\s+$/, '');
  if (!raw) return '<span class="lq">（日志是空的）</span>';
  return raw.split('\n').map(function (line) {
    var ts = '', rest = line;
    var m = /^(\[[^\]]{2,32}\]|\d{2}:\d{2}:\d{2}(?:[.,]\d+)?)\s?/.exec(line);
    if (m) { ts = m[1]; rest = line.slice(m[0].length); }
    rest = esc(rest)
      .replace(/\bE\//g, '<span class="le">E/</span>')
      .replace(/\bW\//g, '<span class="lw">W/</span>')
      .replace(/\bI\//g, '<span class="li">I/</span>');
    return (ts ? '<span class="lt">' + esc(ts) + '</span> ' : '') + rest;
  }).join('\n');
}

function kmodOnLog(text) {
  var box = $('#logBox');
  if (!box) return;
  var raw = typeof text === 'string' ? text : '';
  box.innerHTML = renderLogText(raw);
  box.scrollTop = box.scrollHeight;
  var n = raw ? raw.replace(/\s+$/, '').split('\n').length : 0;
  setText('#logCount', n ? (n + ' 行') : '0 行');
}

function kmodOnCrash(json) {
  var d = parse(json, {});
  if (d.ok === false) return;
  S.crash = d;

  if (!d.severity || d.severity === 'none') {
    var box = $('#crashBox');
    if (box) box.innerHTML = '';
    return;
  }

  renderCrashCard(d);
  showCrashError(d);
}

function renderCrashCard(d) {
  var box = $('#crashBox');
  if (!box) return;
  var acts = '';
  if (d.activity) acts += '<button class="pbtn warn" data-crash="unq">解除隔离</button>';
  if (d.safe) acts += '<button class="pbtn" data-crash="safe">退出安全模式</button>';
  acts += '<button class="pbtn" data-crash="log">看日志</button>';
  box.innerHTML = '<div class="crash-card paper">' +
    '<div class="ct"><span class="stamp">CRASH</span><h3>上次异常退出</h3></div>' +
    '<p class="cause">' + esc(d.cause || '原因不明') + '</p>' +
    '<div class="cacts">' + acts + '</div></div>';
}

function showCrashError(d) {
  if (!d || !d.severity || d.severity === 'none') return;
  if ($('#welcome').classList.contains('on')) return;
  if (S.suppressCrashModal) return;
  var lines = String(d.log || '').replace(/\r/g, '').trim().split('\n');
  showError('上次启动异常退出', d.cause || '原因不明', lines.slice(-12).join('\n'),
    d.advice || '', { ack: true, activity: d.activity || '', safe: !!d.safe, stamp: 'CRASH' });
}

function kmodOnCrashAcked(json) {
  var d = parse(json, {});
  if (d.ok) toast('记下了，这次不再提示');
  bridge('kmodCrash');
}
function kmodOnSafeCleared(json) {
  var d = parse(json, {});
  toast(d.ok ? '已退出安全模式' : '操作失败');
  bridge('kmodStatus'); bridge('kmodCrash'); bridge('kmodList');
}
function kmodOnUnquarantined(json) {
  var d = parse(json, {});
  toast(d.ok ? '已解除隔离' : '操作失败');
  bridge('kmodList'); bridge('kmodCrash'); bridge('kmodStatus');
}

/* 从游戏回到启动器（Java 在 onResume 里发）。
   拆进程以后启动器一直活着，游戏那边结束（正常退出或闪退）系统会把我们切回来；
   这里只重新拉一遍列表 / 状态 / 崩溃记录。
   崩溃卡是现成的：kmodOnCrash 发现 severity != none 就弹「上次启动异常退出」，
   所以「闪退 → 秒回启动器 → 弹崩溃卡」整条链不用再写新逻辑。 */
function kmodOnLauncherResume(json) {
  S.resumeCount = (S.resumeCount || 0) + 1;
  dbg('回到启动器 #' + S.resumeCount);
  bridge('kmodList');
  bridge('kmodStatus');
  bridge('kmodCrash');
  if (S.tab === 'logs') bridge('kmodLog', 200);
}

function kmodOnToggled(json) {
  var d = parse(json, {});
  if (d.ok === false) toast('切换失败: ' + (d.error || ''));
  bridge('kmodList');
}
function kmodOnDeleted(json) {
  var d = parse(json, {});
  toast(d.ok ? '已删除' : ('删除失败: ' + (d.error || '')));
  bridge('kmodList'); bridge('kmodStatus');
}
function kmodOnInstalled(json) {
  var d = parse(json, {});
  if (d.cancelled) { bridge('kmodList'); return; }
  if (d.ok === false) { showError('安装失败', d.error || '未知错误', '', ''); return; }

  if (d.kind === 'xip') {
    // 整合包：一个 .xip 里装了好几个 pak
    var names = (d.names || []).join('、');
    dbg('整合包内容: ' + names);
    toast('整合包装好了：' + (d.count || 0) + ' 个 pak');
    if (d.failed && d.failed.length) {
      showError('有的 pak 没装上', (d.failed || []).join('\n'), '', '其余已安装，可以到模组页看看顺序。');
    }
  } else if (d.warning) {
    // pak 尾部校验没过但还是装进去了：说清楚，不然游戏里挂不上会莫名其妙
    dbg('安装警告: ' + d.warning);
    toast('装上了，但尾部校验没过');
  } else {
    toast('装好了：' + (d.name || d.id || ''));
  }
  bridge('kmodList'); bridge('kmodStatus');
}
function kmodOnPakChanged(json) {
  var d = parse(json, {});
  if (d.ok === false) toast('操作失败: ' + (d.error || ''));
  bridge('kmodList');
}
function kmodOnPakOrdered(json) {
  var d = parse(json, {});
  if (d.ok === false) toast('保存顺序失败: ' + (d.error || ''));
}
function kmodOnPakDeleted(json) {
  var d = parse(json, {});
  toast(d.ok ? '已删除' : ('删除失败: ' + (d.error || '')));
  bridge('kmodList'); bridge('kmodStatus');
}

/* ============================================================================
   深度校验（P1-2）
   ========================================================================= */
function kmodOnVerify(json) {
  var d = parse(json, {});
  if (d.ok === false) {
    toast('校验失败：' + (d.error || ''));
    S.verify = null;
    dbg('verify 失败: ' + (d.error || ''));
    return;
  }
  S.verify = { name: d.name, data: d };
  var good = d.indexHashOk && d.fileHashOk !== false;
  toast(good ? '校验通过' : '校验发现问题');
  if (S.tab === 'detail') renderDetail();
}

/* ============================================================================
   重载（P1-4）
   ----------------------------------------------------------------------------
   kmod 的 reload_mod 是游戏进程里的 Lua API，启动器跨进程调不到；
   这个按钮只是把「去哪儿重载」说清楚，不假装能远程点一下。
   ========================================================================= */
function kmodOnReload(json) {
  var d = parse(json, {});
  toast(d.message || '要在游戏内重载');
  if (d.hint) dbg(d.hint);
}

/* ============================================================================
   发现（P1-5）：读 kmod-index，下载 + 校验 + 安装
   ========================================================================= */
function loadCatalog(fresh) {
  if (S.catalogBusy) return;
  S.catalogBusy = true;
  setDiscoverState('正在拉索引…');
  bridge('kmodCatalog', !!fresh);
}

function setDiscoverState(text) {
  setText('#discoverState', text);
}

function kmodOnCatalog(json) {
  S.catalogBusy = false;
  var d = parse(json, null);
  if (!d || d.ok === false) {
    S.catalogError = (d && d.error) || '读不到索引';
    setDiscoverState('拉不到索引：' + S.catalogError);
    toast('发现页拉不到索引');
    return;
  }
  S.catalog = d;
  S.catalogAt = Date.now();
  var errs = d.errors || [];
  setDiscoverState('模组索引 ' + (d.count || (d.mods || []).length) + ' 个' +
    (errs.length ? '（部分索引失败：' + errs.join('；') + '）' : '') +
    ' · 只装 https + 带 sha256 的包');
  renderDiscover();
}

function filteredCatalog() {
  var mods = (S.catalog && S.catalog.mods) || [];
  var q = String(S.discoverQuery || '').trim().toLowerCase();
  return mods.filter(function (m) {
    if (!q) return true;
    return String(m.id + ' ' + m.name + ' ' + (m.author || '') + ' ' + (m.description || ''))
      .toLowerCase().indexOf(q) >= 0;
  });
}

/** 一条索引版本：优先 Android、带 sha256 的那些 */
function versionsOf(m) {
  return (m.versions || []).filter(function (v) {
    var plats = v.platforms || [];
    return (!plats.length || plats.indexOf('Android') >= 0) && v.sha256 && v.url;
  });
}

function installedOf(id) {
  for (var i = 0; i < S.mods.length; i++) if (S.mods[i].id === id) return S.mods[i];
  return null;
}

/** 简单版本比较：a>b 返回正数（和 KmodStore.compareVersion 一致，缺的段补 0） */
function verCmp(a, b) {
  var pa = String(a || '0').split('.'), pb = String(b || '0').split('.');
  var n = Math.max(pa.length, pb.length);
  for (var i = 0; i < n; i++) {
    var va = parseInt(pa[i] || '0', 10) || 0, vb = parseInt(pb[i] || '0', 10) || 0;
    if (va !== vb) return va < vb ? -1 : 1;
  }
  return 0;
}

function renderDiscover() {
  var host = $('#discoverList');
  if (!host) return;
  if (!S.catalog) {
    setText('#discCount', 0);
    host.innerHTML = '<div class="empty"><img class="empty-pet" src="niko/pet.png" alt="">' +
      '<span class="empty-k" data-pix="NO SIGNAL"></span>' +
      '<div class="ep"><b>还没连上索引</b>点刷新再拉一次，或者确认网络通。</div></div>';
    renderPix(host);
    return;
  }
  var list = filteredCatalog();
  setText('#discCount', list.length);
  if (!list.length) {
    host.innerHTML = '<div class="empty"><div class="ep"><b>没有匹配的模组</b>' +
      '换个词搜搜，或者清掉搜索框。</div></div>';
    return;
  }
  var html = '';
  list.forEach(function (m) {
    var vs = versionsOf(m);
    var latest = vs[0] || {};
    var have = installedOf(m.id);
    var enabled = have && have.enabled;
    var upToDate = !!(have && latest.version &&
      verCmp(String(have.version || '0'), String(latest.version)) >= 0);
    html += '<article class="mod disc" data-id="' + esc(m.id) + '">';
    html += '<div class="mod-row">';
    html += '<div class="kind lua"><span>IDX</span></div>';
    html += '<div class="mod-main">';
    html += '<div class="mod-name">' + esc(m.name || m.id) + '</div>';
    html += '<div class="mod-meta">' + esc([
      'v' + (latest.version || '?'),
      m.author || '未知作者',
      latest.size ? fmtBytes(latest.size) : '',
      latest.native ? '原生' : '脚本',
      latest.downloads ? latest.downloads + ' 次下载' : ''
    ].filter(Boolean).join(' · ')) + '</div>';
    html += '</div>';
    html += '<div class="disc-acts">';
    if (upToDate) {
      html += '<span class="disc-badge on">' + (enabled ? '已装 · 亮' : '已装 · 最新') + '</span>';
    } else if (have) {
      html += '<span class="disc-badge">' + (enabled ? '已装 · 亮' : '已装') + '</span>';
      html += '<button class="btn sm amber" data-cact="install" data-id="' + esc(m.id) +
        '" data-ver="' + esc(latest.version || '') + '">更新</button>';
    } else {
      html += '<button class="btn sm amber" data-cact="install" data-id="' + esc(m.id) +
        '" data-ver="' + esc(latest.version || '') + '">安装</button>';
    }
    if (!vs.length) html += '<span class="disc-badge">没有 Android 版本</span>';
    html += '</div>';
    html += '</div>';
    if (m.description) html += '<div class="desc">' + esc(m.description) + '</div>';
    html += '</article>';
  });
  host.innerHTML = html;
}

function catalogInstall(id, version, btn) {
  if (!id) return;
  var dlg = '从索引装「' + id + '」' + (version ? ' v' + version : '') +
    '？\n下载完会先对 sha256，不对就不装。';
  if (!confirm(dlg)) return;
  if (btn) { btn.disabled = true; btn.textContent = '下载中…'; }
  toast('开始下载 ' + id + '…');
  bridge('kmodCatalogInstall', id, version || '');
}

function catalogOnProgress(percent, phase) {
  setDiscoverState((phase || '下载') + (percent >= 0 ? ' ' + percent + '%' : '') + '…');
}

function kmodOnCatalogInstalled(json) {
  var d = parse(json, {});
  setDiscoverState('就绪 · 点右上刷新可以重新拉索引');
  if (d.ok === false) {
    toast('安装失败：' + (d.error || ''));
    showError('模组装不上', d.error || '未知错误', '', '');
    renderDiscover();
    return;
  }
  toast('装好了：' + (d.name || d.id || ''));
  bridge('kmodList'); bridge('kmodStatus');
  renderDiscover();
}

/* ============================================================================
   游戏本体的端内更新（P0-3）
   ========================================================================= */
function updateAppend(line) {
  var el = $('#updLog');
  if (!el) return;
  var text = String(el.textContent || '');
  var lines = text ? text.split('\n') : [];
  lines.push('[' + new Date().toTimeString().slice(0, 8) + '] ' + line);
  if (lines.length > 80) lines = lines.slice(lines.length - 80);
  el.textContent = lines.join('\n');
  el.scrollTop = el.scrollHeight;
}

function renderUpdate() {
  var u = S.update || {};
  setText('#updLocal', (u.localVersion || S.gameVersion || '—') +
    (u.localCode ? ' (' + u.localCode + ')' : ''));
  setText('#updRemote', u.remoteVersion ? (u.remoteVersion + ' (' + (u.remoteCode || '?') + ')') : '还没查');
  setText('#updFree', u.free == null ? '—' : fmtBytes(u.free));
  setText('#updKeyState', u.hasKey === false ? '没有签名钥匙' : (u.hasKey ? 'testkey 就绪' : '—'));
  var keyEl = $('#updKeyState');
  if (keyEl) keyEl.classList.toggle('warn', u.hasKey === false);
  var bar = $('#updBar');
  if (bar) bar.style.width = Math.max(0, Math.min(100, Number(u.percent || 0))) + '%';
  setText('#updPhase', u.phase || '还没开始');
  setText('#updDetail', u.detail || '官方包 → 改清单 → 换名字 / 图标 → 重签 → 安装。全程不用电脑。');
  var start = $('#updStart');
  if (start) {
    start.disabled = !!u.busy || u.hasKey === false;
    start.textContent = u.busy ? '正在处理…' : (u.remoteVersion && u.remoteVersion !== u.localVersion
      ? '下载并注入 ' + u.remoteVersion : '下载并注入');
  }
  setText('#gameVersion', u.localVersion || S.gameVersion || '—');
}

function updateCheck() {
  setText('#updPhase', '检查中');
  updateAppend('去官方站读版本（只下 3 小段）');
  bridge('kmodUpdateCheck');
}

/** 设置里那一行「游戏更新」：点一下就去问官方，查到有新包自己跳页 */
function checkGameUpdate() {
  setText('#gameVersion', '检查中…');
  updateAppend('去官方站读版本（只下 3 小段）');
  toast('正在查官方版本…');
  bridge('kmodUpdateCheck');
}

function updateRun() {
  var u = S.update || {};
  var remote = u.remoteVersion || '官方最新';
  if (!confirm('下载官方包（约 1.2 GB）→ 注入 → 重签 → 安装？\n' +
    '这一步会把 ' + remote + ' 装到这个包上，模组和 pak 都不动。\n' +
    '需要约 3 GB 空闲空间，可以断点续传。')) return;
  S.update.busy = true;
  S.update.percent = 0;
  renderUpdate();
  updateAppend('开始：下载 → 注入 → 签名 → 安装');
  bridge('kmodUpdateRun');
}

function updateCancel() {
  bridge('kmodUpdateCancel');
  updateAppend('点了取消：下完当前这一块就停');
  toast('已叫停，下一块停下来');
}

function updateClean() {
  if (!confirm('删掉 update/ 里的官方包、临时包和注入产物？')) return;
  bridge('kmodUpdateClear');
  updateAppend('清临时文件');
}

function updateOnStatus(json) {
  var d = parse(json, {});
  if (d.ok === false) { updateAppend('状态读取失败：' + (d.error || '')); return; }
  S.update = {
    dir: d.dir, free: d.free, hasKey: d.hasKey, cert: d.cert,
    localVersion: d.localVersion, localCode: d.localCode,
    tempBytes: d.tempBytes || 0, tempCount: d.tempCount || 0,
    remoteVersion: (S.update || {}).remoteVersion,
    remoteCode: (S.update || {}).remoteCode,
    percent: (S.update || {}).percent || 0,
    phase: (S.update || {}).phase || '还没开始',
    detail: (S.update || {}).detail || '',
    busy: (S.update || {}).busy || false
  };
  renderUpdate();
  renderTemp(d.tempBytes || 0, d.tempCount || 0);
}

/** 「临时文件」那一行：update/ 里留着多少（自更新打好的 1.2 GB 也算） */
function renderTemp(bytes, count) {
  var el = $('#tempSize');
  if (!el) return;
  el.textContent = bytes > 0 ? (fmtBytes(bytes) + ' · ' + count + ' 个') : '无';
  el.classList.toggle('warn', bytes > 512 * 1024 * 1024);
}

function clearTempFiles() {
  var u = S.update || {};
  var tip = u.tempBytes > 0
    ? ('删掉 update/ 里的临时文件（' + fmtBytes(u.tempBytes) + '，' + u.tempCount + ' 个）？\n' +
       '正在下载的断点也会一起删，下次要重下。')
    : 'update/ 里现在是空的。';
  if (u.tempBytes > 0 && !confirm(tip)) return;
  bridge('kmodUpdateClear');
  toast('清掉了');
}

function updateOnProbe(json) {
  var d = parse(json, {});
  if (d.ok === false) {
    setText('#updPhase', '检查失败');
    setText('#gameVersion', S.gameVersion || '—');
    updateAppend('检查失败：' + (d.error || '网络不通'));
    toast('检查不了：' + (d.error || ''));
    return;
  }
  S.update = S.update || {};
  S.update.remoteVersion = d.versionName || '';
  S.update.remoteCode = d.versionCode || 0;
  S.update.remoteSize = d.size || 0;
  S.update.remoteEtag = d.etag || '';
  setText('#updPhase', d.versionName && d.versionName !== S.update.localVersion ? '有新包' : '已是最新');
  updateAppend('官方 ' + (d.versionName || '?') + '（' + fmtBytes(d.size || 0) + '）' +
    '，本机 ' + (S.update.localVersion || '?'));
  renderUpdate();
  if (!d.versionName) return;
  if (d.versionName === S.update.localVersion) {
    setText('#gameVersion', d.versionName + ' · 已最新');
    toast('官方还是 ' + d.versionName + '，不用更新');
  } else {
    setText('#gameVersion', d.versionName + ' · 有新包');
    toast('官方出新包 ' + d.versionName + '，去更新页');
    go('update');
  }
}

function updateOnProgress(percent, phase, detail) {
  S.update = S.update || {};
  S.update.percent = percent < 0 ? (S.update.percent || 0) : percent;
  S.update.phase = phase || S.update.phase;
  S.update.detail = detail || '';
  if (detail && S.lastUpdDetail !== detail) {
    S.lastUpdDetail = detail;
    updateAppend((phase || '') + '：' + detail);
  }
  renderUpdate();
}

function updateOnStage(phase, detail) {
  S.update = S.update || {};
  S.update.phase = phase || S.update.phase;
  S.update.detail = detail || '';
  updateAppend((phase || '') + '：' + (detail || ''));
  renderUpdate();
}

function updateOnInstalled(json) {
  var d = parse(json, {});
  S.update = S.update || {};
  S.update.busy = false;
  S.update.percent = 100;
  if (d.ok === false) {
    S.update.phase = '安装失败';
    updateAppend('安装失败：' + (d.error || ''));
    renderUpdate();
    toast('安装失败：' + (d.error || ''));
    // 同样的 ROM 坑：会话被系统安装器拒了，就换成「交给系统安装界面」
    if (d.status != null && d.status !== 0) bridge('openInstallerFallback');
    return;
  }
  S.update.phase = '已交给系统安装器';
  S.update.detail = d.message || '在系统弹窗里点安装即可';
  updateAppend('已交给系统安装器：' + (d.message || ''));
  renderUpdate();
  toast(d.message || '已交给系统安装器');
}

function updateOnError(json) {
  var d = parse(json, {});
  S.update = S.update || {};
  S.update.busy = false;
  S.update.phase = '出错了';
  S.update.detail = d.error || '未知错误';
  updateAppend('出错：' + S.update.detail);
  renderUpdate();
  showError('更新失败了', d.error || '未知错误', d.trace || '', d.hint || '原来的包没动，可以再试一次。');
}

/* ============================================================================
   RARDS 本体更新（小包）
   ----------------------------------------------------------------------------
   release 里的 payload.json 写着：小包地址 / sha256 / 要换哪些文件。
   端上的流水线是「下小包 → 用已装的包换文件 → testkey 重签 → 交给系统安装」，
   游戏数据一个字节都不动，所以几 MB 就够（见 RardsSelfUpdate.java）。

   0.6.2 起不再单独占一页：检查更新就是设置里那一行「RARDS 更新」，进度长在同一块
   盘子里。kmod 是内嵌的，所以更新 RARDS 就等于更新 kmod。
   ========================================================================= */
var RADS_AUTO_MS = 2 * 3600 * 1000;   // 被动检查：每次开应用查一次，之后每 2 小时一次

function radsAppend(line) {
  var el = $('#radsLog');
  if (!el) return;
  var t = new Date();
  var stamp = ('0' + t.getHours()).slice(-2) + ':' + ('0' + t.getMinutes()).slice(-2);
  el.textContent += (el.textContent ? '\n' : '') + '[' + stamp + '] ' + line;
  el.scrollTop = el.scrollHeight;
}

function radsRender() {
  var r = S.rads || {};
  var p = r.payload || {};
  var local = r.local || S.rardsVersion || '—';
  var ver = local;
  if (r.checking) ver = '检查中…';
  else if (!r.busy && !r.error && r.hasNew && r.latest) ver = local + ' → ' + r.latest;
  else if (!r.busy && !r.error && r.latest) ver = local + ' · 已最新';
  var verEl = $('#radsVer');
  if (verEl) {
    verEl.textContent = ver;
    verEl.classList.toggle('on', !!(r.hasNew && !r.busy && !r.error));
    verEl.classList.toggle('warn', !!(r.error && !r.busy));
    // 小包大小这类细节放进 title：这一行本来就窄，写出来会被截断
    verEl.setAttribute('title', p.ok
      ? ('小包 ' + fmtBytes(p.zipSize || 0) + ' · ' + (p.fileCount || 0) + ' 个文件')
      : '');
  }
  var state = '—';
  if (r.busy) state = r.phase || '进行中';
  else if (r.checking) state = '检查中';
  else if (r.error) state = '查不到';
  else if (r.state) state = r.state;          // 安装失败 / 已交给系统安装器
  else if (r.hasNew) state = '有新版本';
  else if (r.latest) state = '已是最新';
  setText('#radsState', state);
  var stateEl = $('#radsState');
  if (stateEl) stateEl.classList.toggle('warn', !!(r.error && !r.busy));

  // 进度块：跑起来 / 出过错才露头；查一次是干净的就收回去
  var box = $('#radsProg');
  if (box) box.hidden = !(r.busy || r.prog);
  var bar = $('#radsBar');
  if (bar) bar.style.width = Math.max(0, Math.min(100, Number(r.percent || 0))) + '%';
  setText('#radsDetail', r.detail ||
    '只下几 MB 的差量包：换掉已装包里的 dex / 界面 / 资源，再重签安装。游戏数据一个字节都不动。');
  var stop = $('#radsStop');
  if (stop) stop.disabled = !r.busy;
}

function radsCheck(manual) {
  var r = S.rads = S.rads || {};
  if (r.busy || r.checking) return;
  r.checking = true;
  r.error = '';
  r.prog = false;
  if (manual) {
    toast('正在检查…');
    radsAppend('检查发布源');
  }
  radsRender();
  if (!bridge('radsCheck', !!manual)) {
    r.checking = false;
    r.error = '这个包没有接发布源（浏览器里预览也没有）';
    radsRender();
  }
}

/** quiet=true 时不再确认一次（新版弹窗里点了「现在更新」） */
function radsRun(quiet) {
  var r = S.rads || {};
  var p = r.payload || {};
  if (!r.hasNew) { toast('先点一下「RARDS 更新」查一查'); return; }
  if (!p.ok) {
    toast('这个 release 没带小包，去 release 页下整包');
    bridge('openInBrowser', String(r.url || ''));
    return;
  }
  if (!quiet && !confirm('更新 RARDS ' + (r.local || '') + ' → ' + (r.latest || '') + '？\n' +
    '· 下小包 ' + fmtBytes(p.zipSize || 0) + '（' + (p.fileCount || 0) + ' 个文件）\n' +
    '· 用已装的包换掉这些文件，testkey 重签（中途要 ≈2.6 GB 空闲）\n' +
    '· 游戏数据、模组、pak 都不动；系统会弹一次安装确认')) return;
  r.busy = true;
  r.prog = true;
  r.percent = 0;
  r.phase = '准备';
  r.error = '';
  r.detail = '开始：下载小包 → 换文件 → 签名 → 安装';
  radsAppend('开始更新到 ' + (r.latest || ''));
  radsRender();
  bridge('radsUpdate');
}

function radsStop() {
  bridge('radsCancel');
  radsAppend('点了取消：下载会停下；已经在换文件的话等这一步走完');
  toast('已叫停');
}

function radsOnCheck(json) {
  var d = parse(json, {});
  var r = S.rads = S.rads || {};
  r.checking = false;
  r.phase = '';
  if (d.ok === false) {
    r.error = d.error || '检查失败';
    r.state = '查不到';
    r.detail = r.error;
    radsAppend('检查失败：' + r.error);
    if (d.manual) toast('检查失败：' + r.error);
    radsRender();
    return;
  }
  r.local = d.local || r.local;
  r.source = d.source || '';
  var rel = d.release || {};
  if (!rel.ok) {
    r.error = rel.error || '读不到 release';
    r.state = '查不到';
    r.hasNew = false;
    r.detail = r.error;
    radsAppend('查不到：' + r.error);
    if (d.manual) toast('查不到新版：' + r.error);
    radsRender();
    return;
  }
  r.error = '';
  r.latest = rel.latest || '';
  r.hasNew = !!rel.hasNew;
  r.notes = rel.notes || '';
  r.url = rel.url || '';
  r.payload = rel.payload || {};
  r.state = r.hasNew ? '有新版本' : '已是最新';
  r.percent = 0;
  r.prog = false;
  r.detail = r.hasNew
    ? ('小包 ' + fmtBytes((r.payload || {}).zipSize || 0) + '，换 ' +
       ((r.payload || {}).fileCount || 0) + ' 个文件')
    : '已经是最新的了';
  radsRender();
  if (r.hasNew) {
    radsAppend('发现新版 ' + r.latest + '（本版 ' + (r.local || '?') + '）');
    radsModalOpen();
  } else {
    radsAppend('已是最新：' + (r.latest || r.local || ''));
    if (d.manual) toast('RARDS 已是最新（' + (r.latest || r.local) + '）');
  }
}

function radsOnStage(phase, detail) {
  var r = S.rads = S.rads || {};
  r.busy = true;
  r.prog = true;
  r.phase = phase || r.phase;
  r.detail = detail || r.detail;
  radsAppend((phase || '') + '：' + (detail || ''));
  radsRender();
}

function radsOnProgress(percent, phase, detail) {
  var r = S.rads = S.rads || {};
  r.busy = true;
  r.prog = true;
  r.percent = percent < 0 ? (r.percent || 0) : percent;
  r.phase = phase || r.phase;
  r.detail = detail || r.detail;
  if (detail && r.lastDetail !== detail) {
    r.lastDetail = detail;
    radsAppend((phase || '') + '：' + detail);
  }
  radsRender();
}

function radsOnInstalled(json) {
  var d = parse(json, {});
  var r = S.rads = S.rads || {};
  r.busy = false;
  r.prog = true;
  if (d.ok === false) {
    r.state = '安装失败';
    r.detail = d.error || '安装器没装成';
    radsAppend('安装失败：' + r.detail);
    radsRender();
    // 系统安装器把会话拒了（MIUI 常见：INSTALL_FAILED_ABORTED: User rejected permissions）：
    // 包还在 update/ 里，改用系统安装界面让用户自己点「安装」
    if (d.status != null && d.status !== 0) {
      bridge('openInstallerFallback');
      r.detail = r.detail + '（已改用系统安装界面，请在弹窗里点安装）';
      radsRender();
    }
    showError('RARDS 装不上', r.detail, (d.error || '') + '\nstatus=' + (d.status == null ? '?' : d.status),
      '原来的版本还在。包还在 update/ 里，可以点下面的按钮用系统安装器再装一次。',
      { installer: true });
    return;
  }
  r.percent = 100;
  r.state = '已交给系统安装器';
  r.hasNew = false;
  // 装完这一版就是新版了：先把行里的版本号改成新的，省得重开前显示成「旧版 · 已最新」
  r.local = r.latest || r.local;
  r.detail = d.message || '在系统弹窗里点「安装」即可';
  radsAppend('安装：' + (d.message || ''));
  radsRender();
  toast(d.message || '已交给系统安装器');
}

function radsOnError(json) {
  var d = parse(json, {});
  var r = S.rads = S.rads || {};
  r.busy = false;
  r.prog = true;
  r.state = '出错了';
  r.detail = d.error || '未知错误';
  radsAppend('出错：' + r.detail);
  radsRender();
  showError('RARDS 更新失败', r.detail, d.hint || r.detail, d.hint || '原来的版本没动，可以再试一次。');
}

/* ---- 新版弹窗（只检测，查到了才弹；说明优先用包里那份更新日志） ---- */

function radsModalOpen() {
  var r = S.rads || {};
  if (!r.hasNew) return false;
  var skip = '';
  try { skip = localStorage.getItem('rads.skip') || ''; } catch (e) {}
  if (skip && skip === r.latest) return false;   // 点过「稍后」，这一版不再弹
  var p = r.payload || {};
  setText('#radsModalTitle', 'RARDS ' + (r.latest || '') + ' 可用');
  setText('#radsModalSub', '本版 ' + (r.local || '—') + ' → 新版 ' + (r.latest || '—') +
    (p.zipSize ? ' · 小包 ' + fmtBytes(p.zipSize) : ''));
  var notes = $('#radsModalNotes');
  if (notes) {
    // 更新日志里手写过这一版就用手写的；没有才退回 release 的说明
    notes.textContent = changelogNotes(r.latest) || r.notes || '（这个版本还没写说明）';
  }
  var box = $('#radsModal');
  if (box) box.classList.add('on');
  return true;
}

function radsModalClose() {
  var box = $('#radsModal');
  if (box) box.classList.remove('on');
}

/** 被动检查：每次打开应用查一次，之后每 2 小时一次；点过「稍后」的那版不再弹 */
function radsAutoCheck() {
  if (!window.Android) return;      // 浏览器里预览：没有桥，查了也没用（别把演示数据冲掉）
  setTimeout(function () { radsSoftCheck(); }, 2600);
  setInterval(function () { radsSoftCheck(); }, RADS_AUTO_MS);
}

function radsSoftCheck() {
  if (!window.Android) return;
  var r = S.rads || {};
  if (r.busy || r.checking) return;      // 正在更新 / 正在查，就别插一脚
  var w = $('#welcome');
  if (w && w.classList.contains('on')) {
    // 开屏还开着：让人先看完免责声明再弹更新（4 秒后再看一次）
    setTimeout(radsSoftCheck, 4000);
    return;
  }
  radsCheck(false);
}

/* ============================================================================
   更新日志（P2-3 · 0.6.2 改成手写时间线）
   ----------------------------------------------------------------------------
   内容在 assets/changelog.json：出包时 build-ui.py 会把同一份 JSON 灌到下面
   FALLBACK_CHANGELOG 那个占位里当兜底，好让浏览器预览也看到真数据；
   真机上还是走 readAssetText 读 assets 里那份，两边是同一个文件。
   ========================================================================= */
var FALLBACK_CHANGELOG = /*__CHANGELOG_JSON__*/[];

/** 读一遍更新日志（带缓存）：真机读 assets，浏览器预览用灌进来的那份 */
function changelogList() {
  if (S.changelog && S.changelog.length) return S.changelog;
  var raw = null;
  try { if (window.Android && Android.readAssetText) raw = Android.readAssetText('changelog.json'); } catch (e) {}
  var data = parse(raw, null);
  S.changelog = (data && data.length) ? data : FALLBACK_CHANGELOG;
  return S.changelog;
}

/** 某一版的条目：新版弹窗拿它当说明（手写的比 release 里那段顺眼） */
function changelogOf(version) {
  var want = String(version || '').replace(/^v/i, '').trim();
  if (!want) return null;
  var list = changelogList();
  for (var i = 0; i < list.length; i++) {
    if (String(list[i].version || '').replace(/^v/i, '').trim() === want) return list[i];
  }
  return null;
}

function changelogNotes(version) {
  var rel = changelogOf(version);
  if (!rel) return '';
  var lines = [];
  if (rel.title) lines.push('· ' + rel.title);
  (rel.items || []).forEach(function (it) { lines.push('· ' + it); });
  return lines.join('\n');
}

/** 更新日志里最新的那一版（设置里「更新日志」那一行显示它） */
function changelogLatest() {
  var list = changelogList();
  for (var i = 0; i < list.length; i++) {
    if (list[i].version) return 'V' + list[i].version;
  }
  return '—';
}

/** 2026-12-06 → 12月6日；早期横屏版本来就写「4月5日」，原样留着 */
function changelogDate(text) {
  var m = String(text || '').match(/^(\d{4})-(\d{2})-(\d{2})$/);
  if (!m) return String(text || '');
  return Number(m[2]) + '月' + Number(m[3]) + '日';
}

function loadChangelog() {
  var host = $('#changelogList');
  if (!host) return;
  S.changelog = changelogList();
  renderChangelog();
}

function renderChangelog() {
  var host = $('#changelogList');
  if (!host) return;
  var list = S.changelog || changelogList();
  var html = '';
  list.forEach(function (rel, idx) {
    if (rel.section) {
      html += '<h2 class="clog-sec">' + esc(rel.section) + '</h2>';
      return;
    }
    html += '<article class="clog-rel' + (idx === 0 ? ' now' : '') + '">';
    html += '<div class="clog-meta"><b>V' + esc(rel.version) + '</b>' +
      (rel.date ? '<span>' + esc(changelogDate(rel.date)) + '</span>' : '') +
      (rel.tag ? '<i>' + esc(rel.tag) + '</i>' : '') + '</div>';
    if (rel.title) html += '<p class="clog-title">' + esc(rel.title) + '</p>';
    html += '<ul class="clog-items">';
    (rel.items || []).forEach(function (it) { html += '<li>' + esc(it) + '</li>'; });
    html += '</ul></article>';
  });
  host.innerHTML = html;
  var latest = '';
  for (var i = 0; i < list.length; i++) {
    if (list[i].version) { latest = list[i].version; break; }
  }
  setText('#changelogVer', latest ? ('V' + latest) : '—');
}

/* kmod 上游检查（关于 → kmod 加载器）：读 GitHub 的 latest release（标题里写着 loader 版本）。
   kmod 是内嵌在 RARDS 里的，所以上游有新 libkmod 也得等下一版 RARDS 出包 ——
   这里只负责把「上游有了」说出来，不提供单独换 kmod 的入口。 */
function selfUpdateResult(json) {
  var d = parse(json, {});
  if (d.ok === false) { toast('检查失败：' + (d.error || '网络不通')); return; }
  var k = d.kmodRelease || {};
  var mine = S.kmodVersion || d.kmod || '—';
  if (!k.ok) {
    setText('#kmodVersion', mine + ' · 查不到');
    toast('kmod 查不到：' + (k.error || ''));
    dbg('kmod 上游检查失败: ' + (k.error || ''));
    return;
  }
  if (k.hasNew) {
    setText('#kmodVersion', mine + ' → ' + (k.latest || '?'));
    showError('上游 kmod 有新版本',
      '本版 ' + mine + '，上游 ' + (k.latest || '?') + '（' + (k.title || k.tag || '') + '）',
      (k.notes || '（这个 release 没写说明）') + '\n\n' + (k.url || ''),
      'kmod 是内嵌的：等下一版 RARDS 出包就会带上，更新 RARDS 即可。',
      { stamp: 'KMOD', url: k.url || '' });
  } else {
    setText('#kmodVersion', mine + ' · 最新');
    toast('kmod 已是最新（' + (k.latest || mine) + '）');
  }
}

/* ============================================================================
   错误打印单
   ========================================================================= */
var errOpts = {};

function showError(title, sub, log, hint, opts) {
  errOpts = opts || {};
  setText('#errTitle', title || '出错了');
  setText('#errSub', sub || '');
  var logEl = $('#errLog');
  if (logEl) logEl.textContent = log || '（没有可显示的内容）';
  var stamp = $('#errStamp');
  if (stamp) stamp.textContent = errOpts.stamp || 'ERROR';

  var tip = '请先<b>导出日志</b>再反馈，<b>不要只发截图</b>——截图会把异常堆栈截掉。';
  var hintEl = $('#errHint');
  if (hintEl) hintEl.innerHTML = hint ? (esc(hint) + '<br>' + tip) : tip;

  var acts = '';
  if (errOpts.url) acts += '<button class="pbtn" data-err="url">打开下载页</button>';
  if (errOpts.installer) acts += '<button class="pbtn" data-err="installer">用系统安装器装</button>';
  if (errOpts.activity) acts += '<button class="pbtn warn" data-err="unq">解除隔离</button>';
  if (errOpts.safe) acts += '<button class="pbtn" data-err="safe">退出安全模式</button>';
  acts += '<button class="pbtn" data-err="close">关闭</button>';
  acts += '<button class="pbtn solid" data-err="export">导出日志</button>';
  var host = $('#errActions');
  if (host) host.innerHTML = acts;
  $('#errorModal').classList.add('on');
}

function hideError() { $('#errorModal').classList.remove('on'); }

function dismissError() {
  var wasCrash = !!errOpts.ack;
  hideError();
  if (wasCrash) { bridge('kmodAckCrash'); errOpts = {}; }
}

/* ============================================================================
   设置项抽屉
   ========================================================================= */
function openSheet(title, sub) {
  setText('#sheetTitle', title || '设置项');
  var card = $('#sheetCard');
  if (card) card.innerHTML = '<div class="pf"><p class="pf-d">' + esc(sub || '') + '</p></div>';
  $('#sheet').classList.add('on');
}

function closeSheet() { $('#sheet').classList.remove('on'); }

function kmodOnSettings(json) {
  var d = parse(json, {});
  if (d.ok === false) { toast('读取设置失败: ' + (d.error || '')); return; }
  var schema = d.schema || [];
  var values = d.values || {};
  var TN = { bool: '开关', choice: '选择', number: '数字', string: '文本' };

  var html = '';
  if (!schema.length) {
    html += '<div class="pf"><p class="pf-d">这个模组没有可调的设置。</p></div>';
  } else {
    schema.forEach(function (s) {
      var v = values[s.id];
      if (v === undefined) v = s['default'];
      html += '<div class="pf">';
      html += '<div class="pf-h"><b>' + esc(s.name || s.id) + '</b>' +
        '<span>' + esc(TN[s.type] || s.type || '') + '</span></div>';

      if (s.type === 'bool') {
        html += '<button class="p-sw' + (v ? ' on' : '') + '" data-set="' + esc(s.id) + '" data-type="bool" aria-pressed="' + (v ? 'true' : 'false') + '"></button>';
      } else if (s.type === 'choice') {
        html += '<div class="p-choice">';
        (s.options || []).forEach(function (o) {
          var val = (o && o.value !== undefined) ? o.value : o;
          var lab = (o && o.label) ? o.label : val;
          html += '<button class="' + (String(val) === String(v) ? 'on' : '') + '" data-set="' +
            esc(s.id) + '" data-type="choice" data-v="' + esc(val) + '">' + esc(lab) + '</button>';
        });
        html += '</div>';
      } else if (s.type === 'number') {
        html += '<input class="p-input" type="number" data-set="' + esc(s.id) +
          '" data-type="number" value="' + esc(v == null ? '' : v) + '">';
      } else {
        html += '<input class="p-input" type="text" data-set="' + esc(s.id) +
          '" data-type="string" value="' + esc(v == null ? '' : v) + '">';
      }
      if (s.description) html += '<p class="pf-d">' + esc(s.description) + '</p>';
      html += '</div>';
    });
  }

  html += '<div class="sheet-acts">' +
    '<button class="pbtn" data-close="1">取消</button>' +
    '<button class="pbtn solid" id="sheetSave" data-id="' + esc(d.id) + '">保存</button>' +
    '</div>';
  var card = $('#sheetCard');
  if (card) card.innerHTML = html;
}

function saveSettings(id) {
  var vals = {};
  $$('#sheetCard [data-set]').forEach(function (el) {
    var k = el.getAttribute('data-set'), t = el.getAttribute('data-type');
    if (t === 'bool') vals[k] = el.classList.contains('on');
    else if (t === 'choice') { if (el.classList.contains('on')) vals[k] = el.getAttribute('data-v'); }
    else vals[k] = el.value;
  });
  bridge('kmodSaveSettings', id, JSON.stringify(vals));
  closeSheet();
  toast('存好了，重进游戏生效');
}

function kmodOnSettingsSaved(json) {
  var d = parse(json, {});
  if (d.ok === false) toast('保存失败: ' + (d.error || ''));
}

/* ============================================================================
   空响：解密式打字机
   ========================================================================= */
var GIB = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!@#$%^&*()_+-=[]{}|;:,.<>?/';
var twTimer = null;

function typeLine(text, el) {
  if (!el) return;
  if (twTimer) { clearTimeout(twTimer); twTimer = null; }
  text = String(text || DEFAULT_LINE).replace(/\\n/g, '\n');
  el.classList.add('typing');

  var gib = '';
  for (var k = 0; k < text.length; k++) {
    var ch = text.charAt(k);
    gib += (ch === '\n' || ch === '\t') ? ch : GIB.charAt(Math.floor(Math.random() * GIB.length));
  }

  var i = 0;
  el.textContent = '';
  function run() {
    if (i < text.length) {
      el.textContent += gib.charAt(i);
      i++;
      twTimer = setTimeout(run, 24);
      return;
    }
    var p = 0;
    function reveal() {
      if (p >= text.length) {
        el.textContent = text;
        el.classList.remove('typing');
        twTimer = null;
        return;
      }
      p += 1 + Math.floor(Math.random() * 2);
      if (p > text.length) p = text.length;
      el.textContent = text.substring(0, p) + gib.substring(p);
      twTimer = setTimeout(reveal, 17);
    }
    reveal();
  }
  run();
}

function typeKongxiang() {
  var el = $('#typewriterText');
  if (!el) return;
  var line = null;
  try { if (window.Android && Android.pickRandomLine) line = Android.pickRandomLine(); } catch (e) {}
  typeLine(line || '樱时 · 五序 我们于此相遇', el);
}

/* ============================================================================
   调试面板（长按左上角）
   ========================================================================= */
var pressTimer = null;
var pressFired = false;
var touchStamp = 0;

function openDebug() {
  $('#dbgPanel').classList.toggle('on');
  var el = $('#dbgBody');
  if (el) {
    el.textContent = S.debug.slice(-70).join('\n') || '（还没有记录）';
    el.scrollTop = el.scrollHeight;
  }
  dbg('调试面板');
}

function bindLongPress(el) {
  if (!el) return;
  function start(ev) {
    if (ev && ev.type === 'touchstart') touchStamp = Date.now();
    if (ev && ev.type === 'mousedown' && (pressFired || Date.now() - touchStamp < 700)) return;
    clearTimeout(pressTimer);
    pressTimer = setTimeout(function () { pressFired = true; openDebug(); }, 1100);
  }
  function stop() { clearTimeout(pressTimer); setTimeout(function () { pressFired = false; }, 60); }
  el.addEventListener('touchstart', start, { passive: true });
  el.addEventListener('touchend', stop);
  el.addEventListener('touchmove', stop, { passive: true });
  el.addEventListener('touchcancel', stop);
  el.addEventListener('mousedown', start);
  el.addEventListener('mouseup', stop);
  el.addEventListener('mouseleave', stop);
}

/* ============================================================================
   事件
   ========================================================================= */
function bindEvents() {
  /* 底栏 / 快捷入口
     ⚠️ 只能匹配 .tab（底栏按钮）：#os 自己也带 data-tab（用来切主题），
     用 [data-tab] 会让页面里任何一次点击都被当成切页，设置页因此每次点击都重打空响 */
  document.addEventListener('click', function (ev) {
    var t = ev.target.closest('.tab[data-tab]');
    if (t) { go(t.getAttribute('data-tab')); return; }
    var g = ev.target.closest('[data-go]');
    if (g) { go(g.getAttribute('data-go')); return; }
  });

  /* 模组列表：点卡片本体 = 进详情页（P2-1）；卡片上的开关 / 排序按钮就地处理 */
  var list = $('#modList');
  if (list) {
    list.addEventListener('click', function (ev) {
      var card = ev.target.closest('.mod');
      var key = card ? card.getAttribute('data-key') : null;
      var actEl = ev.target.closest('[data-act]');
      if (actEl) {
        var act = actEl.getAttribute('data-act');
        if (act === 'open') { openDetail(key); return; }
        onModAction(key, act);
        return;
      }
      if (card) openDetail(key);
    });
  }

  /* 详情页：按钮都带 data-act，key 用当前详情页那一条 */
  var detail = $('#detailBody');
  if (detail) {
    detail.addEventListener('click', function (ev) {
      var actEl = ev.target.closest('[data-act]');
      if (!actEl) return;
      onModAction(S.detailKey, actEl.getAttribute('data-act'));
    });
  }

  /* 发现页 */
  var discRefresh = $('#discoverRefresh');
  if (discRefresh) discRefresh.addEventListener('click', function () { loadCatalog(true); });
  var discSearch = $('#discoverSearch');
  if (discSearch) {
    discSearch.addEventListener('input', function () {
      S.discoverQuery = discSearch.value || '';
      renderDiscover();
    });
  }
  var discList = $('#discoverList');
  if (discList) {
    discList.addEventListener('click', function (ev) {
      var b = ev.target.closest('[data-cact="install"]');
      if (!b) return;
      catalogInstall(b.getAttribute('data-id'), b.getAttribute('data-ver'), b);
    });
  }

  /* 筛选 */
  var filters = $('#filters');
  if (filters) {
    filters.addEventListener('click', function (ev) {
      var f = ev.target.closest('.f');
      if (!f) return;
      S.filter = f.getAttribute('data-f');
      $$('#filters .f').forEach(function (x) { x.classList.toggle('on', x === f); });
      renderMods();
    });
  }

  /* 主按钮 */
  var launch = $('#launchBtn');
  if (launch) launch.addEventListener('click', function () { dbg('启动游戏'); bridge('launchGame'); });
  ['#quickInstall', '#modsInstall'].forEach(function (sel) {
    var el = $(sel);
    if (el) el.addEventListener('click', function () { bridge('kmodInstall'); });
  });
  ['#quickExport', '#setExportLog', '#logExport'].forEach(function (sel) {
    var el = $(sel);
    if (el) el.addEventListener('click', function () { bridge('exportDebugLog'); });
  });
  var lr = $('#logRefresh');
  if (lr) lr.addEventListener('click', function () { bridge('kmodLog', 400); bridge('kmodCrash'); toast('重新读了一次'); });
  var lf = $('#logFull');
  if (lf) lf.addEventListener('click', function () { bridge('kmodLog', 2000); });

  var setSafe = $('#setSafe');
  if (setSafe) setSafe.addEventListener('click', function () {
    if (S.status && S.status.safe) bridge('kmodClearSafe');
    else toast('安全模式是崩溃后自动开的');
  });
  var setQuar = $('#setQuarantine');
  if (setQuar) setQuar.addEventListener('click', function () {
    var q = (S.status && S.status.quarantine) || [];
    if (q.length) toast('隔离中：' + q.join('、'));
    else toast('没有被隔离的模组');
  });
  // 更新：两个按钮，各一点（RARDS 本体含 kmod / 游戏本体）
  var cr = $('#setCheckRads');
  if (cr) cr.addEventListener('click', function () { radsCheck(true); });
  var cg = $('#setCheckGame');
  if (cg) cg.addEventListener('click', checkGameUpdate);
  var stf = $('#setTempFiles');
  if (stf) stf.addEventListener('click', clearTempFiles);
  // kmod 内嵌在包里：点它只是问一句上游，不单独换
  var ak = $('#aboutKmodRow');
  if (ak) ak.addEventListener('click', function () {
    toast('正在问上游 kmod…');
    bridge('checkSelfUpdate');
  });
  var scl = $('#setChangelog');
  if (scl) scl.addEventListener('click', function () { go('changelog'); });
  var sap = $('#setAuthorPage');
  if (sap) sap.addEventListener('click', function () {
    bridge('openInBrowser', 'https://space.bilibili.com/3546971308559129');
  });
  var srp = $('#setRepo');
  if (srp) srp.addEventListener('click', function () {
    bridge('openInBrowser', 'https://github.com/Xuewu-awa/Rards');
  });

  /* 更新页 */
  var uc = $('#updCheck');
  if (uc) uc.addEventListener('click', updateCheck);
  var us = $('#updStart');
  if (us) us.addEventListener('click', updateRun);
  var ux = $('#updCancel');
  if (ux) ux.addEventListener('click', updateCancel);
  var ucl = $('#updClean');
  if (ucl) ucl.addEventListener('click', updateClean);

  /* RARDS 本体（小包）：入口在设置那一行，这里只管进度块里的取消和弹窗 */
  var rs = $('#radsStop');
  if (rs) rs.addEventListener('click', radsStop);
  var rmx = $('#radsModalX');
  if (rmx) rmx.addEventListener('click', radsModalClose);
  var rm = $('#radsModal');
  if (rm) rm.addEventListener('click', function (ev) { if (ev.target === rm) radsModalClose(); });
  var rma = $('#radsModalActs');
  if (rma) rma.addEventListener('click', function (ev) {
    var b = ev.target.closest('[data-rads]');
    if (!b) return;
    var what = b.getAttribute('data-rads');
    var cur = S.rads || {};
    if (what === 'later') {
      try { localStorage.setItem('rads.skip', String(cur.latest || '1')); } catch (e) {}
      radsModalClose();
      return;
    }
    if (what === 'page') {
      bridge('openInBrowser', String(cur.url || ''));
      radsModalClose();
      return;
    }
    // now：关弹窗 → 回设置（进度就在那一行下面）→ 直接开始，不再确认一遍
    radsModalClose();
    go('settings');
    radsRun(true);
  });

  /* 首页崩溃卡 / 日志里的崩溃卡 */
  document.addEventListener('click', function (ev) {
    var b = ev.target.closest('[data-crash]');
    if (!b) return;
    var what = b.getAttribute('data-crash');
    var d = S.crash || {};
    if (what === 'log') { go('logs'); return; }
    if (what === 'safe') { bridge('kmodClearSafe'); return; }
    if (what === 'unq') {
      var act = String(d.activity || ''), c = act.indexOf(':');
      if (c > 0) {
        var kind = act.substring(0, c), rest = act.substring(c + 1), c2 = rest.indexOf(':');
        var name = c2 > 0 ? rest.substring(0, c2) : rest;
        if (name) bridge('kmodUnquarantine', kind, name);
      }
    }
  });

  /* 错误弹窗 */
  var errClose = $('#errClose');
  if (errClose) errClose.addEventListener('click', dismissError);
  var errModal = $('#errorModal');
  if (errModal) errModal.addEventListener('click', function (ev) {
    if (ev.target === errModal) dismissError();
  });
  var errActs = $('#errActions');
  if (errActs) errActs.addEventListener('click', function (ev) {
    var b = ev.target.closest('[data-err]');
    if (!b) return;
    var what = b.getAttribute('data-err');
    if (what === 'export') { bridge('exportDebugLog'); return; }
    if (what === 'close') { dismissError(); return; }
    if (what === 'url') { bridge('openInBrowser', String(errOpts.url || '')); return; }
    if (what === 'installer') { bridge('openInstallerFallback'); dismissError(); return; }
    if (what === 'unq') {
      var act = String(errOpts.activity || ''), c = act.indexOf(':');
      if (c > 0) {
        var kind = act.substring(0, c), rest = act.substring(c + 1), c2 = rest.indexOf(':');
        var name = c2 > 0 ? rest.substring(0, c2) : rest;
        if (name) bridge('kmodUnquarantine', kind, name);
      }
      dismissError();
      return;
    }
    if (what === 'safe') { bridge('kmodClearSafe'); dismissError(); return; }
  });

  /* 设置抽屉 */
  var sheet = $('#sheet');
  if (sheet) {
    sheet.addEventListener('click', function (ev) {
      if (ev.target === sheet) { closeSheet(); return; }
      if (ev.target.closest('[data-close]')) { closeSheet(); return; }
      var bool = ev.target.closest('[data-set][data-type="bool"]');
      if (bool) { bool.classList.toggle('on'); return; }
      var choice = ev.target.closest('[data-set][data-type="choice"]');
      if (choice) {
        var sibs = choice.parentNode.querySelectorAll('[data-set]');
        Array.prototype.forEach.call(sibs, function (x) { x.classList.remove('on'); });
        choice.classList.add('on');
        return;
      }
      var save = ev.target.closest('#sheetSave');
      if (save) saveSettings(save.getAttribute('data-id'));
    });
  }

  /* 空响 */
  var tw = $('#typewriterBox');
  if (tw) {
    tw.addEventListener('click', typeKongxiang);
    tw.addEventListener('keydown', function (ev) {
      if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); typeKongxiang(); }
    });
  }

  /* 开屏 */
  var ok = $('#welcomeOk');
  if (ok) ok.addEventListener('click', function () {
    $('#welcome').classList.remove('on');
    try { localStorage.setItem('rads.welcome3', '1'); } catch (e) {}
    S.suppressCrashModal = false;
    if (S.crash && S.crash.severity && S.crash.severity !== 'none') {
      setTimeout(function () { showCrashError(S.crash); }, 240);
    }
  });

  /* 调试 */
  bindLongPress($('#brand'));
  var dc = $('#dbgClose');
  if (dc) dc.addEventListener('click', function () { $('#dbgPanel').classList.remove('on'); });
}

/* ============================================================================
   启动
   ========================================================================= */
var booted = false;

function boot() {
  if (booted) return;
  booted = true;

  makeStars();
  tickClock();
  setInterval(tickClock, 15000);
  renderPix();
  bindEvents();

  var q = location.search || '';
  var local = !window.Android;
  var nowelcome = q.indexOf('nowelcome') >= 0;
  var seen = false;
  try { seen = localStorage.getItem('rads.welcome3') === '1'; } catch (e) {}
  // 本地直接打开时每次都看开屏；APK 里还是只看第一次
  var welcomePending = !nowelcome && (local || !seen);
  S.suppressCrashModal = welcomePending;

  try { if (window.Android && typeof Android.kmodInfo === 'function') applyInfo(Android.kmodInfo()); }
  catch (e) { dbg('info ' + e); }
  greet();

  bridge('kmodList');
  bridge('kmodStatus');
  bridge('kmodCrash');
  // RARDS 自更新：12 小时一次静默检查，查到新版才弹（点过「稍后」的那版不弹）
  radsAutoCheck();

  setTimeout(function () { var b = $('#boot'); if (b) b.classList.add('off'); }, 240);
  setTimeout(function () { var b = $('#boot'); if (b) b.style.display = 'none'; }, 900);

  // 浏览器里直接打开 manager.html 时灌一份演示数据，省得看到空的
  if (q.indexOf('demo') >= 0) demoSeed(q);
  else if (local) demoSeed('noerror');

  var m = q.match(/tab=([a-z]+)/);
  go(m ? m[1] : 'home');

  if (q.indexOf('debug') >= 0) { openDebug(); }
  if (q.indexOf('selftest') >= 0) setTimeout(selftest, 500);

  if (welcomePending) {
    setTimeout(function () {
      if ($('#welcome')) $('#welcome').classList.add('on');
    }, 420);
  } else {
    var w = $('#welcome');
    if (w) w.classList.remove('on');
  }
}

/* ============================================================================
   演示数据（只给浏览器预览用，不进 APK 的流程）
   ========================================================================= */
function demoSeed(q) {
  q = q || '';
  var empty = q.indexOf('empty') >= 0;
  if (q.indexOf('open') >= 0) S.detailKey = 'm:card_art';

  applyInfo(JSON.stringify({
    version: '2.0.0', rardsVersion: '0.6.1', kmodVersion: '0.4.1', gameVersion: '1.61.27596',
    modsDir: '/sdcard/Android/media/com.xuewu.xards/kmod/mods'
  }));
  setTimeout(function () { var b = $('#boot'); if (b) b.style.display = 'none'; }, 30);

  kmodOnList(JSON.stringify({
    ok: true, kmodVersion: '0.4.1', gameVersion: '1.61.27596',
    mods: empty ? [] : [
      {
        id: 'card_art', name: '卡图替换', version: '1.4.0', author: 'kardswalker', size: 204800,
        mtime: 1733230000000,
        enabled: true, hasNative: false, hasSettings: true, status: 'enabled',
        statusDetail: '已启用，下次启动游戏时由 kmod 加载',
        description: '在运行时替换卡牌立绘，支持多套图切换。想换回原图，关掉再进游戏就行。',
        problems: [], depends: [], permissions: [], quarantined: false,
        paks: ['art/card_art_hd.pak'], pakCount: 1, pakSource: 'manifest',
        pakNote: '更新这个模组会覆盖同名 pak'
      },
      {
        id: 'fast_ui', name: '界面加速', version: '0.9.2', author: 'ccb', size: 51200,
        mtime: 1733000000000,
        enabled: true, hasNative: true, hasSettings: false, status: 'enabled',
        statusDetail: '已启用，下次启动游戏时由 kmod 加载',
        description: '原生模组，用 C++ 直接改 UI 动画时长。',
        problems: [], depends: [], permissions: ['network'], quarantined: false,
        paks: [], pakCount: 0
      },
      {
        id: 'weather', name: '夜里的天气', version: '0.3.1', author: 'sora', size: 128000,
        mtime: 1733300000000,
        enabled: true, hasNative: false, hasSettings: true, status: 'enabled',
        statusDetail: '已启用，下次启动游戏时由 kmod 加载',
        description: '给战场加上雨雪和雾。设置项里可以调强度。',
        problems: [], depends: [], permissions: [], quarantined: false,
        paks: [], pakCount: 0
      },
      {
        id: 'broken_demo', name: '出问题的示例', version: '0.1', author: '?', size: 1024,
        mtime: 1732000000000,
        enabled: false, hasNative: false, hasSettings: false, status: 'disabled',
        statusDetail: '已停用', description: '这是个坏掉的包，用来看看报错长什么样。',
        problems: ['缺少 main.lua'], depends: [], permissions: [], quarantined: false,
        paks: [], pakCount: 0
      }
    ],
    paks: empty ? [] : [
      { name: 'kards-zh-fix_P.pak', size: 30600, enabled: true, order: 0, fileCount: 12, pakVersion: 11,
        indexHashOk: true, encrypted: false, indexSize: 2048,
        conflictCount: 2, conflicts: ['cardart-hd_P.pak'],
        conflictPaths: ['Kards/Content/Cards/Card.uasset', 'Kards/Content/UI/Deck.uasset'] },
      { name: 'cardart-hd_P.pak', size: 1031680, enabled: true, order: 1, fileCount: 240, pakVersion: 11,
        indexHashOk: true, encrypted: false, indexSize: 65536,
        conflictCount: 2, conflicts: ['kards-zh-fix_P.pak'],
        conflictPaths: ['Kards/Content/Cards/Card.uasset', 'Kards/Content/UI/Deck.uasset'] },
      { name: 'old_ui.pak.disabled', size: 204800, enabled: false, order: 2, fileCount: 31, pakVersion: 11,
        indexHashOk: true, encrypted: false, conflictCount: 0, conflicts: [], conflictPaths: [] }
    ]
  }));

  kmodOnStatus(JSON.stringify({
    ok: true, kmodVersion: '0.4.1', gameVersion: '1.61.27596',
    modsDir: '/sdcard/Android/media/com.xuewu.xards/kmod/mods',
    root: '/sdcard/Android/media/com.xuewu.xards/kmod',
    safe: false, crashes: 1, phase: 'stable', quarantine: ['mod:broken_demo'], logSize: 48213
  }));

  kmodOnLog('[23:58:11.221] I/boot: kmod 0.4.1 release (arm64)\n' +
    '[23:58:11.233] I/boot: layout check ok (GObjects, FString, TArray)\n' +
    '[23:58:11.408] I/mods: 3 enabled, 1 disabled\n' +
    '[23:58:11.410] I/mods: card_art loaded (api 1)\n' +
    '[23:58:11.442] I/mods: weather loaded (api 1)\n' +
    '[23:58:11.512] E/mods: fast_ui: hook ProcessEvent failed: signature not found\n' +
    '[23:58:12.004] I/paks: mounted cardart-hd_P.pak (order 101)\n' +
    '[23:58:12.006] I/paks: mounted kards-zh-fix_P.pak (order 100)\n' +
    '[23:58:12.310] W/mods: weather: rain group not found, fallback to snow\n' +
    '[23:58:13.900] I/boot: stable');

  if (q.indexOf('noerror') < 0) {
    kmodOnCrash(JSON.stringify({
      ok: true, severity: 'mod', cause: '崩溃发生在运行模组「fast_ui」时',
      advice: '加载器已经把它隔离了。可以先关掉它再启动确认。',
      activity: 'mod:fast_ui:ProcessEvent', crashes: 1, safe: false, phase: 'stable',
      quarantine: ['mod:fast_ui'],
      log: '[23:41:02] I/boot: starting\n[23:41:02] I/mods: fast_ui loaded\n[23:41:09] E/crash: SIGSEGV at 0x0'
    }));
  }

  if (q.indexOf('radsupd') >= 0) {
    // 截图 / 手工预览用：假装查到一个新版（真机上由 radsCheck 走 GitHub）
    setTimeout(function () {
      radsOnCheck(JSON.stringify({
        ok: true, local: '0.6.1', manual: true, source: 'https://api.github.com/repos/Xuewu-awa/Rards/releases/latest',
        release: {
          ok: true, tag: 'v0.6.2', title: 'RARDS 0.6.2', latest: '0.6.2', hasNew: true,
          url: 'https://github.com/Xuewu-awa/Rards/releases/tag/v0.6.2',
          published: '2026-12-06T10:00:00Z',
          notes: '· 详情页里加了「回到顶部」\n· 修掉横屏下日志尾巴被挡住的问题\n· 小包只有 0.5 MB，游戏数据不动',
          payload: {
            ok: true, format: 1, version: '0.6.2', base: '1.61.27596',
            zipName: 'RARDS-payload-0.6.2.zip', zipSize: 523264, fileCount: 3, bytes: 1254148
          }
        }
      }));
      if (q.indexOf('nomodal') >= 0) radsModalClose();
    }, 120);
  }

  if (q.indexOf('radsrun') >= 0) {
    // 截图用：假装小包正在下（进度就长在设置那一行下面）
    setTimeout(function () {
      radsOnStage('下载小包', 'RARDS-payload-0.6.2.zip（512 KB，3 个文件）');
      radsOnProgress(46, '下载小包', '0.23 / 0.50 MB');
    }, 260);
  }

  // 截图用：把当前页滚到第 N 像素（页面本身是内部滚动的，截不到下半截）
  var sc = q.match(/scroll=(\d+)/);
  if (sc) {
    setTimeout(function () {
      var p = document.querySelector('.page.on');
      if (p) p.scrollTop = Number(sc[1]);
    }, 400);
  }

  if (q.indexOf('sheet') >= 0) {
    setTimeout(function () {
      openSheet('卡图替换', '正在读取设置…');
      kmodOnSettings(JSON.stringify({
        ok: true, id: 'card_art',
        schema: [
          { id: 'hd', name: '高清卡图', type: 'bool', default: true, description: '关掉会省一点内存。' },
          { id: 'style', name: '画风', type: 'choice', default: 'original', options: [
            { value: 'original', label: '原版' }, { value: 'sketch', label: '线稿' }, { value: 'night', label: '夜色' }
          ] },
          { id: 'scale', name: '缩放', type: 'number', default: 100, description: '100 就是原始尺寸。' },
          { id: 'tag', name: '水印署名', type: 'string', default: '' }
        ],
        values: { hd: true, style: 'night', scale: 120, tag: 'niko' }
      }));
    }, 260);
  }

  // 发现页的演示索引（真机上由 kmodCatalog 从 kmod-index 拉）
  kmodOnCatalog(JSON.stringify({
    ok: true, source: 'demo', count: 2, errors: [],
    mods: [
      {
        id: 'auto_genshin', name: '游戏失败自动跳转原神', author: 'CCB-TEAM',
        description: '对局失败后自动打开原神；手机上没装原神就打开原神官网。',
        repo: 'https://github.com/kardswalker/auto-genshin', downloads: 2,
        versions: [{
          version: '1.0.0', url: 'https://github.com/kardswalker/auto-genshin/releases/download/v1.0.0/auto_genshin-1.0.0.kmod',
          sha256: '9667688d49d926c53506d5533f5b4f58d7721b485c5595fbb06f6d90f8ae5cbc',
          size: 146940, platforms: ['Android'], native: true, paks: false, downloads: 2
        }]
      },
      {
        id: 'card_art', name: 'Card Art Switcher', author: 'CCB-TEAM',
        description: 'Switch card art on the card detail page; import your own pictures and GIFs.',
        repo: 'https://github.com/CCB-TEAM/kmod-card-art', downloads: 13,
        versions: [{
          version: '0.2.3', url: 'https://github.com/CCB-TEAM/kmod-card-art/releases/download/v0.2.3/card_art-0.2.3.kmod',
          sha256: 'fa596f163ecea0d447387828a7e9e4a2d17c0694f7598ed9f38df01df0d6eb92',
          size: 101010, platforms: ['Android'], native: false, paks: false, downloads: 13
        }]
      }
    ]
  }));

  // 更新页的演示状态
  updateOnStatus(JSON.stringify({
    ok: true, dir: '/sdcard/Android/media/com.xuewu.xards/update',
    free: 5368709120, hasKey: true, cert: 'a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc',
    localVersion: '1.61.27596', localCode: 2716
  }));
}

/* ============================================================================
   自检（只在 ?selftest=1 时跑，用来在无头浏览器里点一遍关键交互）
   ========================================================================= */
function selftest() {
  var out = [];
  function ok(name, cond) { out.push((cond ? 'PASS ' : 'FAIL ') + name); }
  try {
    var tabMods = document.querySelector('.tab[data-tab="mods"]');
    tabMods.click();
    ok('tab-mods', S.tab === 'mods' && document.querySelector('#page-mods').classList.contains('on'));

    var cards = document.querySelectorAll('#modList .mod');
    ok('cards-rendered', cards.length === 7);

    var key = cards[0].getAttribute('data-key');
    var sw = cards[0].querySelector('.sw');
    var was = sw.classList.contains('on');
    sw.click();
    var sw2 = document.querySelector('#modList .mod[data-key="' + key + '"] .sw');
    ok('switch-toggles', sw2 && sw2.classList.contains('on') !== was);

    var row = document.querySelector('#modList .mod[data-key="' + key + '"] .mod-row');
    row.click();
    ok('detail-opens', S.tab === 'detail' && document.querySelector('#page-detail').classList.contains('on'));
    ok('detail-title', (document.querySelector('#detailTitle').textContent || '').length > 0);
    ok('detail-verify-btn', !!document.querySelector('#detailBody [data-act="verify"]'));
    ok('detail-no-inline-expand', document.querySelector('#modList .mod.open') === null);

    // 冲突下钻（P1-1）：demo 里前两个 pak 撞了两条路径
    var cf = document.querySelector('#detailBody [data-act="conflicts"]');
    ok('conflict-btn', !!cf);
    if (cf) {
      cf.click();
      ok('conflict-sheet', document.querySelector('#sheet').classList.contains('on') &&
        document.querySelectorAll('#sheetCard .pathlist li').length > 0);
      closeSheet();
    }
    // 深度校验（P1-2）：回调把结果画进详情页
    kmodOnVerify(JSON.stringify({
      ok: true, name: S.paks[0].name, indexHashOk: true,
      fileHashOk: true, fileHashChecked: true, fileHashCount: 12, mismatch: [], note: ''
    }));
    ok('verify-rendered', /全部通过/.test(document.querySelector('#detailBody').textContent));

    document.querySelector('.tab[data-tab="mods"]').click();
    ok('back-to-mods', S.tab === 'mods');

    document.querySelector('.f[data-f="pak"]').click();
    ok('filter-pak', document.querySelectorAll('#modList .mod').length === 3);
    document.querySelector('.f[data-f="all"]').click();

    document.querySelector('.tab[data-tab="settings"]').click();
    ok('tab-settings', S.tab === 'settings');

    // 点设置页里任意一行不能被当成切页（#os 的 data-tab 曾把每次点击都变成 go()）
    var goCalls = 0, origGo = window.go;
    window.go = function (t) { goCalls++; return origGo(t); };
    document.querySelector('#setQuarantine').click();
    window.go = origGo;
    ok('row-click-is-not-tab', goCalls === 0);

    openSheet('测试', '读一下');
    kmodOnSettings(JSON.stringify({
      ok: true, id: 'test',
      schema: [
        { id: 'a', name: '开关', type: 'bool', default: true },
        { id: 'b', name: '选择', type: 'choice', options: ['x', 'y'], default: 'y' }
      ],
      values: { a: true, b: 'y' }
    }));
    ok('sheet-fields', document.querySelectorAll('#sheetCard .pf').length === 2);
    var bool = document.querySelector('#sheetCard .p-sw');
    bool.click();
    ok('bool-toggles', bool.classList.contains('on') === false);
    document.querySelector('#sheetSave').click();
    ok('sheet-saves', !document.querySelector('#sheet').classList.contains('on'));

    kmodOnCrash(JSON.stringify({
      ok: true, severity: 'mod', cause: '测试崩溃', activity: 'mod:x:y', safe: true, log: 'E/test'
    }));
    ok('crash-card', document.querySelector('#crashBox .crash-card') !== null);
    ok('error-modal', document.querySelector('#errorModal').classList.contains('on'));
    ok('error-actions', document.querySelectorAll('#errActions [data-err]').length >= 3);
    hideError();

    kmodOnLog('[12:00:00] I/boot: ok\n[12:00:01] E/x: boom');
    ok('log-colored', document.querySelectorAll('#logBox .le').length === 1);

    // 从游戏回到启动器：Java 发 kmodOnLauncherResume，界面要把列表 / 状态 / 崩溃记录重拉一遍
    var savedAndroid = window.Android, bridged = [];
    window.Android = {
      kmodList: function () { bridged.push('list'); },
      kmodStatus: function () { bridged.push('status'); },
      kmodCrash: function () { bridged.push('crash'); }
    };
    kmodOnLauncherResume('{}');
    window.Android = savedAndroid;
    ok('resume-refreshes', bridged.join(',') === 'list,status,crash');

    // 底栏：五个窗口（发现 0.6.2 起进底栏，不再藏在模组页里）
    ok('dock-five', document.querySelectorAll('.dock .tab').length === 5);

    // 发现页（P1-5）：演示索引已经灌进来了，搜索框要能过滤
    document.querySelector('.tab[data-tab="discover"]').click();
    ok('discover-tab', S.tab === 'discover' && document.querySelector('#page-discover').classList.contains('on'));
    ok('discover-cards', document.querySelectorAll('#discoverList .mod.disc').length >= 2);
    ok('discover-count', document.querySelector('#discCount').textContent === '2');
    var ds = document.querySelector('#discoverSearch');
    ds.value = 'genshin';
    ds.dispatchEvent(new Event('input'));
    ok('discover-search', document.querySelectorAll('#discoverList .mod.disc').length === 1);
    ds.value = '';
    ds.dispatchEvent(new Event('input'));

    // 更新页（P0-3）：只剩游戏那条路（RARDS 小包 0.6.2 起在设置里就地更）
    go('update');
    ok('update-tab', S.tab === 'update');
    ok('update-no-rads-plate', document.querySelector('#radsPlate') === null);
    updateOnProbe(JSON.stringify({
      ok: true, versionName: '1.62.28000', versionCode: 2800, size: 1234567, etag: 'x'
    }));
    ok('update-probe', /1\.62/.test(document.querySelector('#updRemote').textContent));
    ok('game-row-new-pkg', /1\.62/.test(document.querySelector('#gameVersion').textContent));
    updateOnProgress(42, '下载', '600 / 1200 MB');
    ok('update-progress', /42%/.test(document.querySelector('#updBar').style.width));

    // 设置里的两个一键检查（0.6.2）：RARDS 本体 + 游戏
    go('settings');
    ok('settings-two-checks', !!document.querySelector('#setCheckRads') &&
      !!document.querySelector('#setCheckGame') && document.querySelector('#setCheckKmod') === null);
    ok('settings-temp-row', !!document.querySelector('#setTempFiles'));
    renderTemp(1536 * 1024 * 1024, 2);
    ok('temp-row-shows', /GB · 2 个/.test(document.querySelector('#tempSize').textContent));
    renderTemp(0, 0);
    ok('temp-row-empty', document.querySelector('#tempSize').textContent === '无');
    ok('rads-prog-hidden', document.querySelector('#radsProg').hidden === true);
    try { localStorage.removeItem('rads.skip'); } catch (e) {}
    radsOnCheck(JSON.stringify({
      ok: true, local: '0.6.1', manual: true,
      source: 'https://api.github.com/repos/Xuewu-awa/Rards/releases/latest',
      release: {
        ok: true, tag: 'v0.6.2', latest: '0.6.2', hasNew: true,
        url: 'https://github.com/Xuewu-awa/Rards/releases/tag/v0.6.2',
        notes: '· release 里的说明（包里有手写日志时不用它）',
        payload: {
          ok: true, version: '0.6.2', base: '1.61.27596',
          zipName: 'RARDS-payload-0.6.2.zip', zipSize: 524288, fileCount: 6, bytes: 1258291
        }
      }
    }));
    ok('rads-latest', /0\.6\.1 → 0\.6\.2/.test(document.querySelector('#radsVer').textContent));
    ok('rads-state', document.querySelector('#radsState').textContent === '有新版本');
    ok('rads-modal', document.querySelector('#radsModal').classList.contains('on'));
    ok('rads-notes-local', /界面减法/.test(document.querySelector('#radsModalNotes').textContent));
    document.querySelector('#radsModal [data-rads="later"]').click();
    ok('rads-modal-later', !document.querySelector('#radsModal').classList.contains('on'));
    // 再查一次（「稍后」只挡弹窗，不挡检查），然后从弹窗点「现在更新」→ 进度就地长在设置里
    radsOnCheck(JSON.stringify({
      ok: true, local: '0.6.1', manual: true,
      release: {
        ok: true, tag: 'v0.6.2', latest: '0.6.2', hasNew: true,
        payload: { ok: true, version: '0.6.2', zipSize: 524288, fileCount: 6 }
      }
    }));
    ok('rads-modal-skipped', !document.querySelector('#radsModal').classList.contains('on'));
    document.querySelector('#radsModal [data-rads="now"]').click();
    ok('rads-inline-progress', document.querySelector('#radsProg').hidden === false);
    radsOnProgress(40, '下载小包', '0.2 / 0.5 MB');
    ok('rads-progress', /40%/.test(document.querySelector('#radsBar').style.width));
    radsOnInstalled(JSON.stringify({ ok: true, message: '在系统弹窗里点「安装」' }));
    ok('rads-installed', S.rads.busy === false && S.rads.percent === 100);

    // 关于 / 制作组 / 更新日志（0.6.2）
    ok('credits-rows', !!document.querySelector('#setAuthorPage') && !!document.querySelector('#setRepo') &&
      !!document.querySelector('#aboutKmodRow'));
    go('changelog');
    ok('changelog-page', document.querySelectorAll('#changelogList .clog-rel').length >= 5);
    ok('changelog-old-section', document.querySelectorAll('#changelogList .clog-sec').length === 1);
    ok('changelog-date-cn', /12月6日/.test(document.querySelector('#changelogList').textContent));
    ok('changelog-row', /V0\.6\.2/.test(document.querySelector('#changelogVer').textContent));

    ok('pixel-brand', document.querySelectorAll('.brand-txt svg').length >= 1);
    ok('pixel-number', document.querySelectorAll('#page-mods .ph-num svg').length === 1);
  } catch (e) {
    out.push('FAIL exception ' + e);
  }
  var pre = document.createElement('pre');
  pre.id = 'selftest';
  pre.textContent = out.join('\n');
  document.body.appendChild(pre);
}

/* ============================================================================
   兼容旧接口
   ========================================================================= */
window.loadSavedSettings = function (json) {
  dbg('loadSavedSettings ' + JSON.stringify(json || {}).slice(0, 80));
};
window.showModList = function () { dbg('showModList 旧接口'); };
window.__radsRefresh = function () {
  bridge('kmodList'); bridge('kmodStatus'); bridge('kmodCrash');
};
window.onerror = function (msg, src, line, col) {
  dbg('JS 错误: ' + msg + ' @' + line + ':' + col);
  try { console.error('JS ERROR: ' + msg + ' @' + String(src || '').split('/').pop() + ':' + line); } catch (e) {}
  return false;
};

if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot);
else boot();
