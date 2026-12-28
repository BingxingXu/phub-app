import { useState } from '@lynx-js/react';
import './app.css';

export function App() {
  const [count, setCount] = useState(0);
  function increment() {
    'background only';
    setCount((value) => value + 1);
  }

  return (
    <view className="screen">
      <text className="eyebrow">LYNX · STARTER</text>
      <text className="headline">从灵感开始</text>
      <text className="body">这是可交互的 ReactLynx 起始页。同一份代码可在浏览器和 Lynx Explorer 中运行。</text>
      <view className="card">
        <text className="label">点按计数</text>
        <text className="count">{count}</text>
        <view id="increment" className="button" bindtap={increment}>
          <text className="button-label">加一</text>
        </view>
      </view>
    </view>
  );
}
