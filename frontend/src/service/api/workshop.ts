import { request } from '../request';

export interface WorkshopHost {
  hostId: string;
  code: string;
  name: string;
  lineName: string;
  state: string;
  lastHeartbeatAt: string | null;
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
