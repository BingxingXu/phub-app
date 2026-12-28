import type { PlaybackSample } from './host';

export type WebMediaState = {
  state: 'loading' | 'idle' | 'blocked' | 'paused' | 'load_error' | 'analyzing' | 'playing' | 'unsupported';
  sample?: PlaybackSample;
};

declare module '@lynx-js/types' {
  interface WebviewProps {
    'phub-src'?: string;
    'observe-media'?: boolean;
    bindmediastate?: (event: {detail:{json:string}}) => void;
  }
}

export function HostWebView(props: {
  src: string;
  className?: string;
  observeMedia?: boolean;
  onMediaState?: (value:WebMediaState) => void;
}) {
  return <webview className={props.className} phub-src={props.src} observe-media={props.observeMedia === true}
    bindmediastate={event => {
      'background only';
      const state = JSON.parse(event.detail.json) as WebMediaState;
      props.onMediaState?.(state);
    }} />;
}
