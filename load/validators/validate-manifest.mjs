#!/usr/bin/env node
// Валидатор environment manifest П18. Без зависимостей.
// Проверяет: обязательные поля и типы (упрощённая проверка по схеме
// load/schema/environment-manifest.schema.json), согласованность
// referenceEquivalent с фактическими значениями (правило: любое отличие от
// эталона → referenceEquivalent=false и запись в differencesFromReference).
//
// Usage: node load/validators/validate-manifest.mjs <path-to-environment-manifest.json>

import { readFileSync } from 'node:fs';

export function validateManifest(manifest) {
  const errors = [];
  const warnings = [];

  const requireString = (obj, key, where) => {
    if (typeof obj[key] !== 'string' || obj[key].length === 0) errors.push(`${where}.${key}: missing or not a non-empty string`);
  };
  const requireNumber = (obj, key, where) => {
    if (typeof obj[key] !== 'number' || !Number.isFinite(obj[key])) errors.push(`${where}.${key}: missing or not a number`);
  };

  if (manifest.manifestVersion !== '1') errors.push('manifestVersion must be "1"');
  if (manifest.kind !== 'p18-environment-manifest') errors.push('kind must be "p18-environment-manifest"');
  requireString(manifest, 'runId', 'root');
  requireString(manifest, 'collectedAt', 'root');
  if (Number.isNaN(Date.parse(manifest.collectedAt))) errors.push('collectedAt: not a date-time');

  const ref = manifest.reference || {};
  requireNumber(ref, 'vcpus', 'reference');
  requireNumber(ref, 'ramBytes', 'reference');
  if (typeof ref.diskRotational !== 'boolean') errors.push('reference.diskRotational: missing boolean');
  if (typeof ref.externalNetworkClosed !== 'boolean') errors.push('reference.externalNetworkClosed: missing boolean');
  requireNumber(ref, 'sourceTaskCount', 'reference');

  const host = manifest.host || {};
  requireString(host, 'hostname', 'host');
  const cpu = host.cpu || {};
  requireString(cpu, 'model', 'host.cpu');
  requireNumber(cpu, 'vcpus', 'host.cpu');
  const mem = host.memory || {};
  requireNumber(mem, 'totalBytes', 'host.memory');
  if (!Array.isArray(host.disks) || host.disks.length === 0) errors.push('host.disks: missing or empty');
  else host.disks.forEach((d, i) => {
    requireString(d, 'name', `host.disks[${i}]`);
    if (typeof d.rotational !== 'boolean') errors.push(`host.disks[${i}].rotational: missing boolean`);
    requireNumber(d, 'sizeBytes', `host.disks[${i}]`);
  });

  requireString(manifest.docker || {}, 'serverVersion', 'docker');

  if (!Array.isArray(manifest.images) || manifest.images.length === 0) errors.push('images: missing or empty');
  else manifest.images.forEach((img, i) => {
    requireString(img, 'service', `images[${i}]`);
    requireString(img, 'image', `images[${i}]`);
    requireString(img, 'imageId', `images[${i}]`);
    if (typeof img.pinned !== 'boolean') errors.push(`images[${i}].pinned: missing boolean`);
    if (!img.pinned) warnings.push(`images[${i}] (${img.service}) is not pinned by repo digest`);
  });

  if (!Array.isArray(manifest.containers) || manifest.containers.length === 0) errors.push('containers: missing or empty');
  else manifest.containers.forEach((c, i) => {
    requireString(c, 'service', `containers[${i}]`);
    requireString(c, 'containerName', `containers[${i}]`);
  });

  const k6 = manifest.k6 || {};
  requireString(k6, 'image', 'k6');
  requireString(k6, 'version', 'k6');
  if (!k6.image || k6.image.indexOf('@sha256:') === -1) errors.push('k6.image must be pinned by digest (@sha256:...)');
  if (!k6.scriptSha256 || Object.keys(k6.scriptSha256).length === 0) errors.push('k6.scriptSha256: missing or empty');

  const ds = manifest.dataset || {};
  requireString(ds, 'manifestPath', 'dataset');
  requireString(ds, 'sha256', 'dataset');
  requireString(ds, 'datasetVersion', 'dataset');
  requireNumber(ds, 'sourceTaskCount', 'dataset');

  const net = manifest.network || {};
  requireString(net, 'composeProject', 'network');
  requireString(net, 'networkName', 'network');
  if (typeof net.internal !== 'boolean') errors.push('network.internal: missing boolean');
  const ext = net.externalAccess || {};
  if (typeof ext.checked !== 'boolean') errors.push('network.externalAccess.checked: missing boolean');
  if (!['blocked', 'open', 'unknown'].includes(ext.result)) errors.push('network.externalAccess.result must be blocked|open|unknown');

  if (typeof manifest.referenceEquivalent !== 'boolean') errors.push('referenceEquivalent: missing boolean');
  if (!Array.isArray(manifest.differencesFromReference)) errors.push('differencesFromReference: missing array');

  // Согласованность правила referenceEquivalent=false при отличии.
  const recomputed = [];
  if (typeof cpu.vcpus === 'number' && cpu.vcpus !== ref.vcpus) recomputed.push(`cpu: actual ${cpu.vcpus} vCPU, reference ${ref.vcpus} vCPU`);
  if (typeof mem.totalBytes === 'number' && mem.totalBytes !== ref.ramBytes) recomputed.push(`ram: actual differs from reference ${ref.ramBytes} bytes`);
  if (Array.isArray(host.disks) && host.disks.some((d) => d.rotational === true)) recomputed.push('disk: rotational disk present (reference: SSD)');
  if (!(ext.checked === true && ext.result === 'blocked')) recomputed.push(`external network: result=${ext.result}, checked=${ext.checked} (reference: closed/blocked)`);
  if (typeof ds.sourceTaskCount === 'number' && ds.sourceTaskCount !== ref.sourceTaskCount) recomputed.push(`dataset sourceTaskCount=${ds.sourceTaskCount}, reference ${ref.sourceTaskCount}`);
  if (Array.isArray(manifest.images)) {
    for (const img of manifest.images) if (img.pinned === false) recomputed.push(`image ${img.service}: no repo digest (unpinned local build)`);
  }
  const recomputedEquivalent = recomputed.length === 0;
  if (recomputedEquivalent !== manifest.referenceEquivalent) {
    errors.push(
      `referenceEquivalent=${manifest.referenceEquivalent} contradicts actual environment (recomputed=${recomputedEquivalent}); differences: ${recomputed.join(' | ') || 'none'}`
    );
  }
  if (!manifest.referenceEquivalent && manifest.differencesFromReference.length === 0) {
    errors.push('referenceEquivalent=false requires non-empty differencesFromReference');
  }

  return { errors: errors, warnings: warnings, recomputedDifferences: recomputed };
}

const isMain = process.argv[1] && import.meta.url === `file://${process.argv[1]}`;
if (isMain) {
  const file = process.argv[2];
  if (!file) {
    console.error('usage: node load/validators/validate-manifest.mjs <environment-manifest.json>');
    process.exit(2);
  }
  const manifest = JSON.parse(readFileSync(file, 'utf8'));
  const result = validateManifest(manifest);
  for (const w of result.warnings) console.log(`WARN: ${w}`);
  for (const e of result.errors) console.log(`FAIL: ${e}`);
  if (result.errors.length === 0) {
    console.log(`PASS: ${file} (referenceEquivalent=${manifest.referenceEquivalent})`);
    process.exit(0);
  }
  console.log(`INVALID: ${result.errors.length} error(s)`);
  process.exit(1);
}
