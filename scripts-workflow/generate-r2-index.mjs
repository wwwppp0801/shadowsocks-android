#!/usr/bin/env node
import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const APK_EXTENSIONS = ['.apk']
const MAX_HISTORY_ENTRIES = 20

const ABI_ORDER = {
  'arm64-v8a': 0,
  'armeabi-v7a': 1,
  universal: 2,
  x86_64: 3,
  x86: 4,
}

const ABI_LABELS = {
  'arm64-v8a': 'ARM64（推荐，绝大多数现代手机/平板）',
  'armeabi-v7a': 'ARMv7（32 位老旧设备）',
  universal: '通用版（包含全部架构，体积较大）',
  x86_64: 'x86_64（模拟器 / 少数 Intel 设备）',
  x86: 'x86（32 位模拟器 / 老旧 Intel 设备）',
}

/**
 * Parse a SemVer 2.0.0 version string (with optional leading `v`).
 * Returns null if the string is not a valid SemVer core + optional prerelease.
 */
export function parseSemver(raw) {
  if (typeof raw !== 'string') return null
  const trimmed = raw.trim().replace(/^v/i, '')
  const withoutBuild = trimmed.split('+')[0]
  const match = /^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$/.exec(withoutBuild)
  if (!match) return null

  const major = Number(match[1])
  const minor = Number(match[2])
  const patch = Number(match[3])
  const prerelease = match[4]
    ? match[4].split('.').map((id) => (/^\d+$/.test(id) ? Number(id) : id))
    : []

  return { major, minor, patch, prerelease }
}

/**
 * Compare two SemVer 2.0.0 strings.
 * Returns -1 if a < b, 0 if a == b, 1 if a > b.
 */
export function compareSemver(a, b) {
  const pa = parseSemver(a)
  const pb = parseSemver(b)
  if (!pa || !pb) {
    throw new Error(`Invalid SemVer comparison: "${a}" vs "${b}"`)
  }

  for (const key of ['major', 'minor', 'patch']) {
    if (pa[key] !== pb[key]) {
      return pa[key] < pb[key] ? -1 : 1
    }
  }

  const aPre = pa.prerelease
  const bPre = pb.prerelease
  if (aPre.length === 0 && bPre.length === 0) return 0
  if (aPre.length === 0) return 1
  if (bPre.length === 0) return -1

  const len = Math.max(aPre.length, bPre.length)
  for (let i = 0; i < len; i += 1) {
    if (i >= aPre.length) return -1
    if (i >= bPre.length) return 1
    const ai = aPre[i]
    const bi = bPre[i]
    if (ai === bi) continue

    const aNum = typeof ai === 'number'
    const bNum = typeof bi === 'number'
    if (aNum && bNum) return ai < bi ? -1 : 1
    if (aNum && !bNum) return -1
    if (!aNum && bNum) return 1
    return ai < bi ? -1 : 1
  }

  return 0
}

function parseArgs(argv) {
  const args = {
    artifactsDir: 'artifacts',
    outDir: 'site',
    tag: process.env.RELEASE_TAG || 'dev',
    version: process.env.RELEASE_VERSION || '',
    baseUrl: process.env.R2_BASE_URL || 'https://ss.clipbin.app',
    buildTime: process.env.BUILD_TIME || new Date().toISOString(),
    existingManifest: '',
    fromManifest: '',
  }

  for (let i = 2; i < argv.length; i += 1) {
    const key = argv[i]
    const next = argv[i + 1]
    if (!next) continue
    if (key === '--artifacts-dir') {
      args.artifactsDir = next
      i += 1
    } else if (key === '--out-dir') {
      args.outDir = next
      i += 1
    } else if (key === '--tag') {
      args.tag = next
      i += 1
    } else if (key === '--version') {
      args.version = next
      i += 1
    } else if (key === '--base-url') {
      args.baseUrl = next
      i += 1
    } else if (key === '--build-time') {
      args.buildTime = next
      i += 1
    } else if (key === '--existing-manifest') {
      args.existingManifest = next
      i += 1
    } else if (key === '--from-manifest') {
      args.fromManifest = next
      i += 1
    }
  }

  if (!args.version) {
    args.version = args.tag.replace(/^v/, '')
  }
  args.baseUrl = args.baseUrl.replace(/\/+$/, '')
  return args
}

function getExtension(filename) {
  for (const ext of APK_EXTENSIONS) {
    if (filename.toLowerCase().endsWith(ext.toLowerCase())) {
      return ext
    }
  }
  return null
}

export function detectModule(filename) {
  const lower = filename.toLowerCase()
  if (/(^|[-_])tv([-_.]|$)/.test(lower)) return 'tv'
  return 'mobile'
}

export function detectAbi(filename) {
  const lower = filename.toLowerCase()
  if (lower.includes('arm64-v8a') || lower.includes('arm64') || lower.includes('aarch64')) {
    return 'arm64-v8a'
  }
  if (lower.includes('armeabi-v7a') || lower.includes('armv7')) {
    return 'armeabi-v7a'
  }
  if (lower.includes('x86_64') || lower.includes('amd64')) {
    return 'x86_64'
  }
  if (/(^|[-_])x86([-_.]|$)/.test(lower) || lower.includes('i686')) {
    return 'x86'
  }
  if (lower.includes('universal')) {
    return 'universal'
  }
  return 'universal'
}

function formatBytes(bytes) {
  if (bytes === 0) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB']
  const idx = Math.min(
    Math.floor(Math.log(bytes) / Math.log(1024)),
    units.length - 1,
  )
  const value = bytes / 1024 ** idx
  return `${value.toFixed(idx === 0 ? 0 : 2)} ${units[idx]}`
}

function computeSha256(filePath) {
  const hash = crypto.createHash('sha256')
  const data = fs.readFileSync(filePath)
  hash.update(data)
  return hash.digest('hex')
}

function escapeHtml(str) {
  return String(str)
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;')
}

export function collectAssets(artifactsDir, baseUrl, tag) {
  if (!fs.existsSync(artifactsDir)) {
    throw new Error(`Artifacts directory does not exist: ${artifactsDir}`)
  }

  const entries = fs
    .readdirSync(artifactsDir, { withFileTypes: true })
    .filter((entry) => entry.isFile())
    .map((entry) => entry.name)
    .sort((a, b) => a.localeCompare(b))

  const assets = []
  for (const name of entries) {
    const ext = getExtension(name)
    if (!ext) continue

    const fullPath = path.join(artifactsDir, name)
    const stat = fs.statSync(fullPath)
    const sha256 = computeSha256(fullPath)
    const module = detectModule(name)
    const abi = detectAbi(name)
    const url = `${baseUrl}/releases/${encodeURIComponent(tag)}/${encodeURIComponent(name)}`

    assets.push({
      name,
      module,
      abi,
      ext: ext.replace(/^\./, '').toUpperCase(),
      size: stat.size,
      sizeFormatted: formatBytes(stat.size),
      sha256,
      url,
    })
  }

  return assets
}

function sortByAbi(items) {
  return [...items].sort((a, b) => {
    const orderDiff = (ABI_ORDER[a.abi] ?? 9) - (ABI_ORDER[b.abi] ?? 9)
    if (orderDiff !== 0) return orderDiff
    return a.name.localeCompare(b.name)
  })
}

function groupByModule(assets) {
  return {
    mobile: sortByAbi(assets.filter((a) => a.module === 'mobile')),
    tv: sortByAbi(assets.filter((a) => a.module === 'tv')),
  }
}

function renderArtifactRow(item, tag) {
  const abiLabel = ABI_LABELS[item.abi] || ''
  const recommended = item.abi === 'arm64-v8a'
  return `
          <div class="artifact-row">
            <div class="artifact-main">
              <div class="artifact-title">
                ${abiLabel ? `<span class="artifact-label">${escapeHtml(abiLabel)}</span>` : ''}
                <a class="artifact-link" href="${escapeHtml(item.url)}">${escapeHtml(item.name)}</a>
                <span class="badge">${escapeHtml(item.abi)}</span>
                ${recommended ? '<span class="badge badge-rec">推荐</span>' : ''}
                <span class="badge badge-muted">${escapeHtml(item.ext)}</span>
                ${item.tag && item.tag !== tag ? `<span class="badge badge-muted">${escapeHtml(item.tag)}</span>` : ''}
              </div>
              <div class="artifact-meta">
                <span>大小：<strong>${escapeHtml(item.sizeFormatted || formatBytes(item.size || 0))}</strong></span>
                <span class="sha-wrap">SHA256：<code class="sha">${escapeHtml(item.sha256)}</code></span>
              </div>
            </div>
            <a class="download-btn" href="${escapeHtml(item.url)}">下载</a>
          </div>`
}

function renderArtifactList(items, tag) {
  if (items.length === 0) {
    return '<p class="empty">本次发布暂未提供该模块的安装包。</p>'
  }
  return `<div class="artifact-list">${sortByAbi(items).map((item) => renderArtifactRow(item, tag)).join('\n')}
        </div>`
}

function renderMobileSection(items, tag) {
  return `
      <section class="card" id="mobile">
        <h3>Android 手机 / 平板（Mobile）</h3>
        <p class="muted">适用于 Android 6.0（API 23）及以上设备。绝大多数近年的手机和平板请直接下载 <strong>arm64-v8a</strong> 版本；如不确定设备架构，可选择 <strong>universal</strong> 通用版。</p>
        ${renderArtifactList(items, tag)}
        <ul class="notes">
          <li>首次安装非应用商店 APK 时，需在系统设置中允许浏览器或文件管理器「安装未知应用」。</li>
          <li>覆盖升级时请确保签名一致；从 Google Play 或其他来源切换安装前需先备份配置并卸载旧版。</li>
        </ul>
      </section>`
}

function renderTvSection(items, tag) {
  if (items.length === 0) return ''
  return `
      <section class="card" id="tv">
        <h3>Android TV</h3>
        <p class="muted">专为大屏电视与电视盒子优化的 Leanback 界面版本（freedom 渠道）。</p>
        ${renderArtifactList(items, tag)}
        <ul class="notes">
          <li>可通过 U 盘拷贝到电视安装，或使用 <code>adb install shadowsocks-tv-*.apk</code> 推送安装。</li>
        </ul>
      </section>`
}

function renderHistory(history) {
  if (!Array.isArray(history) || history.length === 0) return ''
  const rows = history
    .map((entry) => {
      const checksumsUrl =
        entry.checksumsUrl ||
        (entry.baseUrl && entry.tag
          ? `${entry.baseUrl}/releases/${encodeURIComponent(entry.tag)}/SHA256SUMS.txt`
          : '')
      const assetCount = Array.isArray(entry.assets) ? entry.assets.length : 0
      return `
          <li>
            <strong>${escapeHtml(entry.tag)}</strong>
            <span class="muted">（v${escapeHtml(entry.version)} · ${escapeHtml(entry.buildTime || '')}${assetCount ? ` · ${assetCount} 个 APK` : ''}）</span>
            ${checksumsUrl ? ` — <a href="${escapeHtml(checksumsUrl)}">SHA256SUMS.txt</a>` : ''}
          </li>`
    })
    .join('')
  return `
      <section class="card" id="history">
        <h3>版本历史</h3>
        <ul class="notes">${rows}
        </ul>
      </section>`
}

function renderChecksums(assets) {
  const dirs = new Map()
  for (const { url } of assets) {
    const match = /^(.*\/releases\/([^/]+))\/[^/]+$/.exec(url)
    if (match) dirs.set(match[1], decodeURIComponent(match[2]))
  }
  const sums = [...dirs]
    .sort((a, b) => a[1].localeCompare(b[1]))
    .map(
      ([dir, t]) =>
        `<li><a href="${escapeHtml(`${dir}/SHA256SUMS.txt`)}">${escapeHtml(t)} / SHA256SUMS.txt</a></li>`,
    )
    .join('')
  return `
      <section class="card" id="verify">
        <h3>校验下载文件</h3>
        <p class="muted">每个 APK 旁都列出了 SHA256 哈希值。下载后可核对校验值，确认文件完整未被篡改。</p>
        <ul class="notes">
          <li>Linux / macOS：<code>sha256sum './文件名.apk'</code> 或 <code>shasum -a 256 './文件名.apk'</code></li>
          <li>Windows（PowerShell）：<code>Get-FileHash -LiteralPath '.\\文件名.apk' -Algorithm SHA256</code></li>
        </ul>
        ${sums ? `<p class="muted">校验清单：</p><ul class="notes">${sums}</ul>` : ''}
        <p class="muted">机器可读清单：<a href="./releases.json">releases.json</a></p>
      </section>`
}

export function renderHtml(manifest) {
  const { version, tag, buildTime } = manifest
  const modules = groupByModule(manifest.assets)

  const quickItems = [
    {
      item: modules.mobile.find((a) => a.abi === 'arm64-v8a'),
      label: 'Mobile · arm64-v8a（推荐）',
    },
    {
      item: modules.mobile.find((a) => a.abi === 'universal'),
      label: 'Mobile · universal 通用版',
    },
    {
      item: modules.mobile.find((a) => a.abi === 'armeabi-v7a'),
      label: 'Mobile · armeabi-v7a',
    },
    {
      item: modules.tv.find((a) => a.abi === 'arm64-v8a') || modules.tv[0],
      label: 'Android TV',
    },
  ]

  const quickLinks = quickItems
    .filter(({ item }) => Boolean(item))
    .map(
      ({ item, label }) =>
        `<a class="quick-btn" href="${escapeHtml(item.url)}"><strong>${escapeHtml(label)}</strong><span>${escapeHtml(item.sizeFormatted || '')}</span></a>`,
    )
    .join('\n          ')

  return `<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Shadowsocks Android 下载 · ${escapeHtml(tag)}</title>
  <meta name="description" content="Shadowsocks Android 官方签名 APK 下载页，提供 arm64-v8a、armeabi-v7a、x86_64、universal 及校验清单。" />
  <style>
    :root {
      color-scheme: light dark;
      --bg: #f6f8fa;
      --card: #ffffff;
      --border: #d8dee4;
      --text: #1f2328;
      --muted: #656d76;
      --accent: #2563eb;
      --accent-hover: #1d4ed8;
      --badge-bg: #eff6ff;
      --badge-text: #1d4ed8;
      --rec-bg: #dcfce7;
      --rec-text: #166534;
      --code-bg: #f3f4f6;
    }
    @media (prefers-color-scheme: dark) {
      :root {
        --bg: #0d1117;
        --card: #161b22;
        --border: #30363d;
        --text: #e6edf3;
        --muted: #8b949e;
        --accent: #3b82f6;
        --accent-hover: #60a5fa;
        --badge-bg: #1e293b;
        --badge-text: #93c5fd;
        --rec-bg: #14532d;
        --rec-text: #86efac;
        --code-bg: #21262d;
      }
    }
    * { box-sizing: border-box; }
    html { scroll-behavior: smooth; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", "Noto Sans CJK SC", Roboto, Helvetica, Arial, sans-serif;
      background: var(--bg);
      color: var(--text);
      line-height: 1.7;
    }
    a { color: var(--accent); }
    .container { max-width: 980px; margin: 0 auto; padding: 2rem 1rem 3rem; }
    header { margin-bottom: 1.5rem; border-bottom: 1px solid var(--border); padding-bottom: 1.25rem; }
    header h1 { margin: 0 0 0.35rem; font-size: 1.9rem; letter-spacing: -0.01em; }
    .lead { margin: 0; color: var(--muted); }
    .version-pill {
      display: inline-block; padding: 0.15rem 0.6rem; border-radius: 999px;
      background: var(--badge-bg); color: var(--badge-text);
      font-weight: 600; font-size: 0.85rem; vertical-align: middle; margin-left: 0.4rem;
    }
    .build-info { color: var(--muted); font-size: 0.85rem; margin-top: 0.5rem; }
    nav.toc { display: flex; flex-wrap: wrap; gap: 0.5rem; margin: 0 0 1.5rem; }
    nav.toc a {
      padding: 0.3rem 0.75rem; border: 1px solid var(--border); border-radius: 999px;
      background: var(--card); color: var(--text); text-decoration: none; font-size: 0.875rem;
    }
    nav.toc a:hover { border-color: var(--accent); color: var(--accent); }
    h2 { font-size: 1.35rem; margin: 2.25rem 0 0.9rem; }
    h3 { margin: 0 0 0.5rem; font-size: 1.15rem; }
    .quick { display: grid; grid-template-columns: repeat(auto-fit, minmax(190px, 1fr)); gap: 0.75rem; }
    .quick-btn {
      display: flex; flex-direction: column; gap: 0.15rem; padding: 0.85rem 1rem;
      border-radius: 10px; background: var(--accent); color: #ffffff; text-decoration: none;
    }
    .quick-btn:hover { background: var(--accent-hover); }
    .quick-btn span { font-size: 0.8rem; opacity: 0.85; }
    .card {
      background: var(--card); border: 1px solid var(--border); border-radius: 12px;
      padding: 1.25rem 1.5rem; margin-bottom: 1.25rem;
    }
    .muted { color: var(--muted); }
    .small { font-size: 0.85rem; }
    .artifact-list { display: flex; flex-direction: column; gap: 0.75rem; margin: 0.75rem 0; }
    .artifact-row {
      display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between;
      gap: 0.75rem; padding: 0.85rem 1rem; border: 1px solid var(--border); border-radius: 8px;
    }
    .artifact-main { min-width: 0; flex: 1 1 320px; }
    .artifact-title { display: flex; flex-wrap: wrap; align-items: center; gap: 0.45rem; margin-bottom: 0.35rem; }
    .artifact-label { font-weight: 700; }
    .artifact-link { color: var(--text); font-weight: 600; text-decoration: none; word-break: break-all; }
    .artifact-link:hover { color: var(--accent); text-decoration: underline; }
    .badge {
      display: inline-block; padding: 0.1rem 0.45rem; border-radius: 6px; font-size: 0.75rem;
      font-weight: 600; background: var(--badge-bg); color: var(--badge-text);
    }
    .badge-rec { background: var(--rec-bg); color: var(--rec-text); }
    .badge-muted { background: var(--code-bg); color: var(--muted); }
    .artifact-meta { display: flex; flex-wrap: wrap; gap: 0.5rem 1rem; font-size: 0.8rem; color: var(--muted); }
    .sha-wrap { word-break: break-all; }
    code {
      font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
      background: var(--code-bg); border-radius: 4px; font-size: 0.85em; padding: 0.1rem 0.35rem;
    }
    code.sha { font-size: 0.75rem; }
    .download-btn {
      display: inline-flex; align-items: center; justify-content: center; padding: 0.5rem 1.1rem;
      border-radius: 8px; background: var(--accent); color: #ffffff; text-decoration: none;
      font-weight: 600; font-size: 0.875rem; white-space: nowrap;
    }
    .download-btn:hover { background: var(--accent-hover); }
    .empty { color: var(--muted); font-size: 0.9rem; margin: 0.5rem 0; }
    .notes { margin: 0.5rem 0 0; padding-left: 1.2rem; }
    .notes li { margin: 0.3rem 0; }
    footer { margin-top: 2.5rem; text-align: center; color: var(--muted); font-size: 0.85rem; }
    @media (max-width: 600px) {
      header h1 { font-size: 1.5rem; }
      .card { padding: 1rem; }
      .download-btn { width: 100%; }
    }
  </style>
</head>
<body>
  <main class="container">
    <header>
      <h1>Shadowsocks Android <span class="version-pill">${escapeHtml(tag)}</span></h1>
      <p class="lead">Android 客户端 APK 下载与 SHA256 校验清单。</p>
      <div class="build-info">版本 ${escapeHtml(version)} · 构建时间 ${escapeHtml(buildTime)}</div>
    </header>

    <nav class="toc" aria-label="目录">
      <a href="#download">快速下载</a>
      <a href="#mobile">手机 / 平板</a>
      ${modules.tv.length > 0 ? '<a href="#tv">Android TV</a>' : ''}
      ${Array.isArray(manifest.history) && manifest.history.length > 0 ? '<a href="#history">版本历史</a>' : ''}
      <a href="#verify">校验与清单</a>
    </nav>

    <h2 id="download">下载安装</h2>
    <div class="quick">
          ${quickLinks}
    </div>
    <p class="muted small">不确定选哪个？绝大多数现代 Android 手机请选择 <code>arm64-v8a</code>，或直接下载 <code>universal</code> 通用版。</p>
    ${renderMobileSection(modules.mobile, tag)}
    ${renderTvSection(modules.tv, tag)}
    ${renderHistory(manifest.history)}
    ${renderChecksums(manifest.assets)}

    <footer>
      Shadowsocks Android · 机器可读清单：<a href="./releases.json">releases.json</a>
    </footer>
  </main>
</body>
</html>
`
}

function assetSlot(asset) {
  return `${asset.module}:${asset.abi}:${asset.ext}`
}

function isAtLeast(version, other) {
  if (!parseSemver(version) || !parseSemver(other)) return true
  return compareSemver(version, other) >= 0
}

export function validateExistingManifest(existing) {
  if (
    !existing ||
    typeof existing !== 'object' ||
    typeof existing.version !== 'string' ||
    typeof existing.tag !== 'string' ||
    !Array.isArray(existing.assets)
  ) {
    throw new Error('Existing releases.json has an unexpected shape')
  }
  for (const asset of existing.assets) {
    for (const field of ['name', 'module', 'abi', 'ext', 'sha256', 'url']) {
      if (typeof asset?.[field] !== 'string' || !asset[field]) {
        throw new Error(
          `Existing releases.json asset is missing "${field}": ${JSON.stringify(asset)}`,
        )
      }
    }
  }
  return existing
}

function buildHistory({ existing, tag, version, buildTime, baseUrl, assets }) {
  const map = new Map()
  if (existing) {
    if (Array.isArray(existing.history)) {
      for (const item of existing.history) {
        if (item && typeof item.tag === 'string' && typeof item.version === 'string') {
          map.set(item.tag, item)
        }
      }
    }
    if (!map.has(existing.tag)) {
      map.set(existing.tag, {
        tag: existing.tag,
        version: existing.version,
        buildTime: existing.buildTime || '',
        checksumsUrl: `${(existing.baseUrl || baseUrl).replace(/\/+$/, '')}/releases/${encodeURIComponent(existing.tag)}/SHA256SUMS.txt`,
        assets: existing.assets
          .filter((a) => !a.tag || a.tag === existing.tag)
          .map((a) => a.name),
      })
    }
  }

  const prevForTag = map.get(tag)
  const assetNames = [...new Set([...(prevForTag?.assets || []), ...assets.map((a) => a.name)])].sort()
  map.set(tag, {
    tag,
    version,
    buildTime,
    checksumsUrl: `${baseUrl}/releases/${encodeURIComponent(tag)}/SHA256SUMS.txt`,
    assets: assetNames,
  })

  return [...map.values()]
    .sort((a, b) => {
      if (parseSemver(a.version) && parseSemver(b.version)) {
        const cmp = compareSemver(b.version, a.version)
        if (cmp !== 0) return cmp
      }
      return String(b.buildTime || '').localeCompare(String(a.buildTime || ''))
    })
    .slice(0, MAX_HISTORY_ENTRIES)
}

/**
 * Each asset slot (module + abi + ext) is owned by whichever release
 * last published it, so a partial build (e.g. mobile-only) preserves other slots.
 */
export function buildReleaseManifest({
  assets,
  tag,
  version,
  buildTime,
  baseUrl,
  existingManifest = null,
}) {
  if (!parseSemver(version)) {
    throw new Error(`Release version is not valid SemVer: "${version}"`)
  }
  const stamped = assets.map((a) => ({ ...a, version, tag, buildTime }))
  if (!existingManifest) {
    return {
      manifest: {
        version,
        tag,
        buildTime,
        baseUrl,
        modules: groupByModule(stamped),
        assets: sortByAbi(stamped),
        history: buildHistory({
          existing: null,
          tag,
          version,
          buildTime,
          baseUrl,
          assets: stamped,
        }),
      },
      replacedSlots: [],
      addedSlots: [...new Set(stamped.map(assetSlot))],
      skippedSlots: [],
    }
  }

  const existing = validateExistingManifest(existingManifest)
  const previous = existing.assets.map((a) => ({
    ...a,
    version: a.version || existing.version,
    tag: a.tag || existing.tag,
    buildTime: a.buildTime || existing.buildTime,
  }))

  const currentSlots = new Map()
  for (const asset of stamped) {
    const slot = assetSlot(asset)
    if (!currentSlots.has(slot)) currentSlots.set(slot, [])
    currentSlots.get(slot).push(asset)
  }
  const previousSlots = new Map()
  for (const asset of previous) {
    const slot = assetSlot(asset)
    if (!previousSlots.has(slot)) previousSlots.set(slot, [])
    previousSlots.get(slot).push(asset)
  }

  const merged = []
  const replacedSlots = []
  const skippedSlots = []
  for (const [slot, items] of previousSlots) {
    if (!currentSlots.has(slot)) {
      merged.push(...items)
      continue
    }
    const newer = items.filter((a) => !isAtLeast(version, a.version))
    if (newer.length === 0) {
      replacedSlots.push(slot)
      continue
    }
    skippedSlots.push({
      slot,
      kept: [...new Set(newer.map((a) => a.version))].join(', '),
    })
    merged.push(...items)
    currentSlots.delete(slot)
  }
  const addedSlots = [...currentSlots.keys()].filter(
    (slot) => !replacedSlots.includes(slot),
  )
  for (const items of currentSlots.values()) merged.push(...items)
  merged.sort((a, b) => a.name.localeCompare(b.name))

  if (replacedSlots.length === 0 && addedSlots.length === 0) {
    throw new Error(
      `Release ${version} would not change the download index: every built slot already holds a newer version (${skippedSlots.map((s) => `${s.slot} keeps ${s.kept}`).join('; ')}). Publish a version that sorts above these in SemVer.`,
    )
  }

  const currentIsLatest = isAtLeast(version, existing.version)
  return {
    manifest: {
      version: currentIsLatest ? version : existing.version,
      tag: currentIsLatest ? tag : existing.tag,
      buildTime: currentIsLatest ? buildTime : existing.buildTime,
      baseUrl,
      modules: groupByModule(merged),
      assets: merged,
      history: buildHistory({
        existing,
        tag,
        version,
        buildTime,
        baseUrl,
        assets: stamped,
      }),
    },
    replacedSlots,
    addedSlots,
    skippedSlots,
  }
}

function loadExistingManifest(filePath) {
  if (!filePath) return null
  return JSON.parse(fs.readFileSync(filePath, 'utf8'))
}

export function renderIndexFromManifest(manifest) {
  validateExistingManifest(manifest)
  if (manifest.assets.length === 0) {
    throw new Error(
      'releases.json lists no assets; refusing to render an empty download page',
    )
  }
  return renderHtml(manifest)
}

function renderFromManifest(args) {
  const html = renderIndexFromManifest(loadExistingManifest(args.fromManifest))
  fs.mkdirSync(args.outDir, { recursive: true })
  const htmlPath = path.join(args.outDir, 'index.html')
  fs.writeFileSync(htmlPath, html, 'utf8')
  console.log(`Rendered ${htmlPath} from ${args.fromManifest}`)
}

function main() {
  const args = parseArgs(process.argv)
  if (args.fromManifest) {
    renderFromManifest(args)
    return
  }
  const assets = collectAssets(args.artifactsDir, args.baseUrl, args.tag)

  if (assets.length === 0) {
    throw new Error(
      `No APK artifacts found in ${args.artifactsDir} (expected ${APK_EXTENSIONS.join(', ')})`,
    )
  }

  const { manifest, replacedSlots, addedSlots, skippedSlots } =
    buildReleaseManifest({
      assets,
      tag: args.tag,
      version: args.version,
      buildTime: args.buildTime,
      baseUrl: args.baseUrl,
      existingManifest: loadExistingManifest(args.existingManifest),
    })

  fs.mkdirSync(args.outDir, { recursive: true })
  const jsonPath = path.join(args.outDir, 'releases.json')
  const htmlPath = path.join(args.outDir, 'index.html')

  fs.writeFileSync(jsonPath, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8')
  fs.writeFileSync(htmlPath, renderHtml(manifest), 'utf8')

  for (const { slot, kept } of skippedSlots) {
    console.log(
      `::warning::Not publishing ${slot} from ${args.version}: download index keeps newer ${kept}`,
    )
  }
  const preserved = manifest.assets.filter((a) => a.tag !== args.tag)
  console.log(
    `Generated ${htmlPath} and ${jsonPath} for ${args.tag} (replaced: ${replacedSlots.join(', ') || 'none'}; added: ${addedSlots.join(', ') || 'none'}; skipped: ${skippedSlots.map((s) => s.slot).join(', ') || 'none'}; preserved from other tags: ${preserved.map((a) => `${a.name}@${a.tag}`).join(', ') || 'none'})`,
  )
}

if (
  process.argv[1] &&
  path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)
) {
  main()
}
