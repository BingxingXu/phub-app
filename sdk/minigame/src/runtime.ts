import type { GameAuthRequest } from './game-auth';
import type { LanCommand, LanEvent } from './lan';
export type { LanEvent, LocalRoom } from './lan';
export type { GameAuth } from './game-auth';
export { AuthError, type HostAuth, type SignInOptions, type SignedInUser, type AuthCode, type AuthOptions, type AuthScope, type AuthSetting, type AuthStateChange } from './auth';
import type { AgentContextRequest, AgentContextResponse, AgentContextError } from './agent-context';
export type { AgentConfig, AgentContext, AppAgent, EventOptions, EventReceipt } from './agent-context';
import type { AvatarResult } from './avatar';
export type { AvatarResult, AvatarMotion } from './avatar';
import { startTT } from './tt';
import type { GameEvent } from './game-events';
export { installTT, type TTGameAPI, type MiniGameGlobals } from './tt';
export { type PublicState } from './game-events';
export { type ReadFileOptions } from './resources';
export { storageLimit } from './storage';

export interface GameSpec {
  entrypoint: 'index.html' | 'game.js';
  miniGame: {
    protocol: 1;
    mode: 'html' | 'game';
    engine: 'none' | 'phaser';
    engineVersion?: string;
    renderer: 'web' | 'canvas2d' | 'webgl';
    deviceOrientation: 'portrait' | 'landscape';
    requires: string[];
    webOnly: boolean;
  };
}
export type HostMessage =
  | ({ type: 'lan' } & LanEvent)
  | { type: 'authResult'; id: number; result: Record<string, unknown> }
  | { type: 'authState'; change: string }
  | { type: 'agentContextPullV1'; requestId: number }
  | ({ type: 'agentResult' } & AgentContextResponse)
  | { type: 'avatarResult'; id: number; result: AvatarResult }
  | { type: 'show' | 'hide' | 'destroy' | 'flush' }
  | { type: 'resize'; width: number; height: number; dpr: number }
  | { type: 'storageSaved'; revision: number }
  | { type: 'storageError'; text: string };
export type GameMessage =
  | ({ type: 'lan' } & LanCommand)
  | { type: 'auth'; id: number; request: GameAuthRequest }
  | { type: 'recentProgress'; id: number; frame: string }
  | ({ type: 'agentContext' } & AgentContextRequest)
  | { type: 'avatar'; id: number; method: 'getState' | 'playMotion' | 'setExpression'; name: string }
  | { type: 'ready'; orientation: GameSpec['miniGame']['deviceOrientation'] }
  | { type: 'error'; text: string }
  | GameEvent
  | { type: 'flushed' }
  | { type: 'storage'; json: string; revision: number };

export interface HostPort {
  /** Absolute URL of the validated package directory, including a trailing slash. */
  resourceBase: string;
  safeTop?: number;
  lanV1?: boolean;
  authV1?: boolean;
  recentProgressV1?: boolean;
  agentContext?: boolean;
  agentContextPullV1?: boolean;
  reportAgentError?(error: AgentContextError): void;
  initialStorage: Record<string, unknown>;
  post(message: GameMessage): void;
  onMessage(handler: (message: HostMessage) => void): () => void;
}
export interface GameSession {
  show(): void;
  hide(): void;
  resize(width: number, height: number, dpr: number): void;
  destroy(): void;
}

export function mountGame(spec: GameSpec, port: HostPort): GameSession {
  if (
    spec.miniGame.protocol !== 1 ||
    (spec.miniGame.mode === 'game' ? spec.entrypoint !== 'game.js' : spec.entrypoint !== 'index.html')
  ) {
    throw Error('Invalid MiniGame entry');
  }
  const game = spec.miniGame;
  if (game.renderer === 'webgl' || game.requires?.includes('phaser-native-v1') ||
      game.requires?.includes('phaser-webgl-v1') || (game.engine === 'phaser' && game.webOnly === false)) {
    throw Error('Native Phaser requires a verified host');
  }
  return startTT(port, game).session;
}
