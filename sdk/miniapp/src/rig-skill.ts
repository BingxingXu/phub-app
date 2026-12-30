// Optional persistence for callers that need editable skills. The native
// storage provider owns partitioning, consent, quota and durable writes.
import {getHostCapabilitySDK} from './host';
import {runRigSkill, type RigSkill} from './image-studio';
export {authorizeRig, runRigSkill, type RigSkill} from './image-studio';

const prefix = 'rig.skill.v1.';
const validId = /^[a-zA-Z0-9_-]{1,64}$/;
function key(id: string) {
  if (!validId.test(id)) throw Error('invalid_skill_id');
  return prefix + id;
}

function validated(id: string, files: Record<string, string>): RigSkill {
  const entries = Object.entries(files);
  if (entries.length > 32 || entries.some(([path, text]) =>
    (path !== 'SKILL.md' && (path.length > 256 ||
      !/^references\/(?:[\w-]{1,64}\/)*[\w-]{1,64}\.md$/.test(path))) ||
    typeof text !== 'string' || !text.trim() || text.includes('\0'))) throw Error('invalid_skill_files');
  const doc = files['SKILL.md']?.replace(/\r\n/g, '\n') ?? '';
  const stop = doc.indexOf('\n---\n', 4);
  const names = doc.slice(4, stop).split('\n').filter(line => line.startsWith('name:'));
  if (!doc.startsWith('---\n') || stop < 0 || names.length !== 1 ||
      names[0].slice(5).trim() !== id || !doc.slice(stop + 5).trim()) throw Error('invalid_skill');
  return {id, files: Object.fromEntries(entries)};
}

type Storage = Pick<ReturnType<typeof getHostCapabilitySDK>['storage'], 'get'|'set'|'remove'|'getInfo'>;
export function rigSkills(storage: Storage = getHostCapabilitySDK().storage) {
  'background only';
  async function read(id: string): Promise<RigSkill | null> {
    const raw = await storage.get(key(id));
    return raw === null ? null : validated(id, JSON.parse(raw));
  }
  return {
    read,
    async write({id, files}: RigSkill) {
      await storage.set(key(id), JSON.stringify(validated(id, files).files));
    },
    async list() {
      return (await storage.getInfo()).keys.filter(k => k.startsWith(prefix))
        .map(k => k.slice(prefix.length)).filter(id => validId.test(id));
    },
    remove(id: string) { return storage.remove(key(id)); },
    async run(id: string, prompt: string, imageEdit?: string) {
      const skill = await read(id);
      if (!skill) throw Error('skill_not_found');
      return runRigSkill(skill, prompt, imageEdit);
    },
  };
}
