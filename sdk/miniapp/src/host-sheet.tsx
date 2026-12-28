import type { ReactNode } from '@lynx-js/react';
import './host-sheet.css';

export function HostFab({label, onTap, active=false}: {label:string; onTap:()=>void; active?:boolean}) {
  return <view className={active?'ph-fab ph-fab-active':'ph-fab'} bindtap={onTap}>
    <text className="ph-fab-label">{label}</text>
  </view>;
}

export function HostBottomSheet({title, children, onDismiss}: {
  title:string; children:ReactNode; onDismiss:()=>void;
}) {
  return <view className="ph-mask">
    <view className="ph-scrim" bindtap={onDismiss}/>
    <view className="ph-panel">
      <view className="ph-grab"/>
      <view className="ph-head"><text className="ph-title">{title}</text>
        <view className="ph-done" bindtap={onDismiss}><text className="ph-done-label">完成</text></view>
      </view>
      <scroll-view scroll-orientation="vertical" className="ph-body">{children}</scroll-view>
    </view>
  </view>;
}
