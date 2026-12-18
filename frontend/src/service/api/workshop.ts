import { request } from '../request';

export interface WorkshopHost {
  hostId: string;
  collectorCount: number;
  activeAlertCount: number;
  code: string;
  name: string;
  lineName: string;
  state: string;
  recoveryHeartbeatCount: number;
  activeAlertIds: string[];
  lastHeartbeatAt: string | null;
}

export interface Collector {
  collectorId: string;
  dataState: 'PENDING' | 'FRESH' | 'STALE' | 'UNOBSERVABLE' | 'PAUSED';
  lastLiveSampledAt: string | null;
  lastLiveReceivedAt: string | null;
  code: string;
  name: string;
  state: string;
  recoveryHeartbeatCount: number;
  activeAlertIds: string[];
  lastHeartbeatAt: string | null;
}

export function registerCollector(hostId: string, data: Pick<HostInput, 'code' | 'name'>) {
  return request<{ hostId: string; collectorId: string; code: string; ingestToken: string }>({
    url: `/hosts/${encodeURIComponent(hostId)}/collectors`, method: 'post', data
  });
}

export interface HostAlert {
  type: 'HOST_HEARTBEAT_LOST' | 'COLLECTOR_HEARTBEAT_LOST' | 'DATA_STALE';
  subjectId: string;
  subjectType: 'HOST' | 'COLLECTOR';
  alertId: string;
  status: 'ACTIVE' | 'RECOVERED';
  detectedAt: string;
  recoveredAt: string | null;
  triggerEvidence: {
    lastHeartbeatAt?: string;
    baselineAt?: string;
    lastLiveSampledAt?: string | null;
    lastLiveReceivedAt?: string | null;
  };
  recoveryEvidence: {
    heartbeatTimes?: string[];
    sampleSeq?: number;
    sampledAt?: string;
    receivedAt?: string;
  };
}

export function fetchHostAlerts(hostId: string, page: number, signal: AbortSignal) {
  return request<{ items: HostAlert[]; total: number }>({ url: '/alerts', params: { hostId, page, size: 5 }, signal });
}

export function fetchAlert(id: string, signal: AbortSignal) {
  return request<HostAlert>({ url: `/alerts/${encodeURIComponent(id)}`, signal });
}

export interface HostInput {
  code: string;
  name: string;
  lineName: string;
}

interface HostPage {
  items: WorkshopHost[];
  page: number;
  size: number;
  total: number;
}

export function fetchHosts(params: { page: number; size: number; keyword?: string; state?: string }, signal: AbortSignal) {
  return request<HostPage>({ url: '/hosts', params, signal });
}

export function fetchHost(hostId: string, signal: AbortSignal) {
  return request<{ host: WorkshopHost; collectors: Collector[] }>({ url: `/hosts/${encodeURIComponent(hostId)}`, signal });
}

export function registerHost(data: HostInput) {
  return request<{ hostId: string; code: string; ingestToken: string }>({ url: '/hosts', method: 'post', data });
}

export function rotateIngestCredential(subjectType: 'HOST' | 'COLLECTOR', subjectId: string) {
  return request<{ ingestToken: string }>({
    url: '/ingest-credentials/rotate',
    method: 'post',
    data: { subjectType, subjectId }
  });
}
