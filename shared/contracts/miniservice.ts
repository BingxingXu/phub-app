/**
 * phub MiniService cross-language protocol contracts (TypeScript side).
 *
 * Source of truth for the shared contract consumed by the Go server, the
 * TypeScript Workbench/SDK, and mirrored by the Kotlin host runtime using the
 * same fixtures. See docs/api.md for a summary of the client interfaces.
 *
 * The api.json contract only permits a controlled JSON Schema subset:
 *   object/array/string/number/integer/boolean/null, required, properties,
 *   enum, min/max, items, additionalProperties:false — max depth 8, no `$ref`,
 *   no custom validation code.
 */

// ---------------------------------------------------------------------------
// Runtime constants and package limits (spec §8)
// ---------------------------------------------------------------------------

export const SERVICE_PROTOCOL_VERSION = 1 as const;
export const SERVICE_RUNTIME_ABI = 'phub-service-js-v1' as const;

export const MAX_SERVICE_FILES = 16;
export const MAX_SERVICE_PACKAGE_BYTES = 2 * 1024 * 1024; // 2 MiB
export const MAX_SERVICE_MANIFEST_BYTES = 64 * 1024; // 64 KiB
export const MAX_SCHEMA_DEPTH = 8;
export const MAX_SERVICE_MESSAGE_BYTES = 64 * 1024; // 64 KiB per Binder/RPC message

// Per-session / per-instance / per-host runtime budgets (spec §7.4, §8).
export const MAX_PENDING_RPCS_PER_SESSION = 16;
export const MAX_SUBSCRIPTIONS_PER_SESSION = 32;
export const MAX_TIMERS_PER_INSTANCE = 16;
export const MIN_TIMER_INTERVAL_MS = 100;
export const MAX_STATE_EVENTS_PER_SECOND = 5;
export const MAX_SUBSCRIPTION_BACKLOG = 32;
export const MAX_WORKERS_PER_HOST = 2;

// QuickJS worker resource budgets (spec §8).
export const SERVICE_JS_HEAP_BYTES = 16 * 1024 * 1024; // 16 MiB
export const SERVICE_JS_STACK_BYTES = 512 * 1024; // 512 KiB
export const SERVICE_JS_EXECUTION_SLICE_MS = 100;
export const SERVICE_JS_EXECUTION_BUDGET_PER_SECOND_MS = 500;
export const SERVICE_STORAGE_BYTES_PER_SCOPE = 256 * 1024; // 256 KiB

export const DEFAULT_RPC_TIMEOUT_MS = 10_000;
export const MAX_RPC_TIMEOUT_MS = 30_000;
export const DEFAULT_METHOD_TIMEOUT_MS = DEFAULT_RPC_TIMEOUT_MS;
export const MAX_METHOD_TIMEOUT_MS = MAX_RPC_TIMEOUT_MS;

// ---------------------------------------------------------------------------
// Opaque IDs (spec §4). All are UUIDs; names/slugs are never valid IDs.
// ---------------------------------------------------------------------------

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

export type AppId = string;
export type ServiceId = string;
export type BuildId = string;
export type ReleaseId = string;
export type InstallationId = string;
export type InstanceId = string;
export type SessionId = string;
export type RequestId = string;
export type SubscriptionId = string;
export type LeaseId = string;

export function isUuid(value: unknown): value is string {
  return typeof value === 'string' && UUID_RE.test(value);
}

// ---------------------------------------------------------------------------
// Validation result shape shared by all validators.
// ---------------------------------------------------------------------------

export type ValidationResult<T> =
  | { ok: true; value: T }
  | { ok: false; errors: string[] };

function fail<T>(errors: string[]): ValidationResult<T> {
  return { ok: false, errors };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

// UTF-8 byte length without relying on any runtime global, because the miniapp
// SDK runs in Lynx's JS runtime. Matches the WHATWG UTF-8 encoder: valid
// surrogate pairs encode to 4 bytes and unpaired surrogates are replaced with
// U+FFFD (3 bytes).
export function utf8ByteLength(text: string): number {
  let bytes = 0;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = text.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        bytes += 4; // valid surrogate pair -> 4-byte code point
        i += 1;
      } else {
        bytes += 3; // unpaired high surrogate -> U+FFFD
      }
    } else if (code >= 0xdc00 && code <= 0xdfff) {
      bytes += 3; // unpaired low surrogate -> U+FFFD
    } else if (code <= 0x7f) {
      bytes += 1;
    } else if (code <= 0x7ff) {
      bytes += 2;
    } else {
      bytes += 3;
    }
  }
  return bytes;
}

// A service-package path is a safe relative path: no leading "/", no drive or
// backslash, no empty segments and no "." or ".." traversal.
export function isSafeRelativePath(path: string): boolean {
  if (path.length === 0) return false;
  if (path.startsWith('/')) return false;
  if (path.includes('\\')) return false;
  return path.split('/').every((segment) => segment.length > 0 && segment !== '.' && segment !== '..');
}

const SHA256_RE = /^[0-9a-f]{64}$/;

const ISO_TIMESTAMP_RE =
  /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2})$/;

function isIsoTimestamp(value: string): boolean {
  return ISO_TIMESTAMP_RE.test(value) && Number.isFinite(Date.parse(value));
}

// Defense in depth: reject any key outside the allowed set, mirroring
// `additionalProperties: false` at the validator boundary.
function rejectUnknownKeys(
  value: Record<string, unknown>,
  allowed: ReadonlySet<string>,
  errors: string[],
  label: string,
): void {
  for (const key of Object.keys(value)) {
    if (!allowed.has(key)) errors.push(`${label} has unknown property "${key}"`);
  }
}

// ---------------------------------------------------------------------------
// Version parsing and range resolution (spec §7.1).
// Only exact `1.0.0`, `^1.0.0`, `~1.0.0` are supported. Stable (major >= 1)
// versions only; segments compare as integers, never as strings.
// ---------------------------------------------------------------------------

export interface Version {
  major: number;
  minor: number;
  patch: number;
}

export type VersionRangeType = 'exact' | 'caret' | 'tilde';

export interface VersionRange {
  type: VersionRangeType;
  version: Version;
  raw: string;
}

// Mirrors the host parser bounds (HostServiceVersions): the whole version is
// 5..32 characters and each segment is 1..9 digits, so a version accepted by a
// Workbench build is also accepted by every host that speaks protocol v1.
const VERSION_RE = /^(\d{1,9})\.(\d{1,9})\.(\d{1,9})$/;
const MIN_VERSION_CHARS = 5;
const MAX_VERSION_CHARS = 32;
const MAX_VERSION_SEGMENT_DIGITS = 9;

function toSafeSegment(digits: string): number {
  if (digits.length > MAX_VERSION_SEGMENT_DIGITS) {
    throw new Error(`version segment "${digits}" is out of range`);
  }
  const value = Number(digits);
  if (!Number.isSafeInteger(value)) {
    throw new Error(`version segment "${digits}" is out of range`);
  }
  return value;
}

export function parseVersion(text: string): Version {
  if (typeof text !== 'string') {
    throw new Error(`version must be a string, got ${typeof text}`);
  }
  if (text.length < MIN_VERSION_CHARS || text.length > MAX_VERSION_CHARS) {
    throw new Error(`invalid version "${text}"`);
  }
  const parts = text.split('.');
  if (parts.some((part) => part.length > MAX_VERSION_SEGMENT_DIGITS)) {
    throw new Error(`version segment in "${text}" is out of range`);
  }
  const match = VERSION_RE.exec(text);
  if (!match) {
    throw new Error(`invalid version "${text}"`);
  }
  const [, majorDigits, minorDigits, patchDigits] = match;
  const major = toSafeSegment(majorDigits);
  const minor = toSafeSegment(minorDigits);
  const patch = toSafeSegment(patchDigits);
  if (
    majorDigits !== String(major) ||
    minorDigits !== String(minor) ||
    patchDigits !== String(patch)
  ) {
    throw new Error(`invalid version "${text}": leading zeros are not allowed`);
  }
  if (major < 1) {
    throw new Error(`version "${text}" is not a stable version (major must be >= 1)`);
  }
  return { major, minor, patch };
}

const UNSUPPORTED_RANGE_CHARS = /[\s,<>=*xX|]/;

export function parseVersionRange(text: string): VersionRange {
  if (typeof text !== 'string' || text.length === 0) {
    throw new Error('version range must be a non-empty string');
  }
  if (UNSUPPORTED_RANGE_CHARS.test(text)) {
    throw new Error(`unsupported version range "${text}"`);
  }
  if (text.startsWith('^')) {
    return { type: 'caret', version: parseVersion(text.slice(1)), raw: text };
  }
  if (text.startsWith('~')) {
    return { type: 'tilde', version: parseVersion(text.slice(1)), raw: text };
  }
  return { type: 'exact', version: parseVersion(text), raw: text };
}

export function compareVersions(a: string | Version, b: string | Version): number {
  const va = typeof a === 'string' ? parseVersion(a) : a;
  const vb = typeof b === 'string' ? parseVersion(b) : b;
  if (va.major !== vb.major) return va.major - vb.major;
  if (va.minor !== vb.minor) return va.minor - vb.minor;
  return va.patch - vb.patch;
}

export function versionSatisfies(versionText: string, rangeText: string): boolean {
  const version = parseVersion(versionText);
  const range = parseVersionRange(rangeText);
  switch (range.type) {
    case 'exact':
      return (
        version.major === range.version.major &&
        version.minor === range.version.minor &&
        version.patch === range.version.patch
      );
    case 'caret':
      // ^X.Y.Z := >= X.Y.Z < (X+1).0.0
      return version.major === range.version.major && compareVersions(version, range.version) >= 0;
    case 'tilde':
      // ~X.Y.Z := >= X.Y.Z < X.(Y+1).0
      return (
        version.major === range.version.major &&
        version.minor === range.version.minor &&
        compareVersions(version, range.version) >= 0
      );
  }
}

export function resolveHighestCompatible(
  versions: readonly string[],
  rangeText: string,
): string | null {
  parseVersionRange(rangeText);
  let best: string | null = null;
  for (const candidate of versions) {
    const parsed = parseVersion(candidate);
    if (versionSatisfies(candidate, rangeText)) {
      if (best === null || compareVersions(parsed, best) > 0) {
        best = candidate;
      }
    }
  }
  return best;
}

// ---------------------------------------------------------------------------
// Controlled JSON Schema subset (spec §5).
// ---------------------------------------------------------------------------

export const JSON_SCHEMA_TYPES = [
  'object',
  'array',
  'string',
  'number',
  'integer',
  'boolean',
  'null',
] as const;

export type JsonSchemaType = (typeof JSON_SCHEMA_TYPES)[number];

export interface JsonSchemaNode {
  type?: JsonSchemaType;
  properties?: Record<string, JsonSchemaNode>;
  required?: string[];
  additionalProperties?: false;
  enum?: unknown[];
  items?: JsonSchemaNode;
  minimum?: number;
  maximum?: number;
  minLength?: number;
  maxLength?: number;
  minItems?: number;
  maxItems?: number;
}

const ALLOWED_SCHEMA_KEYWORDS = new Set<string>([
  'type',
  'properties',
  'required',
  'additionalProperties',
  'enum',
  'items',
  'minimum',
  'maximum',
  'minLength',
  'maxLength',
  'minItems',
  'maxItems',
]);

const FORBIDDEN_REF_KEYWORDS = new Set<string>(['$ref', 'definitions', '$defs']);

export function validateSchemaNode(schema: unknown, depth = 1): ValidationResult<JsonSchemaNode> {
  if (depth > MAX_SCHEMA_DEPTH) {
    return fail([`schema exceeds maximum depth ${MAX_SCHEMA_DEPTH}`]);
  }
  if (!isRecord(schema)) {
    return fail(['schema must be an object']);
  }
  const errors: string[] = [];

  if ('$ref' in schema) {
    errors.push('"$ref" is not allowed (no remote references in the controlled subset)');
  }
  if ('definitions' in schema || '$defs' in schema) {
    errors.push('"definitions"/"$defs" are not allowed in the controlled subset');
  }
  for (const key of Object.keys(schema)) {
    if (ALLOWED_SCHEMA_KEYWORDS.has(key) || FORBIDDEN_REF_KEYWORDS.has(key)) continue;
    errors.push(`unknown schema keyword "${key}"`);
  }

  if ('type' in schema) {
    const type = schema.type;
    if (typeof type !== 'string' || !(JSON_SCHEMA_TYPES as readonly string[]).includes(type)) {
      errors.push('type must be one of object/array/string/number/integer/boolean/null');
    }
  }

  if ('additionalProperties' in schema) {
    if (schema.additionalProperties !== false) {
      errors.push('additionalProperties must be false');
    }
  } else if (schema.type === 'object' || 'properties' in schema) {
    errors.push('object schemas must set additionalProperties to false');
  }

  if ('properties' in schema) {
    if (!isRecord(schema.properties)) {
      errors.push('properties must be an object');
    } else {
      for (const [name, child] of Object.entries(schema.properties)) {
        const result = validateSchemaNode(child, depth + 1);
        if (!result.ok) {
          for (const message of result.errors) errors.push(`properties.${name}: ${message}`);
        }
      }
    }
  }

  if ('required' in schema) {
    const required = schema.required;
    if (!Array.isArray(required) || required.some((name) => typeof name !== 'string')) {
      errors.push('required must be an array of strings');
    }
  }

  if ('enum' in schema) {
    if (!Array.isArray(schema.enum)) {
      errors.push('enum must be an array');
    } else {
      schema.enum.forEach((value, index) => {
        try {
          assertJsonSerializable(value);
        } catch (error) {
          errors.push(`enum[${index}]: ${(error as Error).message}`);
        }
      });
    }
  }

  if ('items' in schema) {
    if (!isRecord(schema.items)) {
      errors.push('items must be a schema object');
    } else {
      const result = validateSchemaNode(schema.items, depth + 1);
      if (!result.ok) {
        for (const message of result.errors) errors.push(`items: ${message}`);
      }
    }
  }

  for (const key of ['minimum', 'maximum'] as const) {
    if (key in schema) {
      const value = schema[key];
      if (typeof value !== 'number' || !Number.isFinite(value)) {
        errors.push(`${key} must be a finite number`);
      }
    }
  }
  for (const key of ['minLength', 'maxLength', 'minItems', 'maxItems'] as const) {
    if (key in schema) {
      const value = schema[key];
      if (typeof value !== 'number' || !Number.isInteger(value) || value < 0) {
        errors.push(`${key} must be a non-negative integer`);
      }
    }
  }

  if (errors.length > 0) return fail(errors);
  return { ok: true, value: schema as unknown as JsonSchemaNode };
}

// ---------------------------------------------------------------------------
// Service distribution manifest (spec §5).
// ---------------------------------------------------------------------------

export type ArtifactType = 'miniapp' | 'miniservice' | 'minigame';

/** Omitted artifact types belong to older MiniApp projects. */
export function normalizeArtifactType(value: unknown): ArtifactType {
  if (value === undefined) return 'miniapp';
  if (typeof value === 'string') {
    const normalized = value.trim();
    switch (normalized) {
      case '': return 'miniapp';
      case 'miniapp':
      case 'miniservice':
      case 'minigame': return normalized;
    }
  }
  throw new Error('artifactType 需为 miniapp、miniservice 或 minigame');
}
export type ServicePolicyState = 'active' | 'withdrawn' | 'revoked';
export type ServiceAdmission = 'public' | 'allowlist' | 'owner-only';

export interface ServiceRuntimeSpec {
  abi: 'phub-service-js-v1';
  minHostServiceProtocol: number;
  minAndroidApi: number;
}

export interface ServiceFile {
  path: string;
  url: string;
  sha256: string;
  bytes: number;
}

export interface ServiceBleCapabilities {
  serviceUuids: string[];
  readUuids: string[];
  writeUuids: string[];
  notifyUuids: string[];
}

export interface ServiceCapabilities {
  ble: ServiceBleCapabilities;
}

export interface ServicePolicy {
  revision: number;
  state: ServicePolicyState;
  admission: ServiceAdmission;
  validUntil: string | null;
}

export interface ServiceManifest {
  schemaVersion: 1;
  artifactType: 'miniservice';
  serviceId: string;
  releaseId: string;
  buildId: string;
  version: string;
  apiVersion: 1;
  runtime: ServiceRuntimeSpec;
  entrypoint: string;
  apiFile: string;
  /**
   * Present only for BLE services. A non-BLE service ships no
   * `device-profile.json` and the host must accept the absent field.
   */
  deviceProfileFile?: string;
  files: ServiceFile[];
  /** Present only for BLE services. */
  capabilities?: ServiceCapabilities;
  policy: ServicePolicy;
}

const POLICY_STATES: readonly ServicePolicyState[] = ['active', 'withdrawn', 'revoked'];
const ADMISSIONS: readonly ServiceAdmission[] = ['public', 'allowlist', 'owner-only'];

const MANIFEST_KEYS = new Set<string>([
  'schemaVersion',
  'artifactType',
  'serviceId',
  'releaseId',
  'buildId',
  'version',
  'apiVersion',
  'runtime',
  'entrypoint',
  'apiFile',
  'deviceProfileFile',
  'files',
  'capabilities',
  'policy',
]);
const RUNTIME_KEYS = new Set<string>(['abi', 'minHostServiceProtocol', 'minAndroidApi']);
const FILE_KEYS = new Set<string>(['path', 'url', 'sha256', 'bytes']);
const CAPABILITIES_KEYS = new Set<string>(['ble']);
const BLE_KEYS = new Set<string>(['serviceUuids', 'readUuids', 'writeUuids', 'notifyUuids']);
const POLICY_KEYS = new Set<string>(['revision', 'state', 'admission', 'validUntil']);

export function validateServiceManifest(input: unknown): ValidationResult<ServiceManifest> {
  if (!isRecord(input)) return fail(['manifest must be an object']);

  let serialized: string | null = null;
  try {
    serialized = JSON.stringify(input);
  } catch {
    serialized = null;
  }
  if (serialized !== null && utf8ByteLength(serialized) > MAX_SERVICE_MANIFEST_BYTES) {
    return fail([`manifest is larger than ${MAX_SERVICE_MANIFEST_BYTES} bytes`]);
  }

  const errors: string[] = [];
  rejectUnknownKeys(input, MANIFEST_KEYS, errors, 'manifest');

  if (input.schemaVersion !== 1) errors.push('schemaVersion must be 1');
  if (input.artifactType !== 'miniservice') {
    errors.push('artifactType must be "miniservice"');
  }

  if (!isUuid(input.serviceId)) errors.push('serviceId must be a UUID');
  if (!isUuid(input.releaseId)) errors.push('releaseId must be a UUID');
  if (!isUuid(input.buildId)) errors.push('buildId must be a UUID');

  if (typeof input.version !== 'string') {
    errors.push('version must be a string');
  } else {
    try {
      parseVersion(input.version);
    } catch (error) {
      errors.push(`version: ${(error as Error).message}`);
    }
  }

  if (input.apiVersion !== 1) errors.push('apiVersion must be 1');

  if (!isRecord(input.runtime)) {
    errors.push('runtime must be an object');
  } else {
    rejectUnknownKeys(input.runtime, RUNTIME_KEYS, errors, 'runtime');
    if (input.runtime.abi !== SERVICE_RUNTIME_ABI) {
      errors.push(`runtime.abi must be "${SERVICE_RUNTIME_ABI}"`);
    }
    if (
      typeof input.runtime.minHostServiceProtocol !== 'number' ||
      !Number.isInteger(input.runtime.minHostServiceProtocol) ||
      input.runtime.minHostServiceProtocol < 1
    ) {
      errors.push('runtime.minHostServiceProtocol must be a positive integer');
    }
    if (
      typeof input.runtime.minAndroidApi !== 'number' ||
      !Number.isInteger(input.runtime.minAndroidApi) ||
      input.runtime.minAndroidApi < 1
    ) {
      errors.push('runtime.minAndroidApi must be a positive integer');
    }
  }

  for (const field of ['entrypoint', 'apiFile'] as const) {
    const value = input[field];
    if (typeof value !== 'string' || value.length === 0) {
      errors.push(`${field} must be a non-empty string`);
    } else if (!isSafeRelativePath(value)) {
      errors.push(`${field} must be a safe relative path (no "..", no leading "/")`);
    }
  }
  if (input.deviceProfileFile !== undefined && input.deviceProfileFile !== null) {
    if (typeof input.deviceProfileFile !== 'string' || input.deviceProfileFile.length === 0) {
      errors.push('deviceProfileFile must be a non-empty string when present');
    } else if (!isSafeRelativePath(input.deviceProfileFile)) {
      errors.push('deviceProfileFile must be a safe relative path (no "..", no leading "/")');
    }
  }
  const hasDeviceProfile = typeof input.deviceProfileFile === 'string';

  if (!Array.isArray(input.files)) {
    errors.push('files must be an array');
  } else {
    if (input.files.length > MAX_SERVICE_FILES) {
      errors.push(`files has more than ${MAX_SERVICE_FILES} entries`);
    }
    let totalBytes = 0;
    input.files.forEach((file, index) => {
      if (!isRecord(file)) {
        errors.push(`files[${index}] must be an object`);
        return;
      }
      rejectUnknownKeys(file, FILE_KEYS, errors, `files[${index}]`);
      if (typeof file.path !== 'string' || !isSafeRelativePath(file.path)) {
        errors.push(`files[${index}].path must be a safe relative path`);
      }
      if (typeof file.url !== 'string' || file.url.length === 0) {
        errors.push(`files[${index}].url must be a non-empty string`);
      }
      if (typeof file.sha256 !== 'string' || !SHA256_RE.test(file.sha256)) {
        errors.push(`files[${index}].sha256 must be a 64-character lowercase hex string`);
      }
      if (typeof file.bytes !== 'number' || !Number.isInteger(file.bytes) || file.bytes < 0) {
        errors.push(`files[${index}].bytes must be a non-negative integer`);
      } else {
        totalBytes += file.bytes;
      }
    });
    if (totalBytes > MAX_SERVICE_PACKAGE_BYTES) {
      errors.push(`package exceeds ${MAX_SERVICE_PACKAGE_BYTES} bytes`);
    }
  }

  if (input.capabilities !== undefined) {
    if (!isRecord(input.capabilities) || !isRecord(input.capabilities.ble)) {
      errors.push('capabilities.ble must be an object when capabilities is present');
    } else {
      rejectUnknownKeys(input.capabilities, CAPABILITIES_KEYS, errors, 'capabilities');
      rejectUnknownKeys(input.capabilities.ble, BLE_KEYS, errors, 'capabilities.ble');
      for (const key of ['serviceUuids', 'readUuids', 'writeUuids', 'notifyUuids'] as const) {
        const value = input.capabilities.ble[key];
        if (!Array.isArray(value) || value.some((entry) => typeof entry !== 'string')) {
          errors.push(`capabilities.ble.${key} must be an array of strings`);
        }
      }
    }
  }
  if (hasDeviceProfile && input.capabilities === undefined) {
    errors.push('deviceProfileFile requires capabilities.ble; a non-BLE service ships no device profile');
  }
  if (input.capabilities !== undefined && !hasDeviceProfile) {
    errors.push('capabilities.ble requires a deviceProfileFile; a BLE service must ship a device profile');
  }

  if (!isRecord(input.policy)) {
    errors.push('policy must be an object');
  } else {
    rejectUnknownKeys(input.policy, POLICY_KEYS, errors, 'policy');
    if (
      typeof input.policy.revision !== 'number' ||
      !Number.isInteger(input.policy.revision) ||
      input.policy.revision < 1
    ) {
      errors.push('policy.revision must be a positive integer');
    }
    if (!POLICY_STATES.includes(input.policy.state as ServicePolicyState)) {
      errors.push('policy.state must be active | withdrawn | revoked');
    }
    if (!ADMISSIONS.includes(input.policy.admission as ServiceAdmission)) {
      errors.push('policy.admission must be public | allowlist | owner-only');
    }
    const validUntil = input.policy.validUntil;
    if (validUntil !== null && (typeof validUntil !== 'string' || !isIsoTimestamp(validUntil))) {
      errors.push('policy.validUntil must be null or an ISO-8601 timestamp');
    }
  }

  if (errors.length > 0) return fail(errors);
  return { ok: true, value: input as unknown as ServiceManifest };
}

// ---------------------------------------------------------------------------
// api.json service contract (spec §5).
// ---------------------------------------------------------------------------

export type ServiceMethodAccess = 'read' | 'control' | 'stop';

export interface ServiceMethod {
  access: ServiceMethodAccess;
  input?: JsonSchemaNode;
  output?: JsonSchemaNode;
  timeoutMs?: number;
}

export interface ServiceEventSpec {
  payload?: JsonSchemaNode;
}

export interface ServiceApiContract {
  schemaVersion: 1;
  methods: Record<string, ServiceMethod>;
  events: Record<string, ServiceEventSpec>;
}

const METHOD_ACCESSES: readonly ServiceMethodAccess[] = ['read', 'control', 'stop'];
export const MAX_SERVICE_METHODS = 64;
export const MAX_SERVICE_EVENTS = 64;
// Host parsers use this exact identifier rule for methods, events and
// dependency method/event names.
const SERVICE_NAME_RE = /^[A-Za-z][A-Za-z0-9_]{0,63}$/;

function isValidServiceName(value: unknown): value is string {
  return typeof value === 'string' && SERVICE_NAME_RE.test(value);
}

export function validateServiceApiContract(input: unknown): ValidationResult<ServiceApiContract> {
  if (!isRecord(input)) return fail(['api contract must be an object']);
  const errors: string[] = [];

  if (input.schemaVersion !== 1) errors.push('schemaVersion must be 1');

  let hasStopMethod = false;
  if (!isRecord(input.methods)) {
    errors.push('methods must be an object');
  } else {
    const methodNames = Object.keys(input.methods);
    if (methodNames.length < 1 || methodNames.length > MAX_SERVICE_METHODS) {
      errors.push(`methods must declare 1..${MAX_SERVICE_METHODS} methods`);
    }
    for (const [name, method] of Object.entries(input.methods)) {
      if (!isValidServiceName(name)) {
        errors.push(`method name "${name}" must match ${SERVICE_NAME_RE.source}`);
      }
      if (!isRecord(method)) {
        errors.push(`methods.${name} must be an object`);
        continue;
      }
      if (!METHOD_ACCESSES.includes(method.access as ServiceMethodAccess)) {
        errors.push(`methods.${name}.access must be read | control | stop`);
      }
      if (method.access === 'stop') hasStopMethod = true;
      if ('input' in method && method.input !== undefined) {
        const result = validateSchemaNode(method.input);
        if (!result.ok) {
          for (const message of result.errors) errors.push(`methods.${name}.input: ${message}`);
        }
      }
      if ('output' in method && method.output !== undefined) {
        const result = validateSchemaNode(method.output);
        if (!result.ok) {
          for (const message of result.errors) errors.push(`methods.${name}.output: ${message}`);
        }
      }
      if ('timeoutMs' in method && method.timeoutMs !== undefined) {
        if (
          typeof method.timeoutMs !== 'number' ||
          !Number.isInteger(method.timeoutMs) ||
          method.timeoutMs < 1 ||
          method.timeoutMs > MAX_METHOD_TIMEOUT_MS
        ) {
          errors.push(`methods.${name}.timeoutMs must be an integer between 1 and ${MAX_METHOD_TIMEOUT_MS}`);
        }
      }
    }
    if (!hasStopMethod) {
      errors.push('methods must declare a stop method');
    }
  }

  if (!isRecord(input.events)) {
    errors.push('events must be an object');
  } else {
    const eventNames = Object.keys(input.events);
    if (eventNames.length > MAX_SERVICE_EVENTS) {
      errors.push(`events must declare at most ${MAX_SERVICE_EVENTS} events`);
    }
    for (const [name, event] of Object.entries(input.events)) {
      if (!isValidServiceName(name)) {
        errors.push(`event name "${name}" must match ${SERVICE_NAME_RE.source}`);
      }
      if (!isRecord(event)) {
        errors.push(`events.${name} must be an object`);
        continue;
      }
      if ('payload' in event && event.payload !== undefined) {
        const result = validateSchemaNode(event.payload);
        if (!result.ok) {
          for (const message of result.errors) errors.push(`events.${name}.payload: ${message}`);
        }
      }
    }
  }

  if (errors.length > 0) return fail(errors);
  return { ok: true, value: input as unknown as ServiceApiContract };
}

// ---------------------------------------------------------------------------
// service-dependencies.json (spec §11).
// ---------------------------------------------------------------------------

export interface ServiceDependency {
  serviceId: string;
  versionRange: string;
  apiVersion: number;
  methods: string[];
  events: string[];
  digest: string;
}

export interface ServiceDependenciesFile {
  schemaVersion: 1;
  dependencies: ServiceDependency[];
}

const DEPENDENCY_KEYS = new Set<string>([
  'serviceId',
  'versionRange',
  'apiVersion',
  'methods',
  'events',
  'digest',
]);
const DEPENDENCIES_FILE_KEYS = new Set<string>(['schemaVersion', 'dependencies']);

function validateDependencyNames(
  values: readonly string[],
  label: string,
  errors: string[],
): void {
  if (values.length > MAX_SERVICE_METHODS) {
    errors.push(`dependency ${label} exceeds ${MAX_SERVICE_METHODS} entries`);
  }
  const seen = new Set<string>();
  for (const value of values) {
    if (!isValidServiceName(value)) {
      errors.push(`dependency ${label} has an invalid name "${value}"`);
    }
    if (seen.has(value)) {
      errors.push(`dependency ${label} repeats "${value}"`);
    }
    seen.add(value);
  }
}

export function validateServiceDependency(input: unknown): ValidationResult<ServiceDependency> {
  if (!isRecord(input)) return fail(['dependency must be an object']);
  const errors: string[] = [];
  rejectUnknownKeys(input, DEPENDENCY_KEYS, errors, 'dependency');

  if (!isUuid(input.serviceId)) errors.push('serviceId must be a UUID');

  if (typeof input.versionRange !== 'string') {
    errors.push('versionRange must be a string');
  } else {
    try {
      parseVersionRange(input.versionRange);
    } catch (error) {
      errors.push(`versionRange: ${(error as Error).message}`);
    }
  }

  if (
    typeof input.apiVersion !== 'number' ||
    !Number.isInteger(input.apiVersion) ||
    input.apiVersion < 1
  ) {
    errors.push('apiVersion must be a positive integer');
  }

  if (!Array.isArray(input.methods) || input.methods.some((name) => typeof name !== 'string')) {
    errors.push('methods must be an array of strings');
  } else {
    validateDependencyNames(input.methods, 'methods', errors);
  }
  if (!Array.isArray(input.events) || input.events.some((name) => typeof name !== 'string')) {
    errors.push('events must be an array of strings');
  } else {
    validateDependencyNames(input.events, 'events', errors);
  }

  if (typeof input.digest !== 'string' || !SHA256_RE.test(input.digest)) {
    errors.push('digest must be a 64-character lowercase hex string');
  }

  if (errors.length > 0) return fail(errors);
  return { ok: true, value: input as unknown as ServiceDependency };
}

export function validateServiceDependenciesFile(
  input: unknown,
): ValidationResult<ServiceDependenciesFile> {
  if (!isRecord(input)) return fail(['dependencies file must be an object']);
  const errors: string[] = [];
  rejectUnknownKeys(input, DEPENDENCIES_FILE_KEYS, errors, 'dependencies file');

  if (input.schemaVersion !== 1) errors.push('schemaVersion must be 1');
  if (!Array.isArray(input.dependencies)) {
    errors.push('dependencies must be an array');
  } else {
    input.dependencies.forEach((dependency, index) => {
      const result = validateServiceDependency(dependency);
      if (!result.ok) {
        for (const message of result.errors) errors.push(`dependencies[${index}]: ${message}`);
      }
    });
  }

  if (errors.length > 0) return fail(errors);
  return { ok: true, value: input as unknown as ServiceDependenciesFile };
}

// ---------------------------------------------------------------------------
// Wire envelopes and message limits (spec §7.5, §7.6).
// ---------------------------------------------------------------------------

export type ServiceOutcome = 'not_sent' | 'confirmed' | 'unknown';

export interface ServiceError {
  code: ServiceErrorCode;
  message: string;
  requestId?: string;
  retryable: boolean;
  outcome?: ServiceOutcome;
}

export interface ServiceWireRequest {
  protocolVersion: 1;
  requestId: string;
  sessionId: string;
  operation: 'invoke';
  method: string;
  params: unknown;
  deadlineMs: number;
}

export type ServiceWireResponse =
  | {
      requestId: string;
      sessionId: string;
      ok: true;
      result: unknown;
    }
  | {
      requestId: string;
      sessionId: string;
      ok: false;
      error: ServiceError;
    };

export interface ServiceWireEvent {
  sessionId: string;
  subscriptionId: string;
  instanceId: string;
  seq: number;
  name: string;
  emittedAt: string;
  data: unknown;
}

const OUTCOMES: readonly ServiceOutcome[] = ['not_sent', 'confirmed', 'unknown'];

// Trusted identity is appended by the host or resolved from the session; a
// caller or service must never supply it over the wire (spec §7.5).
const FORBIDDEN_IDENTITY_FIELDS = ['appId', 'accountId', 'leaseId'] as const;

const WIRE_REQUEST_KEYS = new Set<string>([
  'protocolVersion',
  'requestId',
  'sessionId',
  'operation',
  'method',
  'params',
  'deadlineMs',
]);
const WIRE_RESPONSE_KEYS = new Set<string>(['requestId', 'sessionId', 'ok', 'result', 'error']);
const WIRE_EVENT_KEYS = new Set<string>([
  'sessionId',
  'subscriptionId',
  'instanceId',
  'seq',
  'name',
  'emittedAt',
  'data',
]);
const WIRE_ERROR_KEYS = new Set<string>(['code', 'message', 'requestId', 'retryable', 'outcome']);

function rejectIdentityFields(value: Record<string, unknown>, errors: string[], label: string): void {
  for (const field of FORBIDDEN_IDENTITY_FIELDS) {
    if (field in value) {
      errors.push(`${label} must not supply identity field "${field}"`);
    }
  }
}

/**
 * Rejects non-JSON values: cycles, functions, symbols, undefined, bigint,
 * NaN/Infinity, and class instances. JSON values (objects/arrays/primitives)
 * pass.
 */
export function assertJsonSerializable(
  value: unknown,
  path = '$',
  seen: WeakSet<object> = new WeakSet(),
): void {
  if (value === null || typeof value === 'string' || typeof value === 'boolean') return;
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) throw new Error(`${path} contains a non-finite number`);
    return;
  }
  if (typeof value === 'undefined') throw new Error(`${path} is undefined`);
  if (typeof value === 'function') throw new Error(`${path} is a function`);
  if (typeof value === 'symbol') throw new Error(`${path} is a symbol`);
  if (typeof value === 'bigint') throw new Error(`${path} is a bigint`);

  if (seen.has(value)) throw new Error(`${path} contains a circular reference`);
  seen.add(value);

  if (Array.isArray(value)) {
    for (let i = 0; i < value.length; i += 1) {
      assertJsonSerializable(value[i], `${path}[${i}]`, seen);
    }
  } else {
    const prototype = Object.getPrototypeOf(value);
    if (prototype !== Object.prototype && prototype !== null) {
      throw new Error(`${path} is a class instance`);
    }
    const record = value as Record<string, unknown>;
    for (const key of Object.keys(record)) {
      assertJsonSerializable(record[key], `${path}.${key}`, seen);
    }
  }
  seen.delete(value);
}

export function serializeServiceMessage(
  value: unknown,
  maxBytes = MAX_SERVICE_MESSAGE_BYTES,
): string {
  assertJsonSerializable(value);
  const json = JSON.stringify(value);
  const bytes = utf8ByteLength(json);
  if (bytes > maxBytes) {
    throw new Error(`service message is ${bytes} bytes, exceeds ${maxBytes}`);
  }
  return json;
}

function assertMessageEnvelope(input: unknown): string[] | null {
  try {
    serializeServiceMessage(input);
    return null;
  } catch (error) {
    return [(error as Error).message];
  }
}

export function validateWireRequest(input: unknown): ValidationResult<ServiceWireRequest> {
  if (!isRecord(input)) return fail(['request must be an object']);
  const errors: string[] = [];
  rejectUnknownKeys(input, WIRE_REQUEST_KEYS, errors, 'request');
  rejectIdentityFields(input, errors, 'request');

  if (input.protocolVersion !== 1) errors.push('protocolVersion must be 1');
  if (!isUuid(input.requestId)) errors.push('requestId must be a UUID');
  if (!isUuid(input.sessionId)) errors.push('sessionId must be a UUID');
  if (input.operation !== 'invoke') errors.push('operation must be "invoke"');
  if (typeof input.method !== 'string' || input.method.length === 0) {
    errors.push('method must be a non-empty string');
  }
  if (!('params' in input)) errors.push('params is required');
  if (typeof input.deadlineMs !== 'number' || !Number.isFinite(input.deadlineMs)) {
    errors.push('deadlineMs must be a finite number');
  }

  if (errors.length > 0) return fail(errors);
  const envelopeErrors = assertMessageEnvelope(input);
  if (envelopeErrors !== null) return fail(envelopeErrors);
  return { ok: true, value: input as unknown as ServiceWireRequest };
}

export function validateWireResponse(input: unknown): ValidationResult<ServiceWireResponse> {
  if (!isRecord(input)) return fail(['response must be an object']);
  const errors: string[] = [];
  rejectUnknownKeys(input, WIRE_RESPONSE_KEYS, errors, 'response');
  rejectIdentityFields(input, errors, 'response');

  if (!isUuid(input.requestId)) errors.push('requestId must be a UUID');
  if (!isUuid(input.sessionId)) errors.push('sessionId must be a UUID');

  if (input.ok === true) {
    if (!('result' in input)) errors.push('a successful response must include result');
  } else if (input.ok === false) {
    if (!isRecord(input.error)) {
      errors.push('a failed response must include an error object');
    } else {
      rejectUnknownKeys(input.error, WIRE_ERROR_KEYS, errors, 'response.error');
      if (!isServiceErrorCode(input.error.code)) {
        errors.push('error.code must be a known service error code');
      }
      if (typeof input.error.message !== 'string') errors.push('error.message must be a string');
      if (typeof input.error.retryable !== 'boolean') errors.push('error.retryable must be a boolean');
      if (
        'requestId' in input.error &&
        input.error.requestId !== undefined &&
        !isUuid(input.error.requestId)
      ) {
        errors.push('error.requestId must be a UUID');
      }
      if (
        'outcome' in input.error &&
        input.error.outcome !== undefined &&
        !OUTCOMES.includes(input.error.outcome as ServiceOutcome)
      ) {
        errors.push('error.outcome must be not_sent | confirmed | unknown');
      }
    }
  } else {
    errors.push('ok must be a boolean');
  }

  if (errors.length > 0) return fail(errors);
  const envelopeErrors = assertMessageEnvelope(input);
  if (envelopeErrors !== null) return fail(envelopeErrors);
  return { ok: true, value: input as unknown as ServiceWireResponse };
}

export function validateWireEvent(input: unknown): ValidationResult<ServiceWireEvent> {
  if (!isRecord(input)) return fail(['event must be an object']);
  const errors: string[] = [];
  rejectUnknownKeys(input, WIRE_EVENT_KEYS, errors, 'event');
  rejectIdentityFields(input, errors, 'event');

  if (!isUuid(input.sessionId)) errors.push('sessionId must be a UUID');
  if (!isUuid(input.subscriptionId)) errors.push('subscriptionId must be a UUID');
  if (!isUuid(input.instanceId)) errors.push('instanceId must be a UUID');
  if (typeof input.seq !== 'number' || !Number.isInteger(input.seq) || input.seq < 0) {
    errors.push('seq must be a non-negative integer');
  }
  if (typeof input.name !== 'string' || input.name.length === 0) {
    errors.push('name must be a non-empty string');
  }
  if (typeof input.emittedAt !== 'string' || !isIsoTimestamp(input.emittedAt)) {
    errors.push('emittedAt must be an ISO-8601 timestamp');
  }
  if (!('data' in input)) errors.push('data is required');

  if (errors.length > 0) return fail(errors);
  const envelopeErrors = assertMessageEnvelope(input);
  if (envelopeErrors !== null) return fail(envelopeErrors);
  return { ok: true, value: input as unknown as ServiceWireEvent };
}

// ---------------------------------------------------------------------------
// Stable error codes (spec §7.6).
// ---------------------------------------------------------------------------

export const SERVICE_ERROR_CODES = {
  unavailable: 'unavailable',
  invalid_response: 'invalid_response',
  host_incompatible: 'host_incompatible',
  login_required: 'login_required',
  service_not_declared: 'service_not_declared',
  permission_denied: 'permission_denied',
  consent_required: 'consent_required',
  service_not_installed: 'service_not_installed',
  installation_invalid: 'installation_invalid',
  version_mismatch: 'version_mismatch',
  version_conflict: 'version_conflict',
  service_unavailable: 'service_unavailable',
  service_revoked: 'service_revoked',
  policy_expired: 'policy_expired',
  device_mismatch: 'device_mismatch',
  device_busy: 'device_busy',
  control_required: 'control_required',
  control_busy: 'control_busy',
  bluetooth_off: 'bluetooth_off',
  invalid_params: 'invalid_params',
  method_not_found: 'method_not_found',
  timeout: 'timeout',
  cancelled: 'cancelled',
  session_closed: 'session_closed',
  runtime_failed: 'runtime_failed',
  resource_exhausted: 'resource_exhausted',
  device_rejected: 'device_rejected',
  device_timeout: 'device_timeout',
  stop_unconfirmed: 'stop_unconfirmed',
} as const;

export type ServiceErrorCode = (typeof SERVICE_ERROR_CODES)[keyof typeof SERVICE_ERROR_CODES];

const ERROR_CODE_VALUES = new Set<string>(Object.values(SERVICE_ERROR_CODES));

export function isServiceErrorCode(value: unknown): value is ServiceErrorCode {
  return typeof value === 'string' && ERROR_CODE_VALUES.has(value);
}

// ---------------------------------------------------------------------------
// MiniApp-side SDK type surface (types only; runtime SDK is Task 7).
// ---------------------------------------------------------------------------

export type ServiceInstallationStatusValue =
  | 'absent'
  | 'downloading'
  | 'verifying'
  | 'installed'
  | 'failed';

export interface ServiceInstallationStatus {
  serviceId: string;
  status: ServiceInstallationStatusValue;
  installedVersions: string[];
  compatibleVersion: string | null;
  reason?: string;
}

export interface ServiceInstallation {
  installationId: string;
  serviceId: string;
  releaseId: string;
  version: string;
  apiVersion: number;
}

export interface ServiceSubscription {
  readonly subscriptionId: string;
}

export interface ServiceEvent<T> {
  instanceId: string;
  subscriptionId: string;
  seq: number;
  name: string;
  emittedAt: string;
  data: T;
}

/**
 * Runtime-agnostic abort signal. The contract must not depend on the DOM or
 * Node cancellation primitive, because the miniapp SDK runs in Lynx's own JS
 * runtime (no DOM lib). A native cancellation signal remains structurally
 * assignable.
 */
export interface ServiceAbortSignal {
  readonly aborted: boolean;
  addEventListener?(type: 'abort', listener: () => void): void;
  removeEventListener?(type: 'abort', listener: () => void): void;
}

export interface SessionOpenOptions {
  serviceId: string;
  versionRange: string;
  apiVersion: number;
}

export interface SessionServiceHandle {
  readonly serviceId: string;
  readonly instanceId: string;
  readonly sessionId: string;
  readonly version: string;
  readonly apiVersion: number;
  invoke<T = unknown>(options: {
    method: string;
    params?: unknown;
    timeoutMs?: number;
    signal?: ServiceAbortSignal;
  }): Promise<T>;
  on<T = unknown>(
    event: string,
    listener: (event: ServiceEvent<T>) => void,
    options?: { replayLatest?: boolean },
  ): Promise<ServiceSubscription>;
  off(subscription: ServiceSubscription): Promise<void>;
  close(): Promise<void>;
}

export interface ServiceHandle extends SessionServiceHandle {
  readonly deviceId: string;
  acquireControl(): Promise<{ leaseId: string }>;
  releaseControl(): Promise<void>;
}

export interface HostServiceSDK {
  openSession?(options: SessionOpenOptions): Promise<SessionServiceHandle>;
  getInstallation(options: {
    serviceId: string;
    versionRange: string;
    apiVersion: number;
  }): Promise<ServiceInstallationStatus>;
  requestInstall(options: {
    serviceId: string;
    versionRange: string;
    apiVersion: number;
  }): Promise<ServiceInstallation>;
  open(options: {
    serviceId: string;
    versionRange: string;
    apiVersion: number;
    deviceId?: string;
  }): Promise<ServiceHandle>;
}
