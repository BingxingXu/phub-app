import { useEffect, useState } from '@lynx-js/react';
import { getHostCapabilitySDK, HostCapabilityError } from './host';
import './host-video-permissions.css';

/** Shared recovery action; opening this sheet never grants a capability automatically. */
export function HostVideoPermission(props: { error: unknown; onGranted: () => void }) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  useEffect(() => { setMessage(''); }, [props.error]);
  if (!(props.error instanceof HostCapabilityError) ||
      !['consent_required', 'not_declared', 'host_not_allowed'].includes(props.error.code)) return null;

  async function open() {
    'background only';
    if (busy) return;
    setBusy(true);
    setMessage('');
    try {
      const consent = await getHostCapabilitySDK().permissions.open();
      if (consent.granted.network) props.onGranted();
      else setMessage('网络权限尚未开启，请检查应用声明和授权');
    } catch (error) {
      setMessage(error instanceof Error ? error.message : '无法打开权限，请重试');
    } finally { setBusy(false); }
  }

  return <view className="host-video-permission">
    <view className="host-video-permission-action" catchtap={open}
      accessibility-role="button" accessibility-label="查看网络权限">
      <text className="host-video-permission-label">{busy ? '正在打开…' : '查看网络权限'}</text>
    </view>
    {message ? <text className="host-video-permission-message">{message}</text> : null}
  </view>;
}
