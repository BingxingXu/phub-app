/** Public, credential-free API shared by Lynx and the Android WebView game runtime. */
export type AuthScope = 'auth_base' | 'auth_user' | 'auth_email' | 'auth_union' | 'auth_phone';
export type AuthCode = {
  authCode: string;
  expiresIn: number;
  authSuccessScopes: AuthScope[];
  authErrorScopes: AuthScope[];
};
export type SignInOptions = { scopes: readonly ('auth_base' | 'auth_user')[] };
/** Per-application identity for local use. This is not a server credential. */
export type SignedInUser = {
  openId: string;
  nickname?: string;
  avatarUrl?: string;
  authSuccessScopes: AuthScope[];
  authErrorScopes: AuthScope[];
};
export type AuthSetting = { granted: AuthScope[] };
export type AuthStateChange = { type: 'grants_changed' | 'account_changed' | 'logged_out' };
export type AuthOptions = { scopes: readonly AuthScope[] };
export type AuthRequest =
  | { op: 'signIn'; scopes: AuthScope[] }
  | { op: 'authorize'; scopes: AuthScope[] }
  | { op: 'revoke'; scope?: AuthScope }
  | { op: 'getUserInfo' | 'getPhoneNumber' | 'getSetting' | 'openSetting' |
      'checkSession' | 'logout' | 'getAnonymousId' };

export interface HostAuth {
  /** PHub manages the session. Request auth_user explicitly to read the profile. */
  signIn(options?: SignInOptions): Promise<SignedInUser>;
  getAuthCode(options: AuthOptions): Promise<AuthCode>;
  login(options?: AuthOptions): Promise<AuthCode>;
  /** Requires an existing auth_user grant. */
  getUserInfo(): Promise<{nickname: string; avatarUrl: string}>;
  /** Always requires confirmation. Send this single-use code to your backend. */
  getPhoneNumber(): Promise<AuthCode>;
  getAnonymousId(): Promise<{anonymousId: string}>;
  getSetting(): Promise<AuthSetting>;
  openSetting(): Promise<AuthSetting>;
  /** No scope, or auth_base, revokes all grants for this app. */
  revoke(scope?: AuthScope): Promise<AuthSetting>;
  /** Checks the PHub grant, independent of the developer's own server session. */
  checkSession(): Promise<{valid: boolean}>;
  logout(): Promise<void>;
  onAuthStateChange(listener: (change: AuthStateChange) => void): () => void;
}

export class AuthError extends Error {
  constructor(readonly code: string, message = code) {
    super(message);
    this.name = 'AuthError';
  }
}

const scopes = new Set<AuthScope>(['auth_base','auth_user','auth_union','auth_email','auth_phone']);
function readScopes(value: unknown, code = 'invalid_response'): AuthScope[] {
  if (!Array.isArray(value) || value.length > scopes.size ||
      value.some(name => !scopes.has(name)) || new Set(value).size !== value.length) throw new AuthError(code);
  return [...value];
}
function string(value: unknown): string {
  if (typeof value !== 'string') throw new AuthError('invalid_response');
  return value;
}

export function createHostAuth(
  send: (request: AuthRequest) => Promise<Record<string, unknown>>,
  subscribe: (listener: (event: string) => void) => () => void,
): HostAuth {
  async function authorize(options: AuthOptions): Promise<AuthCode> {
    const requested = readScopes(options?.scopes, 'invalid_scope');
    if (!requested.length || (requested.includes('auth_phone') && requested.length !== 1)) {
      throw new AuthError('invalid_scope');
    }
    const phone = requested[0] === 'auth_phone';
    if (!phone && !requested.includes('auth_base')) requested.unshift('auth_base');
    const response = await send(phone ? {op: 'getPhoneNumber'} : {op: 'authorize', scopes: requested});
    const {authCode, expiresIn} = response;
    if (typeof authCode !== 'string' || !authCode || typeof expiresIn !== 'number' ||
        !Number.isSafeInteger(expiresIn) || expiresIn <= 0) throw new AuthError('invalid_response');
    return {
      authCode, expiresIn,
      authSuccessScopes: readScopes(response.authSuccessScopes),
      authErrorScopes: readScopes(response.authErrorScopes),
    };
  }

  async function settings(request: AuthRequest): Promise<AuthSetting> {
    return {granted: readScopes((await send(request)).granted)};
  }

  return {
    async signIn(options = {scopes:['auth_base']}) {
      const requested = readScopes(options?.scopes, 'invalid_scope');
      if (!requested.length || requested.some(name => name !== 'auth_base' && name !== 'auth_user')) {
        throw new AuthError('invalid_scope');
      }
      if (!requested.includes('auth_base')) requested.unshift('auth_base');
      const response = await send({op:'signIn', scopes:requested}).catch(error => {
        // Hosts predating signIn reject the new operation. Never fall back to a code.
        if (error?.code === 'invalid_argument') throw new AuthError('unsupported');
        throw error;
      });
      const openId = string(response.openId);
      const authSuccessScopes = readScopes(response.authSuccessScopes);
      const authErrorScopes = readScopes(response.authErrorScopes);
      const reported = [...authSuccessScopes, ...authErrorScopes];
      if (!/^open_[a-zA-Z0-9_-]{1,128}$/.test(openId) || !authSuccessScopes.includes('auth_base') ||
          reported.length !== requested.length || !requested.every(scope => reported.includes(scope))) {
        throw new AuthError('invalid_response');
      }
      const user: SignedInUser = {openId, authSuccessScopes, authErrorScopes};
      if (authSuccessScopes.includes('auth_user')) {
        user.nickname = string(response.nickname);
        user.avatarUrl = string(response.avatarUrl);
      }
      return user;
    },
    getAuthCode: authorize,
    login: (options = {scopes:['auth_base']}) => authorize(options),
    getPhoneNumber: () => authorize({scopes:['auth_phone']}),
    async getAnonymousId() {
      const anonymousId = string((await send({op:'getAnonymousId'})).anonymousId);
      if (!anonymousId) throw new AuthError('invalid_response');
      return {anonymousId};
    },
    async getUserInfo() {
      const {nickname, avatarUrl} = await send({op:'getUserInfo'});
      return {nickname: string(nickname), avatarUrl: string(avatarUrl)};
    },
    getSetting: () => settings({op:'getSetting'}),
    openSetting: () => settings({op:'openSetting'}),
    async revoke(scope) {
      if (scope !== undefined && !scopes.has(scope)) throw new AuthError('invalid_scope');
      return settings(scope === undefined ? {op:'revoke'} : {op:'revoke', scope});
    },
    async checkSession() {
      const {valid} = await send({op:'checkSession'});
      if (typeof valid !== 'boolean') throw new AuthError('invalid_response');
      return {valid};
    },
    async logout() { await send({op:'logout'}); },
    onAuthStateChange(listener) {
      return subscribe(type => {
        if (type === 'grants_changed' || type === 'account_changed' || type === 'logged_out') {
          listener({type});
        }
      });
    },
  };
}
