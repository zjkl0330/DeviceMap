'use strict'

/* vivo 设备地图 —— 在地图上同时显示我 和 设备 */

const API = {
  state: (force) => `/api/state${force ? '?force=1' : ''}`,
  diagnose: '/api/diagnose',
  here: '/api/here',
  clearHere: '/api/clear-here',
  login: '/api/login',
}

const CFG = {
  refreshMs: 30000,
  meColor: '#4da3ff',
  devColor: '#f778ba',
}

let map = null
let meMarker = null
let devMarkers = []
let linkLine = null
let state = { me: null, devices: [], fetchedAt: 0 }
let follow = true
let lastMe = null
let timer = null
let firstFit = true

// ------------------------------------------------------------------ 工具

const $ = (id) => document.getElementById(id)

function toast(msg, ms = 2200) {
  const el = $('toast')
  el.textContent = msg
  el.classList.remove('hidden')
  clearTimeout(toast._t)
  toast._t = setTimeout(() => el.classList.add('hidden'), ms)
}

function fmtDist(m) {
  if (m == null) return { v: '—', u: '' }
  if (m < 1000) return { v: String(Math.round(m)), u: '米' }
  if (m < 10000) return { v: (m / 1000).toFixed(2), u: '公里' }
  return { v: (m / 1000).toFixed(1), u: '公里' }
}

function relAge(ts) {
  if (!ts) return '时间未知'
  const s = Math.max(0, (Date.now() - ts) / 1000)
  if (s < 60) return `${Math.round(s)} 秒前`
  if (s < 3600) return `${Math.round(s / 60)} 分钟前`
  if (s < 86400) return `${(s / 3600).toFixed(1)} 小时前`
  return `${(s / 86400).toFixed(1)} 天前`
}

function arrow(deg) {
  if (deg == null) return ''
  return ['↑', '↗', '→', '↘', '↓', '↙', '←', '↖'][Math.floor(((deg + 22.5) % 360) / 45)]
}

function setStatus(kind) {
  const d = $('statusDot')
  d.className = 'dot ' + kind
}


// ------------------------------------------------------------------ 定位

/**
 * 取这台手机的位置。
 * App 里有原生桥时直接问系统（准、且不受 Chromium 定位层限制）；
 * 网页版退回浏览器 geolocation。
 */
function locateNative() {
  return new Promise((resolve) => {
    // 1) 原生桥（装成 App 时才有）——异步回推
    if (window.NativeLoc && typeof window.NativeLoc.get === 'function') {
      let settled = false
      const timer = setTimeout(() => {
        if (!settled) { settled = true; resolve({ ok: false, reason: '定位超时' }) }
      }, 24000)
      window.__onNativeLocation = (obj) => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        resolve(obj)
      }
      try {
        window.NativeLoc.get()
        return
      } catch (e) {
        clearTimeout(timer)
        // 桥出错就继续往下试
      }
    }
    // 2) 浏览器 geolocation
    if (!navigator.geolocation) return resolve({ ok: false, reason: '这台设备不支持定位' })
    navigator.geolocation.getCurrentPosition(
      (p) => resolve({
        ok: true,
        lat: p.coords.latitude,
        lon: p.coords.longitude,
        accuracy: p.coords.accuracy,
        provider: 'browser',
      }),
      (e) => resolve({
        ok: false,
        reason: e.code === 1 ? '定位权限被拒绝'
          : e.code === 2 ? '系统拿不到定位'
          : '定位超时',
      }),
      { enableHighAccuracy: true, timeout: 16000, maximumAge: 0 }
    )
  })
}

// ------------------------------------------------------------------ 主题

const THEME_KEY = 'vivomap.theme'

function systemTheme() {
  return window.matchMedia && window.matchMedia('(prefers-color-scheme: light)').matches
    ? 'light' : 'dark'
}

function applyTheme(mode) {
  // mode: 'auto' | 'light' | 'dark'
  const real = mode === 'auto' ? systemTheme() : mode
  document.documentElement.setAttribute('data-theme', real)
  const meta = document.getElementById('metaTheme')
  if (meta) meta.setAttribute('content', real === 'light' ? '#f4f6f9' : '#0d1117')
  const btn = document.getElementById('btnTheme')
  if (btn) btn.textContent = real === 'light' ? '☀️' : '🌙'
  try { localStorage.setItem(THEME_KEY, mode) } catch {}
  const changed = themeMode !== mode
  themeMode = mode
  // 标记颜色是内联写的，换主题后要重画
  if (changed && typeof map !== 'undefined' && map && typeof render === 'function') {
    setTimeout(() => render(), 30)
  }
}

let themeMode = 'auto'

function initTheme() {
  let saved = 'auto'
  try { saved = localStorage.getItem(THEME_KEY) || 'auto' } catch {}
  applyTheme(saved)
  if (window.matchMedia) {
    const mq = window.matchMedia('(prefers-color-scheme: light)')
    const h = () => { if (themeMode === 'auto') applyTheme('auto') }
    if (mq.addEventListener) mq.addEventListener('change', h)
    else if (mq.addListener) mq.addListener(h)
  }
}

// 供原生按钮调用（App 外壳）
window.__toggleLayer = function () {
  try { toggleLayer() } catch (e) {}
}
window.__cycleTheme = function () {
  try { cycleTheme() } catch (e) {}
}

function cycleTheme() {
  const order = ['auto', 'light', 'dark']
  const next = order[(order.indexOf(themeMode) + 1) % order.length]
  applyTheme(next)
  toast(next === 'auto' ? '跟随系统' : next === 'light' ? '亮色' : '暗色')
}


// ------------------------------------------------------------------ 底图

const BASEMAPS = {
  street: {
    name: '标准地图',
    url: 'https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}',
    subs: ['1', '2', '3', '4'],
    maxZoom: 19,
    attr: '© 高德地图',
  },
  satellite: {
    name: '卫星影像',
    url: 'https://webst0{s}.is.autonavi.com/appmaptile?style=6&x={x}&y={y}&z={z}',
    subs: ['1', '2', '3', '4'],
    maxZoom: 19,
    maxNative: 18,   // z=19 高德给的是空白图，靠拉伸
    attr: '© 高德卫星',
    labels: true,    // 叠一层路网标注
  },
  dark: {
    name: '暗色地图',
    url: 'https://wprd0{s}.is.autonavi.com/appmaptile?x={x}&y={y}&z={z}&lang=zh_cn&size=1&scl=1&style=7',
    subs: ['1', '2', '3', '4'],
    maxZoom: 19,
    attr: '© 高德地图',
  },
  gray: {
    name: '灰度地图',
    url: 'https://wprd0{s}.is.autonavi.com/appmaptile?x={x}&y={y}&z={z}&lang=zh_cn&size=1&scl=1&style=7',
    subs: ['1', '2', '3', '4'],
    maxZoom: 19,
    attr: '© 高德地图',
  },
}

/** 底图轮换顺序：点一次换一个 */
const LAYER_ORDER = ['street', 'satellite', 'dark', 'gray']

const LAYER_KEY = 'vivomap.layer'
let baseLayer = null
let labelLayer = null
let layerKind = 'street'

function makeBase(kind) {
  const cfg = BASEMAPS[kind]
  return L.tileLayer(cfg.url, {
    subdomains: cfg.subs,
    maxZoom: cfg.maxZoom,
    maxNativeZoom: cfg.maxNative || cfg.maxZoom,
    minZoom: 3,
    attribution: cfg.attr,
  })
}

function setLayer(kind) {
  if (!map) return
  if (baseLayer) map.removeLayer(baseLayer)
  if (labelLayer) { map.removeLayer(labelLayer); labelLayer = null }

  baseLayer = makeBase(kind).addTo(map)
  // 卫星图叠一层透明路网标注，路名才看得见
  if (BASEMAPS[kind].labels) {
    labelLayer = L.tileLayer(
      'https://webst0{s}.is.autonavi.com/appmaptile?style=8&x={x}&y={y}&z={z}',
      { subdomains: ['1', '2', '3', '4'], maxZoom: 19, maxNativeZoom: 18, pane: 'labels' }
    ).addTo(map)
  }
  baseLayer.bringToBack && baseLayer.bringToBack()

  layerKind = kind
  document.documentElement.setAttribute('data-layer', kind)
  try { localStorage.setItem(LAYER_KEY, kind) } catch {}

  const btn = document.getElementById('btnSat')
  if (btn) btn.classList.toggle('on', kind === 'satellite')
}

function toggleLayer() {
  const i = LAYER_ORDER.indexOf(layerKind)
  const next = LAYER_ORDER[(i + 1) % LAYER_ORDER.length]
  setLayer(next)
  toast(BASEMAPS[next].name)
}

function initLayer() {
  let k = 'street'
  try { k = localStorage.getItem(LAYER_KEY) || 'street' } catch {}
  if (!BASEMAPS[k]) k = 'street'
  setLayer(k)
}

// ------------------------------------------------------------------ 地图

function initMap() {
  map = L.map('map', {
    zoomControl: false,
    attributionControl: true,
    preferCanvas: true,
  }).setView([25.82, 114.93], 15)

  // 自定义图层：卫星标注要压在瓦片上方、标记下方
  map.createPane('labels')
  map.getPane('labels').style.zIndex = 400
  map.getPane('labels').style.pointerEvents = 'none'

  initLayer()

  // 用户手工拖动后停止跟随
  map.on('dragstart', () => {
    if (follow) {
      follow = false
      $('btnFollow').setAttribute('aria-pressed', 'false')
    }
  })
}

function cssVar(name, fallback) {
  try {
    const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
    return v || fallback
  } catch { return fallback }
}

function pinIcon(kind, text) {
  const cls = kind === 'me' ? 'me' : 'dev'
  const emoji = kind === 'me' ? '📍' : '📱'
  const bg = cssVar(kind === 'me' ? '--me' : '--dev', kind === 'me' ? '#4da3ff' : '#f778ba')
  return L.divIcon({
    className: '',
    html: `<div class="pin ${cls}">
      <div class="pulse"></div>
      <div class="heart" style="background:${bg}">${emoji}</div>
      ${text ? `<div class="label">${escapeHtml(text)}</div>` : ''}
    </div>`,
    iconSize: [38, 38],
    iconAnchor: [19, 19],
  })
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
  ))
}

// ------------------------------------------------------------------ 渲染

function render() {
  const me = state.me
  const devs = state.devices || []
  const first = devs[0]

  // 我的标记
  if (me && me.lat != null) {
    const latlng = [me.lat, me.lon]
    if (!meMarker) {
      meMarker = L.marker(latlng, {
        icon: pinIcon('me', '我'),
        zIndexOffset: 500,
        interactive: true,
      }).addTo(map)
      meMarker.on('click', () => showMeDetail())
    } else {
      meMarker.setLatLng(latlng)
      meMarker.setIcon(pinIcon('me', '我'))
    }
  } else if (meMarker) {
    map.removeLayer(meMarker)
    meMarker = null
  }

  // 设备标记
  devMarkers.forEach((m) => map.removeLayer(m))
  devMarkers = []
  devs.forEach((d, i) => {
    if (d.lat == null) return
    const m = L.marker([d.lat, d.lon], {
      icon: pinIcon('dev', d.name),
      zIndexOffset: 400 - i,
    }).addTo(map)
    m.on('click', () => showDeviceDetail(d))
    devMarkers.push(m)
  })

  // 连线
  if (linkLine) { map.removeLayer(linkLine); linkLine = null }
  if (me && me.lat != null && first && first.lat != null) {
    linkLine = L.polyline([[me.lat, me.lon], [first.lat, first.lon]], {
      color: cssVar('--dim', '#5b6b80'), weight: 2, dashArray: '5 7', opacity: 0.8,
    }).addTo(map)
  }

  // 视野
  const pts = []
  if (me && me.lat != null) pts.push([me.lat, me.lon])
  devs.forEach((d) => { if (d.lat != null) pts.push([d.lat, d.lon]) })

  if (firstFit && pts.length) {
    if (pts.length > 1) {
      map.fitBounds(L.latLngBounds(pts).pad(0.35), { animate: false })
    } else {
      map.setView(pts[0], 16, { animate: false })
    }
    firstFit = false
  } else if (follow && me && me.lat != null) {
    map.setView([me.lat, me.lon], map.getZoom(), { animate: true })
  }

  renderSheet()
  renderBanner()
}

function renderSheet() {
  const devs = state.devices || []
  if (activeIdx >= devs.length) activeIdx = 0
  const first = devs[activeIdx]
  const dist = first ? first.distance : null
  const f = fmtDist(dist)

  $('distValue').textContent = f.v
  $('distUnit').textContent = f.u

  if (first) {
    if (first.distance != null) {
      $('distDir').textContent = `${arrow(first.bearing)} ${first.direction || ''}`
    } else {
      $('distDir').textContent = '无定位'
    }
    $('distAt').textContent = `设备 ${relAge(first.located_at)}`
  } else {
    $('distDir').textContent = '—'
    $('distAt').textContent = '没有设备'
  }

  renderDeviceList()

  // 图例
  const items = []
  items.push(`<div class="item"><span class="sw" style="background:${CFG.meColor}"></span>
    我 <span class="val">${state.me ? (state.me.sourceLabel || state.me.source) : '未知'}</span></div>`)
  devs.forEach((d) => {
    items.push(`<div class="item"><span class="sw" style="background:${CFG.devColor}"></span>
      ${escapeHtml(d.name)} <span class="val">${d.online === 1 ? '在线' : '离线'}</span></div>`)
  })
  $('legend').innerHTML = items.join('')
}

let activeIdx = 0

/** 底部卡片里的设备列表，可点切换。 */
function renderDeviceList() {
  const box = $('devList')
  if (!box) return
  const devs = state.devices || []
  if (!devs.length) {
    box.innerHTML = ''
    return
  }
  box.innerHTML = devs.map((d, i) => {
    const f = fmtDist(d.distance)
    const dist = d.distance != null ? `${f.v} ${f.u}` : '—'
    const meta = [
      d.carrier || '',
      d.sim1 ? 'SIM' : '',
      d.batteryLevel ? `电量 ${d.batteryLevel}` : '',
    ].filter(Boolean).join(' · ') || (d.address || '').slice(0, 18)
    const icon = d.platform === 'oppo' ? '📲' : '📱'
    const tag = d.platform === 'oppo' ? 'OPPO' : 'vivo'
    return `<div class="dev-row${i === activeIdx ? ' active' : ''}" data-idx="${i}">
      <div class="dev-ico">${icon}</div>
      <div class="dev-info">
        <div class="dev-name">${escapeHtml(d.name)} <span class="plat">${tag}</span></div>
        <div class="dev-meta">${escapeHtml(meta)}</div>
      </div>
      <div class="dev-dist">${dist}</div>
      <div class="dev-dot ${d.online === 1 ? 'on' : 'off'}"></div>
    </div>`
  }).join('')

  box.querySelectorAll('[data-idx]').forEach((row) => {
    row.onclick = () => {
      activeIdx = parseInt(row.dataset.idx, 10)
      const d = state.devices[activeIdx]
      renderSheet()
      if (d && d.lat != null) {
        follow = false
        $('btnFollow').setAttribute('aria-pressed', 'false')
        map.setView([d.lat, d.lon], Math.max(map.getZoom(), 16), { animate: true })
      }
      showDeviceDetail(d)
    }
  })
}

function renderBanner() {
  const b = $('banner')
  const me = state.me
  if (me && me.precision === 'coarse') {
    b.innerHTML = `我的位置来自 <b>${escapeHtml(me.detail || '粗略来源')}</b>，只能看大概。
      点这里用地图链接设定准确位置 →`
    b.classList.remove('hidden')
  } else {
    b.classList.add('hidden')
  }
}

// ------------------------------------------------------------------ 面板

function openPanel(title, html) {
  $('panelTitle').textContent = title
  $('panelBody').innerHTML = html
  $('panel').classList.remove('hidden')
}
function closePanel() { $('panel').classList.add('hidden') }

function kv(k, v) {
  return `<div class="kv"><span class="k">${escapeHtml(k)}</span>
    <span class="v">${escapeHtml(v == null || v === '' ? '—' : String(v))}</span></div>`
}

function showDeviceDetail(d) {
  const f = fmtDist(d.distance)
  const battery = d.batteryLevel
    ? `${d.batteryLevel}${d.charging ? ' · 充电中' : ''}${d.lowBattery ? ' · 低电量' : ''}${d.powerSaving ? ' · 省电模式' : ''}`
    : '—'
  const sim = [d.sim1, d.sim2].filter(Boolean).join(' / ') || '—'
  const net = d.carrier || d.netType
    ? `${d.carrier || ''} ${(d.netType || '').toUpperCase()}`.trim()
    : '—' 
  const accent = d.distance != null ? `<span class="ok-t">${f.v} ${f.u}</span>` : '<span class="warn-t">无数据</span>'
  openPanel(d.name, `
    ${kv('平台', d.platform === 'oppo' ? 'OPPO 云服务' : 'vivo 云服务')}
    ${kv('状态', d.online === 1 ? '在线' : '离线')}
    ${kv('距离', d.distance != null ? `${f.v} ${f.u}` : '—')}
    ${kv('方位', d.direction ? `${arrow(d.bearing)} ${d.direction}（${Math.round(d.bearing)}°）` : '—')}
    ${kv('地点', d.address)}
    ${kv('坐标', d.lat != null ? `${d.lat.toFixed(6)}, ${d.lon.toFixed(6)}` : '—')}
    ${kv('精度', d.radius ? `±${Math.round(d.radius)} 米` : '—')}
    ${kv('最后定位', relAge(d.located_at))}
    ${kv('电量', battery)}
    ${kv('SIM 卡', sim)}
    ${kv('网络', net)}
    <h4>操作</h4>
    <div class="theme-row">
      <button class="theme-opt" id="opNav">导航过去</button>
      <button class="theme-opt" id="opRing">让设备响铃</button>
    </div>
    <button class="action ghost" id="opCalib" style="width:100%;margin-top:9px">
      我的位置不准？点这里校准</button>
    <button class="action ghost" id="opTrack" style="width:100%;margin-top:9px">
      显示历史轨迹</button>
  `)
  const nav = $('opNav'); if (nav) nav.onclick = () => navigateTo(d)
  const ring = $('opRing'); if (ring) ring.onclick = ringDevice
  const tr = $('opTrack'); if (tr) tr.onclick = toggleTrack
  const cb = $('opCalib'); if (cb) cb.onclick = openCalibrate
}

function showMeDetail() {
  const me = state.me
  if (!me) return
  openPanel('我的位置', `
    ${kv('坐标', `${me.lat.toFixed(6)}, ${me.lon.toFixed(6)}`)}
    ${kv('来源', me.source)}
    ${kv('精度', `±${Math.round(me.accuracy || 0)} 米`)}
    ${kv('说明', me.detail)}
    <h4>操作</h4>
    <div class="theme-row">
      <button class="theme-opt" id="panelLocate">重新定位</button>
      <button class="theme-opt" id="panelCalib">校准偏移</button>
    </div>
    <button class="action ghost" id="panelHere" style="width:100%;margin-top:9px">
      手动粘贴地图链接</button>
  `)
  const lb = $('panelLocate')
  if (lb) lb.onclick = () => { closePanel(); locateNow() }
  const cb2 = $('panelCalib')
  if (cb2) cb2.onclick = () => { closePanel(); openCalibrate() }
  const btn = $('panelHere')
  if (btn) btn.onclick = () => { closePanel(); openHereModal() }
}

async function showDiagnose() {
  openPanel('设置与诊断', appearanceHtml() + '<h4>位置来源</h4><p class="hint">正在检查…</p>')
  bindAppearance()
  try {
    const r = await fetch(API.diagnose).then((x) => x.json())
    const s = r.sources || {}
    const label = { manual: '手动设定', page: '浏览器定位', adb: '系统定位', ip: 'IP 归属地' }
    let html = '<h4>我的位置来源</h4>'
    for (const k of ['manual', 'page', 'adb', 'ip']) {
      const v = s[k]
      if (!v) continue
      html += kv(label[k] || k, `${v.ok ? '✓' : '✗'} ${v.detail}`)
    }
    html += '<h4>登录态</h4>'
    const h = r.cookie_age_h
    html += kv('Cookie 缓存', h == null ? '未缓存' : `${h.toFixed(1)} 小时（约剩 ${Math.max(0, 336 - h).toFixed(0)} 小时）`)
    html += `<h4>App</h4>`
    html += kv('运行方式', appInfo().mode)
    html += kv('版本', appInfo().version)
    if (appInfo().built) html += kv('构建时间', appInfo().built)

    html += `<h4>操作</h4><button class="action" id="panelLogin">从 Edge 重新获取登录态</button>`
    openPanel('诊断', html)
    const b = $('panelLogin')
    if (b) b.onclick = async () => {
      b.textContent = '正在获取…'
      try {
        const x = await fetch(API.login, { method: 'POST' }).then((t) => t.json())
        toast(x.ok ? '登录态已更新' : (x.error || '获取失败'))
      } catch { toast('获取失败') }
      b.textContent = '从 Edge 重新获取登录态'
    }
  } catch (e) {
    openPanel('诊断', `<p class="bad-t">${escapeHtml(String(e))}</p>`)
  }
}

// ------------------------------------------------------------------ 交互

function openHereModal() {
  $('modal').classList.remove('hidden')
  $('hereError').classList.add('hidden')
  const ta = $('hereInput')
  ta.value = ''
  setTimeout(() => ta.focus(), 120)
}
function closeHereModal() { $('modal').classList.add('hidden') }

async function saveHere() {
  const text = $('hereInput').value.trim()
  if (!text) return
  const btn = $('btnHereSave')
  btn.disabled = true
  btn.textContent = '保存中…'
  try {
    const r = await fetch(API.here, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text }),
    }).then((x) => x.json())
    if (r.ok) {
      closeHereModal()
      toast('已设定我的位置')
      follow = true
      $('btnFollow').setAttribute('aria-pressed', 'true')
      firstFit = true
      await load(true)
    } else {
      $('hereError').textContent = r.error || '解析失败'
      $('hereError').classList.remove('hidden')
    }
  } catch (e) {
    $('hereError').textContent = '保存失败'
    $('hereError').classList.remove('hidden')
  } finally {
    btn.disabled = false
    btn.textContent = '保存'
  }
}

async function load(force) {
  setStatus('load')
  try {
    const r = await fetch(API.state(force)).then((x) => x.json())
    if (!r.ok) {
      setStatus('err')
      const b = $('banner')
      b.innerHTML = `读取失败：${escapeHtml(r.error || '未知错误')}`
      b.classList.remove('hidden')
      return
    }
    state = r.data
    state.fetchedAt = r.data.fetched_at
    if (state.me) {
      state.me.sourceLabel = ({ manual: '手动', page: '页面', adb: '系统', ip: 'IP' })[state.me.source] || state.me.source
    }
    if (state.me) lastMe = state.me
    setStatus('ok')
    render()
    maybeAutoLocate()
  } catch (e) {
    setStatus('err')
    toast('连接不上服务')
  }
}

/**
 * 手动点「定位」：强制重新问一次系统位置。
 * 重置重试计数，清掉「已完成」标记，让结果一定覆盖旧值。
 */
async function locateNow() {
  if (!window.NativeLoc) {
    toast('网页版请允许浏览器定位')
    return
  }
  toast('定位中…')
  autoLocateDone = false
  autoLocateTries = 0
  const r = await locateNative()
  if (!r || !r.ok) {
    toast(r && r.reason ? r.reason : '定位失败')
    // 失败时给出手动兜底入口
    if (confirm('取不到系统位置。要手动粘贴地图链接设定吗？')) openHereModal()
    return
  }
  try {
    await fetch('/api/locate-save', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        lat: r.lat, lon: r.lon,
        accuracy: r.accuracy || 30,
        source: r.provider || 'gps',
      }),
    })
    autoLocateDone = true
    follow = true
    if ($('btnFollow')) $('btnFollow').setAttribute('aria-pressed', 'true')
    firstFit = true
    await load(true)
    toast('已更新我的位置')
  } catch {
    toast('保存位置失败')
  }
}

let autoLocateTries = 0
const AUTO_LOCATE_MAX = 4     // 失败后最多重试几次
let autoLocateDone = false

/**
 * 自动用手机定位确定"我"的位置。
 *
 * 规则：
 *  - 打开 App 就试，失败会退避重试，不再"一次失败就永远放弃"
 *  - 只要当前来源不是系统定位（manual/ip/无），就会去取
 *  - 拿到就覆盖，让距离立刻准
 */
async function maybeAutoLocate() {
  if (autoLocateDone) return
  if (!window.NativeLoc) return
  if (autoLocateTries >= AUTO_LOCATE_MAX) return

  // 手动设定的位置优先：用户明确指定了坐标就别用 GPS 覆盖他
  const me = state.me
  const src = me && me.source
  if (src === 'manual') {
    autoLocateDone = true
    return
  }
  // 已经是系统定位了就不用再取
  if (src === 'gps' || src === 'network' || src === 'fused' || src === 'passive') {
    autoLocateDone = true
    return
  }

  autoLocateTries++
  const r = await locateNative()
  if (!r || !r.ok) {
    // 失败：退避后再试
    const delay = Math.min(30000, 3000 * autoLocateTries)
    setTimeout(maybeAutoLocate, delay)
    return
  }

  try {
    const res = await fetch('/api/locate-save', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        lat: r.lat, lon: r.lon,
        accuracy: r.accuracy || 50,
        source: r.provider || 'gps',
      }),
    }).then((x) => x.json())
    if (res.ok) {
      autoLocateDone = true
      toast('已定位' + (r.provider ? `（${r.provider}）` : ''))
      follow = true
      if ($('btnFollow')) $('btnFollow').setAttribute('aria-pressed', 'true')
      firstFit = true
      await load(true)
    }
  } catch {
    setTimeout(maybeAutoLocate, 5000)
  }
}

function bindUI() {
  $('btnRefresh').onclick = () => { toast('刷新中'); load(true) }

  $('btnRecenter').onclick = () => {
    const pts = []
    if (state.me && state.me.lat != null) pts.push([state.me.lat, state.me.lon])
    ;(state.devices || []).forEach((d) => { if (d.lat != null) pts.push([d.lat, d.lon]) })
    if (!pts.length) return toast('还没有坐标')
    if (pts.length > 1) map.fitBounds(L.latLngBounds(pts).pad(0.35))
    else map.setView(pts[0], 16)
  }

  $('btnLocate').onclick = locateNow
  $('banner').onclick = locateNow

  $('btnFollow').onclick = () => {
    follow = !follow
    $('btnFollow').setAttribute('aria-pressed', follow ? 'true' : 'false')
    if (follow && state.me && state.me.lat != null) {
      map.setView([state.me.lat, state.me.lon], map.getZoom(), { animate: true })
    }
  }

  $('btnMore').onclick = showDiagnose
  $('btnAccount').onclick = openAccounts
  $('btnAccClose').onclick = closeAccPanel
  $('btnLoginClose').onclick = closeLogin
  $('btnGrabEdge').onclick = async () => {
    $('loginBar').classList.remove('hidden')
    $('loginBarText').textContent = '正在从 Edge 读取…'
    const r = await fetch(ACC_API.save, { method: 'POST' }).then((x) => x.json())
    if (r.ok) { toast('已导入'); closeLogin(); openAccounts() }
    else { $('loginBar').classList.add('hidden'); toast(r.error || '导入失败') }
  }
  $('btnPanelClose').onclick = closePanel
  $('btnHereCancel').onclick = closeHereModal
  $('btnHereSave').onclick = saveHere

  const gps = $('btnGps')
  if (gps) {
    gps.onclick = async () => {
      gps.disabled = true
      gps.textContent = '正在定位…'
      try {
        const r = await locateNative()
        if (r && r.ok) {
          $('hereInput').value = `${r.lat.toFixed(6)},${r.lon.toFixed(6)}`
          const src = r.provider ? `（${r.provider}，±${Math.round(r.accuracy)}m）` : ''
          toast('已填入系统定位' + src)
        } else {
          toast((r && r.reason) || '拿不到定位')
        }
      } finally {
        gps.textContent = '📍 用这台手机的定位'
        gps.disabled = false
      }
    }
  }

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) load(true)
  })
}



/** 当前运行环境与版本，用来确认装的是哪个包。 */
function appInfo() {
  if (window.AppBuild) {
    try {
      return {
        mode: '原生 App',
        version: window.AppBuild.version(),
        built: window.AppBuild.buildTime(),
      }
    } catch {}
  }
  return { mode: '网页版', version: 'web', built: '' }
}

/** 位置校准：先判断坐标系，再按方向微调。 */
function openCalibrate() {
  const conv = (window.AppCoord && window.AppCoord.needsConvert)
    ? window.AppCoord.needsConvert() : true
  const brand = (window.AppCoord && window.AppCoord.brand)
    ? window.AppCoord.brand() : '未知机型'

  openPanel('校准我的位置', `
    <h4>坐标系</h4>
    <p class="hint">机型：${escapeHtml(brand)}<br>
      当前判定：<b>${conv ? '需要转换（WGS-84→GCJ-02）' : '不转换（已是 GCJ-02）'}</b><br>
      如果蓝点整体偏了约 500~800 米，切换这个选项。</p>
    <button class="action" id="calToggle">
      ${conv ? '改为「不转换」' : '改为「需要转换」'}</button>
    <h4 style="margin-top:18px">微调（每次 30 米）</h4>
    <p class="hint">坐标基本对但差一点时用这个。</p>
    <p class="hint">点下面的方向键，把蓝点挪到正确位置。每次 30 米，改完自动保存。</p>
    <div style="display:grid;grid-template-columns:repeat(3,1fr);gap:8px;max-width:240px;margin:16px auto">
      <div></div>
      <button class="action" data-off="0,30">↑ 北</button>
      <div></div>
      <button class="action" data-off="-30,0">← 西</button>
      <button class="action" data-off="0,0" id="calReset">归零</button>
      <button class="action" data-off="0,-30">→ 东</button>
      <div></div>
      <button class="action" data-off="30,0">↓ 南</button>
      <div></div>
    </div>
    <div id="calInfo" class="hint" style="text-align:center"></div>
  `)
  const body = $('panelBody')
  const tg = $('calToggle')
  if (tg) {
    tg.onclick = async () => {
      const now = window.AppCoord.needsConvert()
      window.AppCoord.setNeedsConvert(!now)
      toast(now ? '已改为不转换' : '已改为需要转换')
      closePanel()
      autoLocateDone = false
      autoLocateTries = 0
      await load(true)
      setTimeout(maybeAutoLocate, 500)
    }
  }
  let N = calib.north || 0, E = calib.east || 0
  const info = () => {
    const el = $('calInfo')
    if (el) el.textContent = `当前偏移：南北 ${N > 0 ? '+' : ''}${N} 米，东西 ${E > 0 ? '+' : ''}${E} 米`
  }
  info()
  body.querySelectorAll('[data-off]').forEach((b) => {
    b.onclick = async () => {
      const [dn, de] = b.dataset.off.split(',').map(Number)
      if (b.id === 'calReset') { N = 0; E = 0 } else { N += dn; E += de }
      calib = { north: N, east: E }
      info()
      await fetch('/api/offset', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ north: N, east: E }),
      })
      await load(true)
    }
  })
}

let calib = {}

function appearanceHtml() {
  const t = themeMode
  const l = layerKind
  return `<h4>外观</h4>
    <div class="theme-row">
      <button class="theme-opt" data-theme="auto" aria-pressed="${t === 'auto'}">跟随系统</button>
      <button class="theme-opt" data-theme="light" aria-pressed="${t === 'light'}">亮色</button>
      <button class="theme-opt" data-theme="dark" aria-pressed="${t === 'dark'}">暗色</button>
    </div>
    <h4>底图</h4>
    <div class="theme-row">
      <button class="theme-opt" data-layer="street" aria-pressed="${l === 'street'}">标准</button>
      <button class="theme-opt" data-layer="satellite" aria-pressed="${l === 'satellite'}">卫星</button>
    </div>
    <div class="theme-row">
      <button class="theme-opt" data-layer="dark" aria-pressed="${l === 'dark'}">暗色</button>
      <button class="theme-opt" data-layer="gray" aria-pressed="${l === 'gray'}">灰度</button>
    </div>`
}

function bindAppearance() {
  const body = $('panelBody')
  body.querySelectorAll('[data-theme]').forEach((b) => {
    b.onclick = () => {
      applyTheme(b.dataset.theme)
      body.querySelectorAll('[data-theme]').forEach((x) =>
        x.setAttribute('aria-pressed', String(x.dataset.theme === b.dataset.theme)))
    }
  })
  body.querySelectorAll('[data-layer]').forEach((b) => {
    b.onclick = () => {
      setLayer(b.dataset.layer)
      body.querySelectorAll('[data-layer]').forEach((x) =>
        x.setAttribute('aria-pressed', String(x.dataset.layer === b.dataset.layer)))
    }
  })
}

// ------------------------------------------------------------------ 账号

const ACC_API = {
  list: '/api/accounts',
  detail: '/api/account',
  switch: '/api/account/switch',
  save: '/api/account/save',
  import: '/api/account/import',
  del: '/api/account/delete',
  rename: '/api/account/rename',
}

async function openAccounts() {
  openAccPanel('<p class="hint">正在读取…</p>')
  try {
    const [list, detail] = await Promise.all([
      fetch(ACC_API.list).then((r) => r.json()),
      fetch(ACC_API.detail).then((r) => r.json()).catch(() => null),
    ])
    renderAccounts(list, detail)
  } catch (e) {
    openAccPanel(`<p class="bad-t">读取失败：${escapeHtml(String(e))}</p>`)
  }
}

function openAccPanel(html) {
  $('accBody').innerHTML = html
  $('accPanel').classList.remove('hidden')
}
function closeAccPanel() { $('accPanel').classList.add('hidden') }

function renderAccounts(list, detail) {
  const accs = (list && list.accounts) || []
  const prof = (detail && detail.profile) || null

  let html = ''

  if (prof) {
    html += `<h4>当前登录</h4>
      <div class="acc-item">
        <div class="acc-avatar">${escapeHtml((prof.name || '?').slice(0, 1))}</div>
        <div class="acc-main">
          <div class="acc-name">${escapeHtml(prof.name || 'vivo 账号')}</div>
          <div class="acc-sub">${escapeHtml(prof.phone || prof.email || '')}
            · ${detail.device_count || 0} 台设备</div>
        </div>
      </div>`
  } else if (detail && detail.error) {
    html += `<h4>当前登录</h4>
      <p class="warn-t">${escapeHtml(detail.error)}</p>`
  }

  html += `<h4>账号列表（${accs.length}）</h4>`
  if (!accs.length) {
    html += `<p class="hint">还没有保存的账号，点下面的按钮登录。</p>`
  } else {
    accs.forEach((a) => {
      const left = Math.max(0, 336 - (a.age_h || 0))
      html += `<div class="acc-item">
        <div class="acc-avatar">${escapeHtml((a.name || '?').slice(0, 1))}</div>
        <div class="acc-main">
          <div class="acc-name">${escapeHtml(a.name || 'vivo 账号')}</div>
          <div class="acc-sub">剩 ${left.toFixed(0)} 小时${a.has_auth ? '' : ' · 登录态缺失'}</div>
        </div>
        ${a.current
          ? '<span class="acc-badge">使用中</span>'
          : `<button class="acc-del" data-switch="${escapeHtml(a.id)}">切换</button>`}
        <button class="acc-del" data-del="${escapeHtml(a.id)}">删除</button>
      </div>`
    })
  }

  html += `<h4>添加账号</h4>
    <div class="login-btns">
      <button class="action primary" id="loginVivo">＋ 登录 vivo</button>
      <button class="action primary oppo" id="loginOppo">＋ 登录 OPPO</button>
    </div>

    <h4>迁移到其它手机</h4>
    <p class="hint">导出这份登录信息，在新手机上导入，就不用重新登录。</p>
    <div class="theme-row">
      <button class="theme-opt" id="accExport">导出</button>
      <button class="theme-opt" id="accImport">导入</button>
    </div>
    <textarea id="accBlob" rows="4" placeholder="导出的内容会出现在这里；导入时把内容粘贴到这里再点导入"
      style="margin-top:9px;display:none"></textarea>
    <button class="action primary" id="accImportGo" style="width:100%;margin-top:9px;display:none">确认导入</button>`

  openAccPanel(html)

  // 事件
  const sw = $('accBody').querySelectorAll('[data-switch]')
  sw.forEach((b) => {
    b.onclick = async () => {
      const id = b.dataset.switch
      const r = await fetch(ACC_API.switch, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id }),
      }).then((x) => x.json())
      if (r.ok) {
        toast('已切换账号')
        firstFit = true
        closeAllPanels()
        await load(true)
      } else toast(r.error || '切换失败')
    }
  })

  const del = $('accBody').querySelectorAll('[data-del]')
  del.forEach((b) => {
    b.onclick = async () => {
      const id = b.dataset.del
      if (!confirm('删除这个账号的登录信息？')) return
      await fetch(ACC_API.del, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id }),
      })
      toast('已删除')
      openAccounts()
    }
  })

  const exp = $('accExport')
  if (exp) {
    exp.onclick = async () => {
      const list = await fetch(ACC_API.list).then((r) => r.json())
      const ids = (list.accounts || []).map((a) => a.id)
      if (!ids.length) return toast('没有账号可导出')
      const blob = await fetch('/api/account/export', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ ids }),
      }).then((r) => r.json())
      if (!blob.ok) return toast(blob.error || '导出失败')
      const ta = $('accBlob')
      ta.style.display = 'block'
      ta.value = blob.blob
      ta.select()
      try { document.execCommand('copy') } catch {}
      toast('已导出并复制，发到新手机')
    }
  }

  const imp = $('accImport')
  if (imp) {
    imp.onclick = () => {
      const ta = $('accBlob')
      ta.style.display = 'block'
      ta.value = ''
      $('accImportGo').style.display = 'block'
      ta.focus()
    }
  }

  const go = $('accImportGo')
  if (go) {
    go.onclick = async () => {
      const blob = ($('accBlob').value || '').trim()
      if (!blob) return toast('先粘贴导出的内容')
      const r = await fetch('/api/account/import-blob', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ blob }),
      }).then((x) => x.json())
      if (r.ok) { toast(`已导入 ${r.count} 个账号`); openAccounts() }
      else toast(r.error || '导入失败')
    }
  }

  const lv = $('loginVivo')
  if (lv) lv.onclick = () => openPlatformLogin('vivo')
  const lo = $('loginOppo')
  if (lo) lo.onclick = () => openPlatformLogin('oppo')
  const edge = $('accEdge')
  if (edge && window.AppBuild && window.AppBuild.platform
      && window.AppBuild.platform() === 'android') {
    edge.style.display = 'none'   // 原生版不需要外部浏览器
  }
  if (edge) {
    edge.onclick = async () => {
      edge.textContent = '正在读取 Edge…'
      const r = await fetch(ACC_API.save, { method: 'POST' }).then((x) => x.json())
      edge.textContent = '从 Edge 导入当前登录的账号'
      if (r.ok) { toast('已导入账号'); openAccounts() }
      else toast(r.error || '导入失败')
    }
  }
}

function closeAllPanels() {
  closePanel()
  closeAccPanel()
}

// 内置登录页
const LOGIN_URL = {
  vivo: 'https://passport.vivo.com.cn/v3/web/login/authorize?client_id=218&redirect_uri=https://find.vivo.com.cn/h5/home',
  oppo: 'https://id.heytap.com/v3/auth/login?bizAppKey=RDYndWw4gAXbAT3YTTLaCw&callback=https%3A%2F%2Fcloud.heytap.com%2Ffindindex.html',
}
const LOGIN_DONE = {
  vivo: /find\.vivo\.com/,
  oppo: /cloud\.heytap\.com|pagemodule/,
}

let loginPlatform = 'vivo'

/** 按平台打开官方登录页；登录成功后自动抓 Cookie 保存。 */
function openPlatformLogin(platform) {
  loginPlatform = platform

  // App 内：直接用主 WebView 打开登录页，避开 iframe 的各种限制
  if (window.AppNav && window.AppNav.open) {
    try {
      localStorage.setItem('pendingLogin', platform)
      // 原生侧记下平台，登录完成后自动带回主页
      if (window.AppNav.platform) window.AppNav.platform(platform)
      window.AppNav.open(LOGIN_URL[platform])
      return
    } catch {}
  }

  $('loginModal').classList.remove('hidden')
  $('loginBar').classList.add('hidden')
  $('loginTitle').textContent = platform === 'oppo' ? '登录 OPPO 账号' : '登录 vivo 账号'
  const f = $('loginFrame')
  f.src = LOGIN_URL[platform]

  clearInterval(openLogin._t)
  openLogin._t = setInterval(checkLogin, 1500)

  window.__onLoginSaved = (res) => {
    if (res && (res.id || res.ok)) {
      toast(loginPlatform === 'oppo' ? 'OPPO 账号已保存' : 'vivo 账号已保存')
      closeLogin()
      openAccounts()
    } else {
      $('loginBar').classList.add('hidden')
      toast((res && res.error) || '保存失败')
    }
  }
}

function openLogin() {
  openPlatformLogin('vivo')
}

/** "a=1; b=2" → [{name,value,domain,...}] */
function parseCookieString(str) {
  const out = []
  ;(str || '').split(';').forEach((p) => {
    const s = p.trim()
    if (!s) return
    const i = s.indexOf('=')
    if (i <= 0) return
    const name = s.slice(0, i).trim()
    const value = s.slice(i + 1).trim()
    if (!name) return
    const isCsrf = name === 'vivo_yun_csrftoken'
    out.push({ name, value, domain: '.vivo.com.cn', path: '/', secure: true })
    if (name.startsWith('vivo_account_cookie_iqoo')) {
      out.push({ name, value, domain: 'webcloud.vivo.com.cn', path: '/', secure: true })
      out.push({ name, value, domain: 'find.vivo.com.cn', path: '/', secure: true })
    }
  })
  return out
}

function closeLogin() {
  $('loginModal').classList.add('hidden')
  clearInterval(openLogin._t)
  const f = $('loginFrame')
  if (f) f.src = 'about:blank'
}

async function checkLogin() {
  const f = $('loginFrame')
  let href = ''
  try { href = f.contentWindow.location.href || '' } catch { href = '' }
  if (!href || href === 'about:blank') return
  if (!LOGIN_DONE[loginPlatform].test(href)) return

  $('loginBar').classList.remove('hidden')
  $('loginBarText').textContent = '登录成功，正在保存…'
  clearInterval(openLogin._t)

  if (loginPlatform === 'oppo') {
    return saveOppoLogin(f)
  }
  return saveVivoLogin(f)
}

/** vivo：交给原生桥或后端 */
async function saveVivoLogin(frame) {
  // App 内：直接从 WebView 的 CookieManager 读，不受同源限制
  let cookie = ''
  if (window.AppCookie && window.AppCookie.vivo) {
    try { cookie = window.AppCookie.vivo() || '' } catch { cookie = '' }
  }
  if (!cookie) {
    try { cookie = frame.contentWindow.document.cookie || '' } catch { cookie = '' }
  }
  if (cookie) {
    if (window.AppLogin && window.AppLogin.submit) {
      window.AppLogin.submit(cookie, '')
      return
    }
    try {
      const r = await fetch('/api/account/import', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ cookies: parseCookieString(cookie) }),
      }).then((x) => x.json())
      if (r.ok) { toast('账号已保存'); closeLogin(); openAccounts(); return }
    } catch {}
  }
  try {
    const r = await fetch(ACC_API.save, { method: 'POST' }).then((x) => x.json())
    if (r.ok) { toast('账号已保存'); closeLogin(); openAccounts() }
    else { $('loginBar').classList.add('hidden'); toast(r.error || '保存失败') }
  } catch {
    $('loginBar').classList.add('hidden')
  }
}

/** OPPO：把 cookie 串和 TOKENKEY 交给后端 */
async function saveOppoLogin(frame) {
  let cookie = ''
  if (window.AppCookie && window.AppCookie.oppo) {
    try { cookie = window.AppCookie.oppo() || '' } catch { cookie = '' }
  }
  if (!cookie) {
    try { cookie = frame.contentWindow.document.cookie || '' } catch { cookie = '' }
  }

  const tkMatch = /TOKENKEY=([^;]+)/.exec(cookie || '')
  const tk = tkMatch ? tkMatch[1] : ''

  if (!cookie) {
    // 跨域读不到时，让后端从浏览器调试口抓
    try {
      const r = await fetch('/api/oppo/grab', { method: 'POST' }).then((x) => x.json())
      if (r.ok) { toast('OPPO 账号已保存'); closeLogin(); openAccounts(); return }
      $('loginBar').classList.add('hidden')
      toast(r.error || '读不到 Cookie')
    } catch {
      $('loginBar').classList.add('hidden')
      toast('读不到 Cookie')
    }
    return
  }
  try {
    const r = await fetch('/api/oppo/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ cookies: cookie, tokenkey: tk }),
    }).then((x) => x.json())
    if (r.ok) { toast('OPPO 账号已保存'); closeLogin(); openAccounts() }
    else { $('loginBar').classList.add('hidden'); toast(r.error || '保存失败') }
  } catch {
    $('loginBar').classList.add('hidden')
  }
}

/** "a=1; b=2" → [{name,value,domain,...}] */
function parseCookieString(str) {
  const out = []
  ;(str || '').split(';').forEach((p) => {
    const s = p.trim()
    if (!s) return
    const i = s.indexOf('=')
    if (i <= 0) return
    const name = s.slice(0, i).trim()
    const value = s.slice(i + 1).trim()
    if (!name) return
    const isCsrf = name === 'vivo_yun_csrftoken'
    out.push({ name, value, domain: '.vivo.com.cn', path: '/', secure: true })
    if (name.startsWith('vivo_account_cookie_iqoo')) {
      out.push({ name, value, domain: 'webcloud.vivo.com.cn', path: '/', secure: true })
      out.push({ name, value, domain: 'find.vivo.com.cn', path: '/', secure: true })
    }
  })
  return out
}

function closeLogin() {
  $('loginModal').classList.add('hidden')
  clearInterval(openLogin._t)
  const f = $('loginFrame')
  if (f) f.src = 'about:blank'
}

async function checkLogin() {
  const f = $('loginFrame')
  let href = ''
  try { href = f.contentWindow.location.href || '' } catch { href = '' }
  if (!href || href === 'about:blank') return
  if (!/find\.vivo\.com/.test(href)) return

  $('loginBar').classList.remove('hidden')
  $('loginBarText').textContent = '登录成功，正在保存账号…'
  clearInterval(openLogin._t)

  // 1) App 内：交给原生桥
  if (window.AppLogin && window.AppLogin.submit) {
    let cookie = ''
    try { cookie = f.contentWindow.document.cookie || '' } catch { cookie = '' }
    // 跨域读不到时，退回从主文档（同站）取
    if (!cookie) {
      try { cookie = document.cookie || '' } catch { cookie = '' }
    }
    if (cookie && cookie.length > 0) {
      window.AppLogin.submit(cookie, '')
      return
    }
    $('loginBarText').textContent = '读不到登录态，请在浏览器里登录后导入'
    $('loginBar').classList.add('hidden')
    toast('读不到 Cookie')
    return
  }

  // 2) 网页版：让后端从浏览器调试口抓
  try {
    const r = await fetch(ACC_API.save, { method: 'POST' }).then((x) => x.json())
    if (r.ok) { toast('账号已保存'); closeLogin(); openAccounts() }
    else { $('loginBar').classList.add('hidden'); toast(r.error || '保存失败') }
  } catch {
    $('loginBar').classList.add('hidden')
  }
}


// ------------------------------------------------------------------ 官方功能

let trackLayer = null

/** 拉取历史轨迹并画在地图上。 */
async function toggleTrack() {
  if (trackLayer) {
    map.removeLayer(trackLayer)
    trackLayer = null
    toast('已隐藏轨迹')
    return
  }
  toast('正在取轨迹…')
  try {
    const r = await fetch('/api/history').then((x) => x.json())
    if (!r.ok) return toast(r.error || '取轨迹失败')
    const pts = (r.points || []).filter((p) => p.lat != null)
    if (!pts.length) return toast('没有轨迹点')

    const line = pts.map((p) => [p.lat, p.lon])
    trackLayer = L.layerGroup()
    L.polyline(line, {
      color: cssVar('--dev', '#f778ba'),
      weight: 3,
      opacity: 0.65,
      dashArray: '6 8',
    }).addTo(trackLayer)
    pts.forEach((p, i) => {
      const isLast = i === 0
      L.circleMarker([p.lat, p.lon], {
        radius: isLast ? 6 : 4,
        color: cssVar('--dev', '#f778ba'),
        fillColor: cssVar('--dev', '#f778ba'),
        fillOpacity: isLast ? 0.95 : 0.55,
        weight: 2,
      }).addTo(trackLayer).bindPopup(
        `${escapeHtml(p.address || '')}<br>${relAge(p.time)}`)
    })
    trackLayer.addTo(map)
    if (line.length > 1) map.fitBounds(L.latLngBounds(line).pad(0.25))
    toast(`已显示 ${pts.length} 个轨迹点`)
  } catch (e) {
    toast('取轨迹失败')
  }
}

/** 设备响铃。 */
async function ringDevice() {
  toast('正在发送响铃…')
  try {
    const r = await fetch('/api/ring', { method: 'POST' }).then((x) => x.json())
    toast(r.ok ? (r.msg || '已响铃') : (r.error || '发送失败'))
  } catch {
    toast('发送失败')
  }
}

/** 打开系统地图导航到设备。 */
function navigateTo(d) {
  if (!d || d.lat == null) return toast('设备没有定位')
  const name = encodeURIComponent(d.name || '设备')
  // 高德 URI
  const uri = `androidamap://navi?sourceApplication=devicemap&lat=${d.lat}&lon=${d.lon}`
      + `&dev=0&style=2&poiname=${name}`
  try {
    window.location.href = uri
    setTimeout(() => {
      // 没装高德就退回通用 geo:
      window.location.href = `geo:${d.lat},${d.lon}?q=${d.lat},${d.lon}(${name})`
    }, 800)
  } catch {
    toast('打开地图失败')
  }
}


// ------------------------------------------------------------------ 底部卡片拖拽

/** 底部卡片：往上拖展开，往下拖收起。 */
function initSheetDrag() {
  const sheet = $('sheet')
  const grab = sheet && sheet.querySelector('.grabber')
  if (!sheet || !grab) return

  let startY = 0
  let startTrans = 0
  let dragging = false
  const COLLAPSED = 150   // 收起时露出的高度

  grab.addEventListener('touchstart', (e) => {
    dragging = true
    startY = e.touches[0].clientY
    const m = /translateY\((-?[\d.]+)px\)/.exec(sheet.style.transform || '')
    startTrans = m ? parseFloat(m[1]) : 0
    sheet.style.transition = 'none'
  }, { passive: true })

  grab.addEventListener('touchmove', (e) => {
    if (!dragging) return
    const dy = e.touches[0].clientY - startY
    let t = startTrans + dy
    const maxDown = sheet.offsetHeight - COLLAPSED
    t = Math.max(-sheet.offsetHeight + COLLAPSED, Math.min(maxDown, t))
    sheet.style.transform = `translateY(${t}px)`
    e.preventDefault()
  }, { passive: false })

  grab.addEventListener('touchend', () => {
    if (!dragging) return
    dragging = false
    sheet.style.transition = ''
    const m = /translateY\((-?[\d.]+)px\)/.exec(sheet.style.transform || '')
    const t = m ? parseFloat(m[1]) : 0
    const maxDown = sheet.offsetHeight - COLLAPSED
    // 拖过一半就切换状态
    if (t > maxDown / 2) {
      sheet.style.transform = `translateY(${maxDown}px)`   // 收起
    } else {
      sheet.style.transform = ''                            // 展开
    }
  })

  // 点一下把手也能切换
  grab.addEventListener('click', () => {
    const m = /translateY\((-?[\d.]+)px\)/.exec(sheet.style.transform || '')
    const t = m ? parseFloat(m[1]) : 0
    sheet.style.transform = t > 10 ? '' : `translateY(${sheet.offsetHeight - COLLAPSED}px)`
  })
}

// ------------------------------------------------------------------ 启动

/** 从登录页回到 App 时，自动抓取并保存 Cookie。 */
async function checkPendingLogin() {
  let p = null
  try { p = localStorage.getItem('pendingLogin') } catch {}
  if (!p) return
  const cookie = (window.AppCookie && window.AppCookie.all)
    ? (window.AppCookie.all() || '') : ''
  if (!cookie) {
    try { localStorage.removeItem('pendingLogin') } catch {}
    return
  }
  try { localStorage.removeItem('pendingLogin') } catch {}

  if (p === 'oppo') {
    const tkm = /TOKENKEY=([^;]+)/.exec(cookie)
    const tk = tkm ? tkm[1] : ''
    try {
      const r = await fetch('/api/oppo/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ cookies: cookie, tokenkey: tk }),
      }).then((x) => x.json())
      toast(r.ok ? 'OPPO 账号已保存' : (r.error || 'OPPO 保存失败'))
      if (r.ok) load(true)
    } catch { toast('OPPO 保存失败') }
  } else {
    if (window.AppLogin && window.AppLogin.submit) {
      window.AppLogin.submit(cookie, '')
    } else {
      try {
        await fetch('/api/account/import', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ cookies: parseCookieString(cookie) }),
        })
        toast('vivo 账号已保存')
        load(true)
      } catch {}
    }
  }
}

/** App 实时推来的位置，直接更新地图和距离。 */
window.__onLiveLocation = async (r) => {
  if (!r || !r.ok) return
  // 抖动过滤：移动不到 8 米不刷新
  if (lastLive && lastLive.lat != null) {
    const d = haversineM(lastLive.lat, lastLive.lon, r.lat, r.lon)
    if (d < 8) return
  }
  lastLive = r
  try {
    await fetch('/api/locate-save', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        lat: r.lat, lon: r.lon,
        accuracy: r.accuracy || 30,
        source: r.provider || 'gps',
      }),
    })
    autoLocateDone = true
    await load(true)
  } catch {}
}

let lastLive = null

/** 快速两点距离（米），只用于抖动过滤。 */
function haversineM(a, b, c, d) {
  const R = 6371008.8, rad = Math.PI / 180
  const p1 = a * rad, p2 = c * rad
  const dp = p2 - p1, dl = (d - b) * rad
  const x = Math.sin(dp / 2) ** 2 + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) ** 2
  return 2 * R * Math.asin(Math.min(1, Math.sqrt(x)))
}

function boot() {
  const info = appInfo()
  const vt = document.getElementById('verTag')
  if (vt) vt.textContent = info.mode === '原生 App' ? 'v' + info.version : 'web'

  initTheme()
  initMap()
  initSheetDrag()
  checkPendingLogin()
  // 打开就尝试定位，不等数据回来
  setTimeout(maybeAutoLocate, 800)
  bindUI()
  load(true)
  timer = setInterval(() => {
    if (!document.hidden) load(false)
  }, CFG.refreshMs)

  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.register('/sw.js').catch(() => {})
  }
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', boot)
} else {
  boot()
}
