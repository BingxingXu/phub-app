import { useEffect, useState } from '@lynx-js/react';
import { getHostCapabilitySDK } from './host';

export function App() {
  const [message, setMessage] = useState('等待角色加载');
  useEffect(() => {
    let stopped = false;
    const avatar = getHostCapabilitySDK().avatar;
    async function run() {
      const state = await avatar.getState();
      if (stopped) return;
      if (state.status === 'loading') return setTimeout(run, 100);
      const motion = await avatar.playMotion('shake');
      const face = await avatar.setExpression('surprised');
      setMessage([state.status, motion.status, face.status].join(' · '));
    }
    void run();
    return () => { stopped = true; };
  }, []);
  return (
    <view style={{ padding: '40px', backgroundColor: '#eef1ff', height: '100%' }}>
      <text style={{ fontSize: '25px', color: '#283151' }}>Lynx · Avatar SDK</text>
      <text style={{ fontSize: '20px', color: '#127468' }}>{message}</text>
    </view>
  );
}
