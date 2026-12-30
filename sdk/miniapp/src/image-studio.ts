// Only instructions cross into the host. It owns the image picker, consent, inference and results.
export type StudioRequest = { analysis: string; edit: string };

export function openImageStudio(request: StudioRequest): Promise<boolean | 'opened'> {
  'background only';
  return new Promise((resolve, reject) => {
    const host = typeof NativeModules === 'undefined' ? undefined :
      NativeModules.MiniAppHost as { openImageStudio?: (raw: string, reply: (json: string) => void) => void } | undefined;
    if (!host?.openImageStudio) return reject(Error('unavailable'));
    const { analysis, edit } = request;
    if (![analysis, edit].every(s => s.trim() && s.length <= 2000)) return reject(Error('invalid'));
    // This covers the entire visit, including picking, consent, analysis and editing.
    const timer = setTimeout(() => reject(Error('unavailable')), 1000 * 60 * 45);
    try {
      host.openImageStudio(JSON.stringify({ version: 1, analysis, edit }), raw => {
        clearTimeout(timer);
        try {
          const data = JSON.parse(raw);
          if (data.ok === true && data.opened === true) return resolve('opened');
          if (data.ok !== true || typeof data.completed !== 'boolean') throw Error('unavailable');
          resolve(data.completed);
        } catch (e) { reject(e); }
      });
    } catch (e) { clearTimeout(timer); reject(e); }
  });
}

// Rig asks a per-launch provider for SKILL.md and any referenced Markdown.
// Never accept native paths, credentials, executable handlers or tool grants.
export type RigSkill = {id: string; files: Record<string, string>};
type RigReply = {ok?: boolean; granted?: boolean; completed?: boolean; opened?: boolean};
function rigCall(raw: string): Promise<RigReply> {
  'background only';
  return new Promise((resolve, reject) => {
    const host = typeof NativeModules === 'undefined' ? undefined :
      NativeModules.MiniAppHost as {rig?: (value: string, reply: (json: string) => void) => void} | undefined;
    if (!host?.rig) return reject(Error('unavailable'));
    const timer = setTimeout(() => reject(Error('unavailable')), 1000 * 60 * 45);
    try {
      host.rig(raw, result => {
        clearTimeout(timer);
        try {
          const reply = JSON.parse(result);
          if (reply.ok !== true) throw Error('unavailable');
          resolve(reply);
        } catch (e) { reject(e); }
      });
    } catch (e) { clearTimeout(timer); reject(e); }
  });
}
export async function authorizeRig(): Promise<boolean> {
  'background only';
  return (await rigCall('authorize')).granted === true;
}
export async function runRigSkill(skill: RigSkill, prompt: string, imageEdit?: string): Promise<boolean | 'opened'> {
  'background only';
  const {id, files} = skill;
  if (!/^[a-zA-Z0-9_-]{1,64}$/.test(id) || !files['SKILL.md'] ||
      !prompt.trim() || prompt.length > 2000 ||
      (imageEdit !== undefined && (!imageEdit.trim() || imageEdit.length > 2000))) throw Error('invalid');
  const reply = await rigCall(JSON.stringify({version: 2, skill: {id, files}, analysis: prompt, edit: imageEdit ?? ''}));
  if (reply.opened === true) return 'opened';
  if (typeof reply.completed !== 'boolean') throw Error('unavailable');
  return reply.completed;
}
