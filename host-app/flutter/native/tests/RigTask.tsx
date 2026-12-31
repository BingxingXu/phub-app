// Copy over src/App.tsx in a disposable SDK miniapp. Launch from the host
// catalogue. The MCP callback cancels before any provider can be contacted.
import {useState} from '@lynx-js/react';
import {createRig} from './rig';
import './app.css';

export function App() {
  const [status, report] = useState('Start');
  async function test() {
    'background only';
    if (status !== 'Start') return;
    report('Authorizing');
    try {
      const rig = createRig();
      if (!await rig.authorize()) return report('Denied');
      const id = 'probe';
      const doc = '---\nname: probe\n---\nRead the palette. 蓝';
      await rig.skills.install({id, files: {'SKILL.md':doc}});
      if (await rig.skills.read(id) !== doc) throw Error('Skill read');
      let initialized = false;
      const task = rig.run({
        skill:id, prompt:'Offline test', tools:['palette'],
        mcp: async (packet):Promise<unknown> => {
          initialized = packet.method === 'initialize';
          await task.cancel();
          return {};
        },
      });
      try {
        await task.result;
        throw Error('Unexpected completion');
      } catch (error) {
        if (!initialized || !(error instanceof Error) || error.message !== 'cancelled') throw error;
      }
      report('Skill / MCP / cancel passed');
    } catch (error) {
      report(String(error));
    }
  }
  return <view className="screen">
    <text className="headline">Lynx / Rig</text>
    <view className="card" bindtap={test}>
      <text className="body">{status}</text>
    </view>
  </view>;
}
