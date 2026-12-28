import { useEffect, useMemo, useRef, useState, useLynxGlobalEventListener } from '@lynx-js/react';
import type { ReactNode } from '@lynx-js/react';
import { getHostCapabilitySDK, HostCapabilityError } from './host';
import { initialPageTransition, syncPageTransition, finishPageTransition, pageTransitionDuration } from './host-motion-state';
import './host-ui.css';

function globalReducedMotion(): boolean {
  return typeof lynx !== 'undefined' && lynx.__globalProps?.reducedMotion === true;
}

/** The host seeds this prop before render; events handle changes without browser globals. */
export function useHostReducedMotion(): boolean {
  const [reduced, setReduced] = useState(globalReducedMotion);
  const version = useRef(0);
  const update = useMemo(() => (value: unknown) => {
    'background only';
    const setting = typeof value === 'boolean' ? value
      : typeof value === 'object' && value !== null && 'reduced' in value ? value.reduced : undefined;
    if (typeof setting === 'boolean') { version.current++; setReduced(setting); }
  }, []);
  const propsChanged = useMemo(() => () => {
    'background only';
    update(globalReducedMotion());
  }, [update]);
  useLynxGlobalEventListener('hostMotionChanged', update);
  useLynxGlobalEventListener('onGlobalPropsChanged', propsChanged);
  useEffect(() => {
    'background only';
    let active = true;
    const requestedVersion = version.current;
    if (typeof NativeModules !== 'undefined' && NativeModules.MiniAppHost) {
      void getHostCapabilitySDK().motion.get().then((value) => {
        if (active && requestedVersion === version.current) setReduced(value);
      }).catch(() => { /* Old hosts still have the seeded prop. */ });
    }
    return () => { active = false; };
  }, []);
  return reduced;
}

function publishNavigationDepth(depth: 0 | 1): void {
  'background only';
  void getHostCapabilitySDK().navigation.setDepth(depth).catch((error: unknown) => {
    if (error instanceof HostCapabilityError && error.code === 'unavailable') return;
    console.error('Host navigation depth failed', error);
  });
}

export type HostPageStackProps = {
  pageKey: string | null;
  page: ReactNode;
  children: ReactNode;
  onBack?: () => void;
};

/** Root remains attached behind a single detail; only the departing detail survives a pop. */
export function HostPageStack({ pageKey, page, children, onBack }: HostPageStackProps) {
  const reduced = useHostReducedMotion();
  const [snapshot, setSnapshot] = useState(() => ({ transition: initialPageTransition(pageKey, reduced), page }));
  const transition = syncPageTransition(snapshot.transition, pageKey, reduced);
  const detail = pageKey === null ? snapshot.page : page;
  const covered = transition.key !== null;
  const back = useRef({ onBack, covered, exiting: transition.phase === 'exiting', requested: false });

  useEffect(() => {
    'background only';
    back.current = { onBack, covered, exiting: transition.phase === 'exiting', requested: false };
  }, [onBack, covered, transition.revision, transition.phase]);
  const hostBack = useMemo(() => () => {
    'background only';
    const current = back.current;
    if (!current.covered || current.exiting || current.requested || !current.onBack) return;
    current.requested = true;
    current.onBack();
  }, []);
  useLynxGlobalEventListener('hostBack', hostBack);

  useEffect(() => {
    setSnapshot((current) => {
      const next = syncPageTransition(current.transition, pageKey, reduced);
      return { transition: next, page: next.key === null ? null : pageKey === null ? current.page : page };
    });
  }, [pageKey, page, reduced]);

  useEffect(() => {
    const duration = pageTransitionDuration(transition);
    if (!duration) return;
    const revision = transition.revision;
    const timer = setTimeout(() => {
      setSnapshot((current) => {
        const next = finishPageTransition(current.transition, revision);
        return next === current.transition ? current : { transition: next, page: next.key === null ? null : current.page };
      });
    }, duration);
    return () => clearTimeout(timer);
  }, [transition.revision, transition.phase]);

  useEffect(() => {
    'background only';
    // Optional on old hosts/browser; the UI transition itself never depends on this handshake.
    publishNavigationDepth(covered ? 1 : 0);
  }, [covered]);
  useEffect(() => () => {
    'background only';
    publishNavigationDepth(0);
  }, []);

  return (
    <view className="host-page-stack" catchtap={covered ? () => {} : undefined}>
      <view className="host-page-root"
        accessibility-element={false} accessibility-elements-hidden={covered} user-interaction-enabled={!covered}>
        {children}
      </view>
      {covered ? <view key={transition.key!} className={`host-page-detail host-page-${transition.phase}`}
        accessibility-exclusive-focus={true} user-interaction-enabled={transition.phase !== 'exiting'} event-through={false} catchtap={() => {}}>
        {detail}
      </view> : null}
    </view>
  );
}
