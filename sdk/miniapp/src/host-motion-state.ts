/** Timer completions carry a revision so an interrupted page can never remove its replacement. */
export type PageTransition = {
  key: string | null;
  target: string | null;
  phase: 'root' | 'entering' | 'active' | 'exiting';
  reduced: boolean;
  revision: number;
};
export function initialPageTransition(key: string | null, reduced: boolean): PageTransition {
  return { key, target: key, phase: key === null ? 'root' : 'active', reduced, revision: 0 };
}
export function syncPageTransition(state: PageTransition, target: string | null, reduced: boolean): PageTransition {
  if (state.target === target && state.reduced === reduced) return state;
  const revision = state.revision + 1;
  if (reduced) return { key: target, target, phase: target === null ? 'root' : 'active', reduced, revision };
  if (target !== null) {
    return { key: target, target, phase: target === state.key && state.phase === 'active' ? 'active' : 'entering', reduced, revision };
  }
  return { key: state.key, target, phase: state.key === null ? 'root' : 'exiting', reduced, revision };
}
export function finishPageTransition(state: PageTransition, revision: number): PageTransition {
  if (state.revision !== revision) return state;
  if (state.phase === 'entering') return { ...state, phase: 'active' };
  if (state.phase === 'exiting') return { ...state, key: null, phase: 'root' };
  return state;
}
export function pageTransitionDuration(state: PageTransition): number {
  return state.phase === 'entering' ? 260 : state.phase === 'exiting' ? 220 : 0;
}
