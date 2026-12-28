// Generated from shared/contracts/miniservice.ts by bun run sdk:sync. Do not edit.

export type ServiceErrorCode =
  | 'unavailable'
  | 'invalid_response'
  | 'host_incompatible'
  | 'login_required'
  | 'service_not_declared'
  | 'permission_denied'
  | 'consent_required'
  | 'service_not_installed'
  | 'installation_invalid'
  | 'version_mismatch'
  | 'version_conflict'
  | 'service_unavailable'
  | 'service_revoked'
  | 'policy_expired'
  | 'device_mismatch'
  | 'device_busy'
  | 'control_required'
  | 'control_busy'
  | 'bluetooth_off'
  | 'invalid_params'
  | 'method_not_found'
  | 'timeout'
  | 'cancelled'
  | 'session_closed'
  | 'runtime_failed'
  | 'resource_exhausted'
  | 'device_rejected'
  | 'device_timeout'
  | 'stop_unconfirmed';

export type ServiceOutcome = 'not_sent' | 'confirmed' | 'unknown';

export interface ServiceError {
  code: ServiceErrorCode;
  message: string;
  requestId?: string;
  retryable: boolean;
  outcome?: ServiceOutcome;
}

export type ServiceInstallationStatusValue =
  | 'absent'
  | 'downloading'
  | 'verifying'
  | 'installed'
  | 'failed';

export interface ServiceInstallationStatus {
  serviceId: string;
  status: ServiceInstallationStatusValue;
  installedVersions: string[];
  compatibleVersion: string | null;
  reason?: string;
}

export interface ServiceInstallation {
  installationId: string;
  serviceId: string;
  releaseId: string;
  version: string;
  apiVersion: number;
}

export interface ServiceSubscription {
  readonly subscriptionId: string;
}

export interface ServiceEvent<T> {
  instanceId: string;
  subscriptionId: string;
  seq: number;
  name: string;
  emittedAt: string;
  data: T;
}

export interface ServiceAbortSignal {
  readonly aborted: boolean;
  addEventListener?(type: 'abort', listener: () => void): void;
  removeEventListener?(type: 'abort', listener: () => void): void;
}

export interface SessionOpenOptions {
  serviceId: string;
  versionRange: string;
  apiVersion: number;
}

export interface SessionServiceHandle {
  readonly serviceId: string;
  readonly instanceId: string;
  readonly sessionId: string;
  readonly version: string;
  readonly apiVersion: number;
  invoke<T = unknown>(options: {
    method: string;
    params?: unknown;
    timeoutMs?: number;
    signal?: ServiceAbortSignal;
  }): Promise<T>;
  on<T = unknown>(
    event: string,
    listener: (event: ServiceEvent<T>) => void,
    options?: { replayLatest?: boolean },
  ): Promise<ServiceSubscription>;
  off(subscription: ServiceSubscription): Promise<void>;
  close(): Promise<void>;
}

export interface ServiceHandle extends SessionServiceHandle {
  readonly deviceId: string;
  acquireControl(): Promise<{ leaseId: string }>;
  releaseControl(): Promise<void>;
}

export interface HostServiceSDK {
  openSession?(options: SessionOpenOptions): Promise<SessionServiceHandle>;
  getInstallation(options: {
    serviceId: string;
    versionRange: string;
    apiVersion: number;
  }): Promise<ServiceInstallationStatus>;
  requestInstall(options: {
    serviceId: string;
    versionRange: string;
    apiVersion: number;
  }): Promise<ServiceInstallation>;
  open(options: {
    serviceId: string;
    versionRange: string;
    apiVersion: number;
    deviceId?: string;
  }): Promise<ServiceHandle>;
}
