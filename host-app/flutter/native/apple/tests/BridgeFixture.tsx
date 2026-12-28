// Use the sample's public SDK. The only request targets an undeclared host and
// must fail before DNS lookup, network traffic, or a native permission prompt.
import { useEffect } from '@lynx-js/react';
import { getHostCapabilitySDK } from './host';

export function App() {
  useEffect(() => {
    'background only';
    async function verify() {
      const sdk = getHostCapabilitySDK();
      const video = await sdk.video.getSupport();
      const net = await sdk.network.getSupport();
      if (net.capabilities.networkGroups !== 1 || net.capabilities.securePersistence ||
          video.capabilities?.mediaHeaders !== 1 || video.capabilities?.backupSources !== 1 ||
          video.qualityVersion !== 1 || video.capabilities?.splitTracks !== 1) return;
      try {
        await sdk.network.createSession('https://passport.bilibili.com', { group: 'account' });
        return;
      } catch (err) {
        // No foreground window exists. Even a declared group must be refused.
        if ((err as {code?: string}).code !== 'consent_required') return;
      }
      try {
        await sdk.network.request('https://denied.example.com/', { responseType: 'text' });
      } catch (err) {
        if ((err as {code?: string}).code === 'host_not_allowed') {
          NativeModules.MiniAppHost.setNavigationBarColor('#101828', 'white', () => {});
        }
      }
    }
    void verify();
  }, []);
  return <view>
    <image src={String(lynx.__globalProps.cover)} style={{ width: '60px', height: '60px' }} />
    <text>PHub 本地接口测试</text>
  </view>;
}
