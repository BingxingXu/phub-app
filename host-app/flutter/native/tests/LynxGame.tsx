import {useEffect} from '@lynx-js/react';
import {getHostCapabilitySDK} from './host';

export function App() {
  useEffect(() => {
    'background only';
    async function run() {
      const {agent,storage,permissions} = getHostCapabilitySDK();
      try {
        await storage.get('probe');
        return;
      } catch (e) {
        if ((e as {code:string}).code !== 'consent_required') return;
      }
      if (!(await permissions.open()).granted.storage) return;
      await storage.set('probe','访客');
      if ((await storage.get('probe')) !== '访客' ||
          !(await storage.getInfo()).keys.includes('probe') || !await storage.remove('probe')) return;
      await storage.clear();
      if ((await permissions.open()).granted.storage) return;
      const {reply} = await agent.play('只回复 7 加 5 的结果。');
      if (!reply.includes('12')) return;
      const decision = {observation:'向右是出口',actions:[{id:'east',label:'向右'}]};
      if ((await agent.act(decision)).actionId !== 'east') return;
      const seat = await agent.authorizeSeat('pilot');
      if (await seat.choose({...decision,seat:'pilot'}) !== 'east') return;
      await seat.release();
      NativeModules.MiniAppHost.setNavigationBarColor('#101828', 'white', () => {});
    }
    void run();
  }, []);
  return <view><text>Local SDK check</text></view>;
}
