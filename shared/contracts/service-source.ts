// Client-side source and device-profile validation. No project store or deployment dependencies.
import {
  MAX_METHOD_TIMEOUT_MS, SERVICE_RUNTIME_ABI, isSafeRelativePath, isUuid, parseVersion,
  validateServiceApiContract, validateServiceDependency, type ServiceApiContract, type ServiceCapabilities,
} from './miniservice';

export const SERVICE_API_FILE = 'api.json';
export const SERVICE_DEVICE_PROFILE_FILE = 'device-profile.json';
export const SERVICE_SOURCE_ENTRYPOINT = 'src/index.ts';
export const SERVICE_PLACEHOLDER_ID = '00000000-0000-4000-8000-000000000000';

const BLE_UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const MAX_BLE_UUIDS_PER_LIST = 8;
const SERVICE_MIN_ANDROID_API = 29;

type ServiceConfig = {
  schemaVersion: 1;
  serviceId: string;
  version: string;
  apiVersion: 1;
  entrypoint: string;
  runtime: { abi: typeof SERVICE_RUNTIME_ABI; minHostServiceProtocol: number; minAndroidApi: number };
  /** null for a non-BLE service: no capabilities, no device profile. */
  capabilities: ServiceCapabilities | null;
};

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function rejectUnknown(value: Record<string, unknown>, allowed: readonly string[], label: string): void {
  for (const key of Object.keys(value)) {
    if (!allowed.includes(key)) throw new Error(`${label} 包含未知字段 ${key}`);
  }
}

function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical);
  if (isRecord(value)) {
    const sorted: Record<string, unknown> = {};
    for (const key of Object.keys(value).sort()) sorted[key] = canonical(value[key]);
    return sorted;
  }
  return value;
}

export function stableJson(value: unknown, pretty = true): string {
  return `${JSON.stringify(canonical(value), null, pretty ? 2 : 0)}\n`;
}

function validBleUuidList(value: unknown, label: string): string[] {
  if (!Array.isArray(value)) throw new Error(`${label} 必须是字符串数组`);
  if (value.length > MAX_BLE_UUIDS_PER_LIST) {
    throw new Error(`${label} 最多允许 ${MAX_BLE_UUIDS_PER_LIST} 个 UUID`);
  }
  const seen = new Set<string>();
  return value.map((item) => {
    if (typeof item !== 'string' || !BLE_UUID_RE.test(item)) {
      throw new Error(`${label} 必须是小写完整 128 位 UUID`);
    }
    if (seen.has(item)) throw new Error(`${label} 包含重复 UUID`);
    seen.add(item);
    return item;
  });
}

export function sameBleCapabilities(a: ServiceCapabilities['ble'], b: ServiceCapabilities['ble']): boolean {
  return (['serviceUuids', 'readUuids', 'writeUuids', 'notifyUuids'] as const).every((key) => {
    if (a[key].length !== b[key].length) return false;
    const left = [...a[key]].sort();
    const right = [...b[key]].sort();
    return left.every((value, index) => value === right[index]);
  });
}

function bleCapabilities(ble: {
  serviceUuids: string[];
  readUuids: string[];
  writeUuids: string[];
  notifyUuids: string[];
}): ServiceCapabilities {
  const capabilities = { ble };
  for (const key of ['serviceUuids', 'readUuids', 'writeUuids', 'notifyUuids'] as const) {
    validBleUuidList(capabilities.ble[key], `capabilities.ble.${key}`);
  }
  return capabilities;
}

export function parseServiceConfig(text: string, expectedServiceId: string): ServiceConfig {
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch {
    throw new Error('service.json 不是有效的 JSON');
  }
  if (!isRecord(raw)) throw new Error('service.json 必须是对象');
  rejectUnknown(raw, [
    'schemaVersion', 'artifactType', 'slug', 'displayName', 'description',
    'serviceId', 'version', 'apiVersion', 'source', 'entrypoint', 'apiFile',
    'deviceProfileFile', 'idInjection', 'runtime', 'capabilities', 'dependencies', 'storage',
  ], 'service.json');
  if (raw.schemaVersion !== 1) throw new Error('service.json schemaVersion 必须为 1');
  if (raw.artifactType !== undefined && raw.artifactType !== 'miniservice') {
    throw new Error('service.json artifactType 必须为 miniservice');
  }
  for (const field of ['slug', 'displayName', 'description'] as const) {
    if (raw[field] !== undefined) {
      if (typeof raw[field] !== 'string' || (raw[field] as string).length > 400) {
        throw new Error(`service.json ${field} 必须是字符串`);
      }
    }
  }

  // `idInjection` names the placeholders the release authoring tool substitutes.
  // Only the serviceId token is consumed by this builder; buildId/releaseId are
  // assigned by the release worker later and documented as metadata here.
  let serviceIdToken = 'SERVICE_ID';
  if (raw.idInjection !== undefined) {
    if (!isRecord(raw.idInjection)) throw new Error('service.json idInjection 必须是对象');
    rejectUnknown(raw.idInjection, ['serviceId', 'buildId', 'releaseId'], 'service.json idInjection');
    for (const [key, value] of Object.entries(raw.idInjection)) {
      if (typeof value !== 'string' || value.length === 0 || value.includes('${')) {
        throw new Error(`service.json idInjection.${key} 必须是非空字符串 token`);
      }
    }
    if (raw.idInjection.serviceId !== undefined) serviceIdToken = raw.idInjection.serviceId as string;
  }

  // The release-authoring shape uses ${SERVICE_ID}; replace it with the build's
  // project UUID before any UUID validation so a placeholder can never ship.
  const serviceIdPlaceholder = '${' + serviceIdToken + '}';
  let rawServiceId = raw.serviceId;
  if (rawServiceId === serviceIdPlaceholder || rawServiceId === SERVICE_PLACEHOLDER_ID) {
    rawServiceId = expectedServiceId;
  }
  if (typeof rawServiceId !== 'string' || !isUuid(rawServiceId)) {
    throw new Error(`service.json serviceId 必须是 UUID 或 ${serviceIdPlaceholder} 占位符`);
  }
  if (rawServiceId.includes('${')) {
    throw new Error('service.json serviceId 占位符未被构建替换');
  }
  // The build may inject the project UUID into a placeholder template, but it
  // must never let one service build a package that claims another identity.
  if (rawServiceId !== SERVICE_PLACEHOLDER_ID && rawServiceId !== expectedServiceId) {
    throw new Error(`service.json serviceId 与构建项目不一致（${rawServiceId}）`);
  }
  if (typeof raw.version !== 'string') throw new Error('service.json version 必须是字符串');
  parseVersion(raw.version);
  if (raw.apiVersion !== 1) throw new Error('service.json apiVersion 必须为 1');

  let sourceEntry = '';
  if (raw.source !== undefined) {
    if (!isRecord(raw.source)) throw new Error('service.json source 必须是对象');
    rejectUnknown(raw.source, ['entry'], 'service.json source');
    if (raw.source.entry !== undefined && typeof raw.source.entry !== 'string') {
      throw new Error('service.json source.entry 必须是字符串');
    }
    sourceEntry = typeof raw.source.entry === 'string' ? raw.source.entry : '';
  }
  const declaredEntry = typeof raw.entrypoint === 'string' ? raw.entrypoint : sourceEntry || SERVICE_SOURCE_ENTRYPOINT;
  if (sourceEntry && raw.entrypoint !== undefined && sourceEntry !== raw.entrypoint) {
    throw new Error('service.json source.entry 与 entrypoint 不一致');
  }
  const entrypoint = declaredEntry;
  if (entrypoint !== SERVICE_SOURCE_ENTRYPOINT && entrypoint !== 'src/index.js') {
    throw new Error('service.json entrypoint 必须是 src/index.ts 或 src/index.js（发布入口固定为 service.js）');
  }

  if (raw.apiFile !== undefined) {
    if (typeof raw.apiFile !== 'string' || !isSafeRelativePath(raw.apiFile) || raw.apiFile !== SERVICE_API_FILE) {
      throw new Error(`service.json apiFile 必须为 ${SERVICE_API_FILE}`);
    }
  }
  if (raw.deviceProfileFile !== undefined) {
    if (typeof raw.deviceProfileFile !== 'string' || !isSafeRelativePath(raw.deviceProfileFile)
      || raw.deviceProfileFile !== SERVICE_DEVICE_PROFILE_FILE) {
      throw new Error(`service.json deviceProfileFile 必须为 ${SERVICE_DEVICE_PROFILE_FILE}`);
    }
  }
  if (raw.dependencies !== undefined) {
    if (!Array.isArray(raw.dependencies)) throw new Error('service.json dependencies 必须是数组');
    raw.dependencies.forEach((dependency, index) => {
      const check = validateServiceDependency(dependency);
      if (!check.ok) throw new Error(`service.json dependencies[${index}] 无效：${check.errors.join('; ')}`);
    });
  }
  if (raw.storage !== undefined) {
    if (!isRecord(raw.storage)) throw new Error('service.json storage 必须是对象');
    rejectUnknown(raw.storage, ['schemaVersion', 'required', 'note'], 'service.json storage');
    if (raw.storage.schemaVersion !== 1) throw new Error('service.json storage.schemaVersion 必须为 1');
    if (typeof raw.storage.required !== 'boolean') throw new Error('service.json storage.required 必须是布尔值');
    if (raw.storage.note !== undefined && typeof raw.storage.note !== 'string') {
      throw new Error('service.json storage.note 必须是字符串');
    }
  }

  if (!isRecord(raw.runtime)) throw new Error('service.json runtime 必须是对象');
  rejectUnknown(raw.runtime, ['abi', 'minHostServiceProtocol', 'minAndroidApi'], 'service.json runtime');
  if (raw.runtime.abi !== undefined && raw.runtime.abi !== SERVICE_RUNTIME_ABI) {
    throw new Error(`service.json runtime.abi 必须为 ${SERVICE_RUNTIME_ABI}`);
  }
  const protocol = raw.runtime.minHostServiceProtocol ?? 1;
  const androidApi = raw.runtime.minAndroidApi ?? 29;
  if (!Number.isInteger(protocol) || (protocol as number) < 1) {
    throw new Error('service.json runtime.minHostServiceProtocol 必须是正整数');
  }
  if (!Number.isInteger(androidApi) || (androidApi as number) < SERVICE_MIN_ANDROID_API) {
    throw new Error(`service.json runtime.minAndroidApi 不能低于 ${SERVICE_MIN_ANDROID_API}`);
  }

  // A non-BLE service omits `capabilities` (or sets `ble: null`). A service that
  // declares BLE must ship a complete device profile; the builder enforces that
  // in buildService so a package cannot reach a host that would reject it.
  let capabilities: ServiceCapabilities | null = null;
  if (raw.capabilities !== undefined) {
    if (!isRecord(raw.capabilities)) throw new Error('service.json capabilities 必须是对象');
    rejectUnknown(raw.capabilities, ['ble'], 'service.json capabilities');
    if (raw.capabilities.ble !== undefined && raw.capabilities.ble !== null) {
      if (!isRecord(raw.capabilities.ble)) throw new Error('service.json capabilities.ble 必须是对象');
      rejectUnknown(raw.capabilities.ble, ['serviceUuids', 'readUuids', 'writeUuids', 'notifyUuids'], 'service.json capabilities.ble');
      const ble = bleCapabilities({
        serviceUuids: validBleUuidList(raw.capabilities.ble.serviceUuids ?? [], 'capabilities.ble.serviceUuids'),
        readUuids: validBleUuidList(raw.capabilities.ble.readUuids ?? [], 'capabilities.ble.readUuids'),
        writeUuids: validBleUuidList(raw.capabilities.ble.writeUuids ?? [], 'capabilities.ble.writeUuids'),
        notifyUuids: validBleUuidList(raw.capabilities.ble.notifyUuids ?? [], 'capabilities.ble.notifyUuids'),
      }).ble;
      capabilities = { ble };
    }
  }

  if (capabilities === null && raw.deviceProfileFile !== undefined) {
    throw new Error('非 BLE 服务不得声明 deviceProfileFile');
  }

  return {
    schemaVersion: 1,
    serviceId: rawServiceId,
    version: raw.version,
    apiVersion: 1,
    entrypoint,
    runtime: {
      abi: SERVICE_RUNTIME_ABI,
      minHostServiceProtocol: protocol as number,
      minAndroidApi: androidApi as number,
    },
    capabilities,
  };
}

const DEVICE_PROFILE_ROOT_KEYS = new Set([
  'schemaVersion', 'profileId', 'profileVersion', 'device', 'gatt', 'frame',
  'allowlist', 'forbidden', 'responses', 'stop', 'stateFreshness',
]);
const DEVICE_PROFILE_GATT_KEYS = new Set([
  'serviceUuid', 'writeUuid', 'notifyUuid', 'readUuid', 'writeType',
  'uuidNote', 'deviceInformation',
]);
const DEVICE_PROFILE_FRAME_KEYS = new Set([
  'header', 'channelControl', 'lengthIncludesHeaderAndBcc', 'bcc', 'appSource',
  'maxFrameBytes', 'note',
]);
const DEVICE_PROFILE_STOP_KEYS = new Set(['strategy', 'frames', 'verify', 'maxDurationMs', 'onFailure', 'note']);
const DEVICE_PROFILE_STOP_FRAME_KEYS = new Set(['cmd', 'value', 'meaning']);
const DEVICE_PROFILE_VERIFY_KEYS = new Set(['cmd', 'expect', 'requiresValidHeartbeat']);
const DEVICE_PROFILE_ALLOW_KEYS = new Set([
  'cmd', 'name', 'kind', 'payloadLength', 'valueRange', 'source', 'allowed', 'note', 'payload',
]);
const DEVICE_PROFILE_ID = 'xor8-command-v1';
const DEVICE_PROFILE_NAME_RE = /^[A-Za-z][A-Za-z0-9-]{0,63}$/;
const DEVICE_PROFILE_UUID_RE =
  /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
const DEVICE_PROFILE_MAX_COMMANDS = 64;
const DEVICE_PROFILE_MAX_STOP_FRAMES = 8;
const DEVICE_PROFILE_MAX_STOP_MS = 5_000;

function rejectProfileUnknown(value: Record<string, unknown>, allowed: ReadonlySet<string>, label: string): void {
  for (const key of Object.keys(value)) {
    if (!allowed.has(key)) throw new Error(`device-profile.json ${label} 包含未知字段 ${key}`);
  }
}

function profileInteger(value: unknown, label: string, min: number, max: number): number {
  if (typeof value !== 'number' || !Number.isInteger(value) || value < min || value > max) {
    throw new Error(`device-profile.json ${label} 必须是 ${min}..${max} 的整数`);
  }
  return value;
}

function profileUuid(value: unknown, label: string): string {
  if (typeof value !== 'string' || !DEVICE_PROFILE_UUID_RE.test(value)) {
    throw new Error(`device-profile.json ${label} 必须是完整 UUID`);
  }
  return value.toLowerCase();
}

/**
 * Validates the complete declarative profile accepted by the host's
 * `HostServiceDeviceProfileParser` for `xor8-command-v1`. The builder refuses a
 * BLE package whose profile the host would reject at install time.
 */
function validateBleDeviceProfile(raw: Record<string, unknown>): void {
  rejectProfileUnknown(raw, DEVICE_PROFILE_ROOT_KEYS, '根对象');
  if (raw.schemaVersion !== 1) throw new Error('device-profile.json schemaVersion 必须为 1');
  if (raw.profileId !== DEVICE_PROFILE_ID) {
    throw new Error(`device-profile.json profileId 必须为 ${DEVICE_PROFILE_ID}`);
  }
  profileInteger(raw.profileVersion, 'profileVersion', 1, 2_147_483_647);

  if (!isRecord(raw.gatt)) throw new Error('device-profile.json gatt 必须是对象');
  rejectProfileUnknown(raw.gatt, DEVICE_PROFILE_GATT_KEYS, 'gatt');
  profileUuid(raw.gatt.serviceUuid, 'gatt.serviceUuid');
  profileUuid(raw.gatt.writeUuid, 'gatt.writeUuid');
  profileUuid(raw.gatt.notifyUuid, 'gatt.notifyUuid');
  if (raw.gatt.readUuid !== undefined) profileUuid(raw.gatt.readUuid, 'gatt.readUuid');
  if (raw.gatt.writeType !== 'without-response' && raw.gatt.writeType !== 'with-response') {
    throw new Error('device-profile.json gatt.writeType 必须是 without-response 或 with-response');
  }

  if (!isRecord(raw.frame)) throw new Error('device-profile.json frame 必须是对象');
  rejectProfileUnknown(raw.frame, DEVICE_PROFILE_FRAME_KEYS, 'frame');
  profileInteger(raw.frame.header, 'frame.header', 0, 255);
  profileInteger(raw.frame.channelControl, 'frame.channelControl', 0, 255);
  profileInteger(raw.frame.appSource, 'frame.appSource', 0, 255);
  profileInteger(raw.frame.maxFrameBytes, 'frame.maxFrameBytes', 1, 255);
  if (raw.frame.bcc !== 'xor8-over-all-preceding-bytes') {
    throw new Error('device-profile.json frame.bcc 仅支持 xor8-over-all-preceding-bytes');
  }
  if (raw.frame.lengthIncludesHeaderAndBcc !== true) {
    throw new Error('device-profile.json frame.lengthIncludesHeaderAndBcc 必须为 true');
  }

  if (!Array.isArray(raw.allowlist)) throw new Error('device-profile.json allowlist 必须是数组');
  if (raw.allowlist.length > DEVICE_PROFILE_MAX_COMMANDS) {
    throw new Error(`device-profile.json allowlist 超过 ${DEVICE_PROFILE_MAX_COMMANDS} 条`);
  }
  const commands = new Map<number, { kind: string; minValue: number | null }>();
  raw.allowlist.forEach((item, index) => {
    if (!isRecord(item)) throw new Error(`device-profile.json allowlist[${index}] 必须是对象`);
    rejectProfileUnknown(item, DEVICE_PROFILE_ALLOW_KEYS, `allowlist[${index}]`);
    const cmd = profileInteger(item.cmd, `allowlist[${index}].cmd`, 0, 255);
    if (commands.has(cmd)) throw new Error(`device-profile.json allowlist 重复命令 ${cmd}`);
    if (typeof item.name !== 'string' || !DEVICE_PROFILE_NAME_RE.test(item.name)) {
      throw new Error(`device-profile.json allowlist[${index}].name 无效`);
    }
    if (item.kind !== 'read' && item.kind !== 'control' && item.kind !== 'stop') {
      throw new Error(`device-profile.json allowlist[${index}].kind 无效`);
    }
    profileInteger(item.payloadLength, `allowlist[${index}].payloadLength`, 0, 255);
    let minValue: number | null = null;
    if (item.valueRange !== undefined) {
      if (!isRecord(item.valueRange)) {
        throw new Error(`device-profile.json allowlist[${index}].valueRange 必须是对象`);
      }
      const min = profileInteger(item.valueRange.min, `allowlist[${index}].valueRange.min`, 0, 65_535);
      const max = profileInteger(item.valueRange.max, `allowlist[${index}].valueRange.max`, min, 65_535);
      void max;
      minValue = min;
    }
    commands.set(cmd, { kind: item.kind, minValue });
  });

  const responseCommands = new Set<number>();
  if (raw.responses !== undefined) {
    if (!isRecord(raw.responses)) throw new Error('device-profile.json responses 必须是对象');
    for (const response of Object.values(raw.responses)) {
      if (!isRecord(response)) continue;
      if (typeof response.cmd === 'number' && Number.isInteger(response.cmd)) {
        responseCommands.add(response.cmd);
      }
    }
  }

  if (!isRecord(raw.stop)) throw new Error('device-profile.json stop 必须是对象');
  rejectProfileUnknown(raw.stop, DEVICE_PROFILE_STOP_KEYS, 'stop');
  if (typeof raw.stop.strategy !== 'string' || raw.stop.strategy.length < 1 || raw.stop.strategy.length > 120) {
    throw new Error('device-profile.json stop.strategy 无效');
  }
  if (!Array.isArray(raw.stop.frames)
    || raw.stop.frames.length < 1
    || raw.stop.frames.length > DEVICE_PROFILE_MAX_STOP_FRAMES) {
    throw new Error(`device-profile.json stop.frames 必须是 1..${DEVICE_PROFILE_MAX_STOP_FRAMES} 条`);
  }
  raw.stop.frames.forEach((item, index) => {
    if (!isRecord(item)) throw new Error(`device-profile.json stop.frames[${index}] 必须是对象`);
    rejectProfileUnknown(item, DEVICE_PROFILE_STOP_FRAME_KEYS, `stop.frames[${index}]`);
    const cmd = profileInteger(item.cmd, `stop.frames[${index}].cmd`, 0, 255);
    const value = profileInteger(item.value, `stop.frames[${index}].value`, 0, 255);
    if (typeof item.meaning !== 'string' || item.meaning.length < 1 || item.meaning.length > 120) {
      throw new Error(`device-profile.json stop.frames[${index}].meaning 无效`);
    }
    const declared = commands.get(cmd);
    const trusted = declared !== undefined && (
      declared.kind === 'stop'
      || (declared.kind === 'control' && value === 0 && declared.minValue === 0)
    );
    if (!trusted) {
      throw new Error(`device-profile.json stop.frames[${index}] 必须使用允许的 stop 或归零 control 命令`);
    }
  });

  if (!isRecord(raw.stop.verify)) throw new Error('device-profile.json stop.verify 必须是对象');
  rejectProfileUnknown(raw.stop.verify, DEVICE_PROFILE_VERIFY_KEYS, 'stop.verify');
  const verifyCmd = profileInteger(raw.stop.verify.cmd, 'stop.verify.cmd', 0, 255);
  const verifyDeclared = commands.get(verifyCmd);
  if (!(verifyDeclared !== undefined && verifyDeclared.kind === 'read') && !responseCommands.has(verifyCmd)) {
    throw new Error('device-profile.json stop.verify.cmd 必须是允许的 read 或声明的响应');
  }
  const { expect, requiresValidHeartbeat } = raw.stop.verify;
  if (!isRecord(expect) || !Object.keys(expect).length || Object.keys(expect).length > 64
    || Object.entries(expect).some(([name, value]) =>
      !/^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(name) || name === 'stopped' || value !== 0)) {
    throw new Error('device-profile.json stop.verify.expect 应声明 1 至 64 个归零字段，stopped 为保留字段');
  }
  if (requiresValidHeartbeat !== undefined && typeof requiresValidHeartbeat !== 'boolean') {
    throw new Error('device-profile.json requiresValidHeartbeat 必须是布尔值');
  }
  profileInteger(raw.stop.maxDurationMs, 'stop.maxDurationMs', 1, DEVICE_PROFILE_MAX_STOP_MS);
  if (raw.stop.onFailure !== 'stop_unconfirmed') {
    throw new Error('device-profile.json stop.onFailure 必须为 stop_unconfirmed');
  }
}

export function parseDeviceProfile(text: string): { profile: Record<string, unknown>; capabilities: ServiceCapabilities } {
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch {
    throw new Error('device-profile.json 不是有效的 JSON');
  }
  if (!isRecord(raw)) throw new Error('device-profile.json 必须是对象');
  validateBleDeviceProfile(raw);

  if (!isRecord(raw.gatt)) throw new Error('device-profile.json gatt 必须是对象');
  const serviceUuid = profileUuid(raw.gatt.serviceUuid, 'gatt.serviceUuid');
  const writeUuid = profileUuid(raw.gatt.writeUuid, 'gatt.writeUuid');
  const notifyUuid = profileUuid(raw.gatt.notifyUuid, 'gatt.notifyUuid');
  const readUuid = raw.gatt.readUuid === undefined ? null : profileUuid(raw.gatt.readUuid, 'gatt.readUuid');
  const ble = bleCapabilities({
    serviceUuids: [serviceUuid],
    readUuids: readUuid === null ? [] : [readUuid],
    writeUuids: [writeUuid],
    notifyUuids: [notifyUuid],
  }).ble;
  return { profile: raw, capabilities: { ble } };
}

export function parseApiContract(text: string): ServiceApiContract {
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch {
    throw new Error('api.json 不是有效的 JSON');
  }
  const result = validateServiceApiContract(raw);
  if (!result.ok) throw new Error(`api.json 契约无效：${result.errors.join('; ')}`);
  // Keep the timeout bound even though the shared validator already enforces it.
  for (const [name, method] of Object.entries(result.value.methods)) {
    if (method.timeoutMs !== undefined && method.timeoutMs > MAX_METHOD_TIMEOUT_MS) {
      throw new Error(`api.json methods.${name}.timeoutMs 超过上限`);
    }
  }
  return result.value;
}
