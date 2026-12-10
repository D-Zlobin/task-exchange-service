#!/usr/bin/env node
// Сборщик environment manifest П18: фиксирует фактические CPU/RAM/disk,
// образы (с digest), параметры контейнеров, k6, dataset и сеть ДО начала
// измерения. Вычисляет referenceEquivalent строго: любое отличие от эталона
// (4 vCPU / 8 ГБ RAM / SSD / закрытая внешняя сеть / 5000 заданий) даёт false
// и строку в differencesFromReference. Без зависимостей (node ≥ 18).
//
// Usage: node load/tools/collect-environment.mjs \
//          --run-id <id> --project <compose-project> \
//          --results-dir <run-dir> --dataset-manifest <path> [--repo-root <path>]

import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { networkInterfaces, hostname } from 'node:os';
import { resolve } from 'node:path';

function parseArgs(argv) {
  const args = {};
  for (let i = 2; i < argv.length; i++) {
    if (argv[i].startsWith('--')) args[argv[i].slice(2)] = argv[++i];
  }
  return args;
}

function cmd(bin, argv, opts = {}) {
  try {
    return execFileSync(bin, argv, { encoding: 'utf8', timeout: 20000, ...opts }).trim();
  } catch (e) {
    return null;
  }
}

function sha256(file) {
  return createHash('sha256').update(readFileSync(file)).digest('hex');
}

const args = parseArgs(process.argv);
const runId = args['run-id'] || 'unknown-run';
const project = args['project'] || 'unknown-project';
const resultsDir = resolve(args['results-dir'] || '.');
const repoRoot = resolve(args['repo-root'] || process.cwd());
const datasetPath = args['dataset-manifest']
  ? resolve(args['dataset-manifest'])
  : resolve(repoRoot, 'scripts/demo/dataset-manifest-v1.json');

// --- host -----------------------------------------------------------------
const cpuinfo = readFileSync('/proc/cpuinfo', 'utf8');
const cpuModel = (cpuinfo.match(/model name\s*:\s*(.+)/) || [null, 'unknown'])[1].trim();
const vcpus = (cpuinfo.match(/^processor\s*:/gm) || []).length;
const meminfo = readFileSync('/proc/meminfo', 'utf8');
const memKb = Number((meminfo.match(/MemTotal:\s*(\d+) kB/) || [null, '0'])[1]);
const availKb = Number((meminfo.match(/MemAvailable:\s*(\d+) kB/) || [null, '0'])[1]);

const lsblkOut = cmd('lsblk', ['-d', '-b', '-J', '-o', 'NAME,ROTA,MODEL,SIZE,TYPE']);
let disks = [];
try {
  disks = JSON.parse(lsblkOut)
    .blockdevices.filter((d) => d.type === 'disk')
    .map((d) => ({
      name: d.name,
      rotational: d.rota === true || d.rota === 1,
      model: d.model || null,
      sizeBytes: Number(d.size) || 0,
    }));
  if (disks.length === 0) throw new Error('no type=disk block devices');
} catch (e) {
  disks = [{ name: 'unknown', rotational: true, model: null, sizeBytes: 0 }];
}

// --- docker ---------------------------------------------------------------
const dockerVersion =
  cmd('docker', ['version', '--format', '{{.Server.Version}}']);
const composeVersion = cmd('docker', ['compose', 'version', '--short']);

const SERVICES = ['main-db', 'emulator-db', 'backend', 'emulator', 'frontend'];
const images = [];
const containers = [];
for (const service of SERVICES) {
  const name = `${project}-${service}-1`;
  const inspectOut = cmd('docker', ['inspect', name]);
  let info = null;
  try {
    info = JSON.parse(inspectOut)[0];
  } catch (e) {
    info = null;
  }
  if (!info) continue;
  const imageName = info.Config?.Image || 'unknown';
  const imageId = (info.Image || '').replace(/^sha256:/, '');
  const repoDigestOut = cmd('docker', [
    'inspect',
    '--format',
    '{{index .RepoDigests 0}}',
    imageName,
  ]);
  let repoDigest = null;
  try {
    if (repoDigestOut && repoDigestOut.indexOf('<none>') === -1) repoDigest = repoDigestOut;
  } catch (e) {
    repoDigest = null;
  }
  images.push({
    service: service,
    image: imageName,
    repoDigest: repoDigest,
    imageId: 'sha256:' + imageId,
    pinned: repoDigest !== null,
  });
  const nanoCpus = info.HostConfig?.NanoCpus || 0;
  const memLimit = info.HostConfig?.Memory || 0;
  containers.push({
    service: service,
    containerName: name,
    cpusLimit: nanoCpus > 0 ? nanoCpus / 1e9 : 'unlimited',
    memoryBytesLimit: memLimit > 0 ? memLimit : 0,
    restartPolicy: info.HostConfig?.RestartPolicy?.Name || 'unknown',
  });
}

// --- k6 -------------------------------------------------------------------
const K6_IMAGE = 'grafana/k6@sha256:70af91f86cd8e142e0544a4edaf79835a80033f71974b92edd5ac36fd4442a7b';
const k6LocalImage = 'secreate-load-k6:p18';
const k6Version = cmd('docker', ['run', '--rm', '--entrypoint', 'k6', k6LocalImage, 'version']);
const scriptSha256 = {};
for (const f of ['scenario.js', 'p18-profile.js', 'warmup.js', 'accounts.js', 'uuid.js', 'preflight.js']) {
  scriptSha256['k6/' + f] = sha256(resolve(repoRoot, 'load/k6', f));
}

// --- dataset --------------------------------------------------------------
import { mkdirSync } from 'node:fs';
mkdirSync(resultsDir, { recursive: true });
let dataset = { manifestPath: datasetPath, sha256: null, datasetVersion: 'unknown', seed: 'unknown', sourceTaskCount: -1 };
try {
  const raw = readFileSync(datasetPath, 'utf8');
  const parsed = JSON.parse(raw);
  dataset = {
    manifestPath: datasetPath,
    sha256: sha256(datasetPath),
    copiedTo: `input/dataset-manifest.json`,
    datasetVersion: String(parsed.datasetVersion ?? parsed.dataset?.datasetVersion ?? 'unknown'),
    seed: parsed.seed ?? parsed.dataset?.seed ?? 'unknown',
    sourceTaskCount: Number(parsed.sourceTaskCount ?? parsed.dataset?.sourceTaskCount ?? -1),
  };
} catch (e) {
  dataset.error = 'dataset manifest not readable: ' + e.message;
}

// --- network --------------------------------------------------------------
const networkName = `${project}_default`;
const netInspect = cmd('docker', ['network', 'inspect', networkName]);
let subnet = 'unknown';
let internal = false;
let networkFound = false;
try {
  const net = JSON.parse(netInspect)[0];
  networkFound = true;
  internal = net.Internal === true;
  const cfg = net.IPAM?.Config || [];
  subnet = cfg.length > 0 && cfg[0].Subnet ? cfg[0].Subnet : 'unknown';
} catch (e) {
  subnet = 'unknown';
}

// --- reference equivalence --------------------------------------------------
const externalChecked = networkFound;
const externalResult = networkFound ? (internal ? 'blocked' : 'open') : 'unknown';
const reference = {
  vcpus: 4,
  ramBytes: 8589934592,
  diskRotational: false,
  externalNetworkClosed: true,
  sourceTaskCount: 5000,
};
const differences = [];
if (vcpus !== reference.vcpus) differences.push(`cpu: actual ${vcpus} vCPU, reference ${reference.vcpus} vCPU`);
if (memKb * 1024 !== reference.ramBytes) differences.push(`ram: actual ${Math.round((memKb * 1024) / 1073741824)} GiB, reference 8 GiB`);
if (disks.some((d) => d.rotational)) differences.push('disk: rotational disk present (reference: SSD)');
if (!externalChecked || externalResult !== 'blocked') {
  differences.push(`external network: result=${externalResult}, checked=${externalChecked} (reference: closed/blocked)`);
}
if (dataset.sourceTaskCount !== reference.sourceTaskCount) {
  differences.push(`dataset sourceTaskCount=${dataset.sourceTaskCount}, reference ${reference.sourceTaskCount}`);
}
for (const img of images) {
  if (!img.pinned) differences.push(`image ${img.service}: no repo digest (unpinned local build)`);
}
const referenceEquivalent = differences.length === 0;

const manifest = {
  manifestVersion: '1',
  kind: 'p18-environment-manifest',
  runId: runId,
  collectedAt: new Date().toISOString(),
  reference: {
    description:
      'Эталонные условия измерения П18 (docs/spec/05-performance.md): 4 vCPU, 8 ГБ RAM, SSD, закрытая внешняя сеть, ровно 5000 исходных заданий.',
    ...reference,
  },
  host: {
    hostname: hostname(),
    os: cmd('uname', ['-srvm']) || 'unknown',
    cpu: { model: cpuModel, vcpus: vcpus },
    memory: { totalBytes: memKb * 1024, availableBytes: availKb * 1024 },
    disks: disks,
  },
  docker: {
    serverVersion: dockerVersion || 'unknown',
    composeVersion: composeVersion || 'unknown',
  },
  images: images,
  containers: containers,
  k6: {
    image: K6_IMAGE,
    localImage: k6LocalImage,
    version: (k6Version || 'unknown').split('\n')[0],
    scriptSha256: scriptSha256,
  },
  dataset: dataset,
  network: {
    composeProject: project,
    networkName: networkName,
    subnet: subnet,
    internal: internal,
    externalAccess: {
      checked: networkFound,
      method: networkFound
        ? `docker network inspect ${networkName}: флаг Internal (override load/docker-compose.load.yml задаёт networks.default.internal=true)`
        : null,
      result: networkFound ? (internal ? 'blocked' : 'open') : 'unknown',
    },
    notes:
      'k6 обращается к backend только по внутренней сети проекта. Закрытие внешнего выхода подтверждается автоматически флагом Internal сети: стек поднимается с load/docker-compose.load.yml (networks.default.internal=true), run-p18.sh отказывает в прогоне (mode=p18) при Internal!=true.',
  },
  referenceEquivalent: referenceEquivalent,
  differencesFromReference: differences,
};

writeFileSync(resolve(resultsDir, 'environment-manifest.json'), JSON.stringify(manifest, null, 2) + '\n');
console.log(`environment manifest written: ${resolve(resultsDir, 'environment-manifest.json')}`);
console.log(`referenceEquivalent=${referenceEquivalent} differences=${differences.length}`);
for (const d of differences) console.log(`  - ${d}`);
