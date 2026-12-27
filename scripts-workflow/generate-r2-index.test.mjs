import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'

import {
  buildReleaseManifest,
  collectAssets,
  compareSemver,
  detectAbi,
  detectModule,
  parseSemver,
  renderHtml,
  renderIndexFromManifest,
  validateExistingManifest,
} from './generate-r2-index.mjs'

const BASE = 'https://ss.clipbin.app'

function apkAsset(tag, name, module, abi, sha256 = `${name}-sha`) {
  return {
    name,
    module,
    abi,
    ext: 'APK',
    size: 1024 * 1024,
    sizeFormatted: '1.00 MB',
    sha256,
    url: `${BASE}/releases/${tag}/${encodeURIComponent(name)}`,
  }
}

const v = (n) => `5.3.5-wp.${n}`
const mobileArm64 = (n, sha) =>
  apkAsset(`v${v(n)}`, `shadowsocks-mobile-${v(n)}-arm64-v8a.apk`, 'mobile', 'arm64-v8a', sha)
const mobileArmv7 = (n, sha) =>
  apkAsset(`v${v(n)}`, `shadowsocks-mobile-${v(n)}-armeabi-v7a.apk`, 'mobile', 'armeabi-v7a', sha)
const mobileX64 = (n, sha) =>
  apkAsset(`v${v(n)}`, `shadowsocks-mobile-${v(n)}-x86_64.apk`, 'mobile', 'x86_64', sha)
const mobileUni = (n, sha) =>
  apkAsset(`v${v(n)}`, `shadowsocks-mobile-${v(n)}-universal.apk`, 'mobile', 'universal', sha)
const tvArm64 = (n, sha) =>
  apkAsset(`v${v(n)}`, `shadowsocks-tv-${v(n)}-arm64-v8a.apk`, 'tv', 'arm64-v8a', sha)

function buildResult(version, assets, existingManifest) {
  return buildReleaseManifest({
    assets,
    tag: `v${version}`,
    version,
    buildTime: `2026-12-27T00:00:00Z`,
    baseUrl: BASE,
    existingManifest,
  })
}

const build = (n, assets, existingManifest) =>
  buildResult(v(n), assets, existingManifest).manifest

test('detectModule and detectAbi classify APK filenames accurately', () => {
  assert.equal(detectModule('shadowsocks-mobile-5.3.5-arm64-v8a.apk'), 'mobile')
  assert.equal(detectModule('shadowsocks-tv-5.3.5-arm64-v8a.apk'), 'tv')
  assert.equal(detectAbi('shadowsocks-mobile-5.3.5-arm64-v8a.apk'), 'arm64-v8a')
  assert.equal(detectAbi('shadowsocks-mobile-5.3.5-armeabi-v7a.apk'), 'armeabi-v7a')
  assert.equal(detectAbi('shadowsocks-mobile-5.3.5-x86_64.apk'), 'x86_64')
  assert.equal(detectAbi('shadowsocks-mobile-5.3.5-x86.apk'), 'x86')
  assert.equal(detectAbi('shadowsocks-mobile-5.3.5-universal.apk'), 'universal')
})

test('parseSemver and compareSemver handle stable and prerelease versions', () => {
  assert.ok(parseSemver('v5.3.5'))
  assert.ok(parseSemver('5.3.5-wp.12'))
  assert.equal(parseSemver('dev-abc'), null)
  assert.equal(compareSemver('5.3.5', '5.3.5-wp.1'), 1)
  assert.equal(compareSemver('5.3.5-wp.2', '5.3.5-wp.10'), -1)
  assert.equal(compareSemver('5.3.6', '5.3.5'), 1)
})

test('first run without existing releases.json publishes current assets and history', () => {
  const m = build(1, [mobileArm64(1), mobileUni(1)], null)
  assert.equal(m.tag, `v${v(1)}`)
  assert.equal(m.assets.length, 2)
  assert.equal(m.modules.mobile.length, 2)
  assert.equal(m.modules.tv.length, 0)
  assert.equal(m.history.length, 1)
  assert.equal(m.history[0].tag, `v${v(1)}`)
})

test('partial mobile release keeps tv slot from previous tag', () => {
  const prev = build(1, [mobileArm64(1), mobileArmv7(1), tvArm64(1)], null)
  const m = build(2, [mobileArm64(2), mobileX64(2)], prev)
  assert.equal(m.version, v(2))
  assert.equal(m.modules.mobile.length, 3)
  assert.equal(m.modules.tv.length, 1)
  assert.equal(m.modules.tv[0].tag, `v${v(1)}`)
  assert.equal(m.history.length, 2)
  assert.equal(m.history[0].tag, `v${v(2)}`)
  assert.equal(m.history[1].tag, `v${v(1)}`)
})

test('same-tag rerun replaces matching slot and preserves other slots', () => {
  const prev = build(2, [mobileArm64(2, 'old-sha'), mobileUni(2)], null)
  const m = build(2, [mobileArm64(2, 'new-sha')], prev)
  assert.equal(m.assets.length, 2)
  assert.equal(m.assets.find((a) => a.abi === 'arm64-v8a').sha256, 'new-sha')
  assert.ok(m.assets.find((a) => a.abi === 'universal'))
})

test('older-version publish that would change nothing fails closed', () => {
  const current = build(5, [mobileArm64(5)], null)
  assert.throws(
    () => build(4, [mobileArm64(4)], current),
    (err) => err.message.includes('mobile:arm64-v8a:APK keeps 5.3.5-wp.5'),
  )
})

test('malformed existing releases.json fails instead of being overwritten', () => {
  assert.throws(() => validateExistingManifest({ version: v(1) }))
  assert.throws(() =>
    validateExistingManifest({
      version: v(1),
      tag: `v${v(1)}`,
      assets: [{ name: 'x.apk' }],
    }),
  )
  assert.throws(() => build(2, [mobileArm64(2)], { assets: 'nope' }))
})

test('non-SemVer release version is rejected', () => {
  assert.throws(
    () => buildResult('dev-abc', [mobileArm64(1)], null),
    /not valid SemVer/,
  )
})

test('collectAssets reads APK files and computes SHA256', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'ss-r2-test-'))
  try {
    fs.writeFileSync(path.join(tmpDir, 'shadowsocks-mobile-5.3.5-arm64-v8a.apk'), 'apk-bytes')
    fs.writeFileSync(path.join(tmpDir, 'SHA256SUMS.txt'), 'ignored')
    const assets = collectAssets(tmpDir, BASE, 'v5.3.5')
    assert.equal(assets.length, 1)
    assert.equal(assets[0].module, 'mobile')
    assert.equal(assets[0].abi, 'arm64-v8a')
    assert.equal(assets[0].ext, 'APK')
    assert.match(assets[0].sha256, /^[0-9a-f]{64}$/)
    assert.equal(
      assets[0].url,
      `${BASE}/releases/v5.3.5/shadowsocks-mobile-5.3.5-arm64-v8a.apk`,
    )
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true })
  }
})

test('renderHtml and renderIndexFromManifest render Shadowsocks Android page with checksums and history', () => {
  const m = build(2, [mobileArm64(2), tvArm64(2)], build(1, [mobileArm64(1)], null))
  const html = renderIndexFromManifest(m)
  assert.equal(html, renderHtml(m))
  assert.ok(html.includes('Shadowsocks Android'))
  assert.ok(html.includes('arm64-v8a'))
  assert.ok(html.includes('Android TV'))
  assert.ok(html.includes('SHA256SUMS.txt'))
  assert.ok(html.includes('版本历史'))
})
