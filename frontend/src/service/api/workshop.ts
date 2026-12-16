import { request } from '../request';

export interface WorkshopHost {
  hostId: string;
  code: string;
  name: string;
  lineName: string;
  state: string;
  recoveryHeartbeatCount: number;
  activeAlertIds: string[];
  lastHeartbeatAt: string | null;
}

export interface HostAlert {
  alertId: string;
  status: 'ACTIVE' | 'RECOVERED';
  detectedAt: string;
  recoveredAt: string | null;
  triggerEvidence: { lastHeartbeatAt: string };
  recoveryEvidence: { heartbeatTimes: string[] };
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
  return request<{ host: WorkshopHost }>({ url: `/hosts/${encodeURIComponent(hostId)}`, signal });
}

export function registerHost(data: HostInput) {
  return request<{ hostId: string; code: string; ingestToken: string }>({ url: '/hosts', method: 'post', data });
}
