import { createHash } from 'node:crypto';
import { lstatSync, readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { MAX_SERVICE_MANIFEST_BYTES, MAX_SERVICE_PACKAGE_BYTES, SERVICE_PROTOCOL_VERSION, validateServiceManifest, type ServiceManifest } from './miniservice';
import { parseApiContract, parseDeviceProfile, stableJson } from './service-source';

const digest = (data: string | Buffer) => createHash('sha256').update(data).digest('hex');
export function uuid(data: string) {
  const hex = digest(data);
  return [hex.slice(0, 8), hex.slice(8, 12), '8' + hex.slice(13, 16), 'a' + hex.slice(17, 20), hex.slice(20, 32)].join('-');
}

export function file(path: string, limit = MAX_SERVICE_PACKAGE_BYTES) {
  const stat = lstatSync(path);
  if (!stat.isFile() || stat.size > limit) throw Error('Invalid file or link: ' + path);
  return readFileSync(path);
}

export function requireDirectory(path: string) {
  if (!lstatSync(path).isDirectory()) throw Error('Expected a directory without symlinks: ' + path);
}

export function assemble(meta: Pick<ServiceManifest, 'serviceId'|'version'|'runtime'>, contents: Map<string, Buffer>) {
  const {serviceId, version, runtime} = meta;
  const files = Array.from(contents, ([path, value]) => ({path, sha256:digest(value), bytes:value.length}));
  const base = {schemaVersion:1, artifactType:'miniservice', serviceId, version, apiVersion:1,
    runtime, entrypoint:'service.js', files};
  const buildId = uuid(JSON.stringify(base));
  const releaseId = uuid(serviceId + buildId);
  const profile = contents.get('device-profile.json');
  const manifest = {...base, buildId, releaseId, apiFile:'api.json',
    ...(profile ? {deviceProfileFile:'device-profile.json', capabilities:parseDeviceProfile(profile.toString()).capabilities} : {}),
    files:files.map(f => ({...f, url:'https://apk.invalid/distribution/v1/services/' + serviceId + '/' + releaseId + '/files/' + f.path})),
    policy:{revision:1, state:'active', admission:'public', validUntil:null}};
  const validated = validateServiceManifest(manifest);
  if (!validated.ok) throw Error(validated.errors.join(', '));
  if (Buffer.byteLength(JSON.stringify(manifest)) > MAX_SERVICE_MANIFEST_BYTES) throw Error('Manifest too large');
  return validated.value;
}

// Validate local APK inputs only. Trust in their origin comes from the pinned checkout or artifact digest.
export function readPackage(dir: string, expectedId: string): ServiceManifest {
  requireDirectory(dir);
  const result = validateServiceManifest(JSON.parse(file(join(dir, 'manifest.json'), MAX_SERVICE_MANIFEST_BYTES).toString()));
  if (!result.ok) throw Error(result.errors.join(', '));
  const manifest = result.value;
  if (manifest.serviceId !== expectedId || manifest.runtime.minHostServiceProtocol !== SERVICE_PROTOCOL_VERSION) {
    throw Error('Unexpected service identity or protocol');
  }
  const paths = ['service.js', 'api.json'];
  if (manifest.capabilities) paths.push('device-profile.json');
  if (readdirSync(dir).sort().join('/') !== [...paths, 'manifest.json'].sort().join('/')) throw Error('Unexpected service package files');
  const contents = new Map(paths.map(name => [name, file(join(dir, name))]));
  parseApiContract(contents.get('api.json')!.toString());
  if (stableJson(assemble(manifest, contents)) !== stableJson(manifest)) throw Error('Service package digest or metadata mismatch');
  return manifest;
}
