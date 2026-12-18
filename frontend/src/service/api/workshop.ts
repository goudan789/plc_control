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
  effectivePauses: string[];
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
  effectivePauses: string[];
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
  workOrderId: string | null;
  pauses?: MonitoringPause[];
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
  return request<{ host: WorkshopHost; collectors: Collector[]; pauses: MonitoringPause[] }>({ url: `/hosts/${encodeURIComponent(hostId)}`, signal });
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

export type WorkOrderStatus = 'UNASSIGNED' | 'IN_PROGRESS' | 'CLOSED';

export interface WorkOrder {
  workOrderId: string;
  workOrderNumber: string;
  alertId: string;
  alertType: HostAlert['type'];
  hostId: string;
  status: WorkOrderStatus;
  assigneeId: string | null;
  assigneeName: string | null;
  createdAt: string;
  updatedAt: string;
  alertRecoveredAt: string | null;
  version: number;
}

export interface WorkOrderDetail extends WorkOrder {
  alert: HostAlert;
  events: {
    action: string;
    actorId: string;
    actorName: string;
    occurredAt: string;
    fromStatus: WorkOrderStatus | null;
    toStatus: WorkOrderStatus;
    detail: string | null;
  }[];
}

export function createWorkOrder(alertId: string, note: string) {
  return request<WorkOrder>({ url: `/alerts/${encodeURIComponent(alertId)}/work-order`, method: 'post', data: { note } });
}

export function fetchWorkOrders(
  params: { page: number; status?: WorkOrderStatus; assigneeId?: string },
  signal: AbortSignal
) {
  return request<{ items: WorkOrder[]; total: number }>({ url: '/work-orders', params, signal });
}

export function claimWorkOrder(id: string, version: number) {
  return request<WorkOrder>({ url: `/work-orders/${encodeURIComponent(id)}/claim`, method: 'post', data: { version } });
}

export function releaseWorkOrder(id: string, version: number, reason: string) {
  return request<WorkOrder>({ url: `/work-orders/${encodeURIComponent(id)}/release`, method: 'post', data: { version, reason } });
}

export function closeWorkOrder(id: string, version: number, resolution: string) {
  return request<WorkOrder>({ url: `/work-orders/${encodeURIComponent(id)}/close`, method: 'post', data: { version, resolution } });
}

export function fetchWorkOrder(id: string, signal: AbortSignal) {
  return request<WorkOrderDetail>({ url: `/work-orders/${encodeURIComponent(id)}`, signal });
}

export interface MonitoringPause {
  pauseId: string;
  subjectType: 'HOST' | 'COLLECTOR';
  subjectId: string;
  actorId: string;
  reason: string;
  startedAt: string;
  endsAt: string;
  actualEndedAt: string | null;
  endedBy: string | null;
  endReason: string | null;
  status: 'ACTIVE' | 'ENDED';
}

export function createMonitoringPause(data: {
  subjectType: MonitoringPause['subjectType']; subjectId: string; reason: string; endsAt: string; requestId: string;
}) {
  return request<MonitoringPause>({ url: '/monitoring-pauses', method: 'post', data });
}

export function endMonitoringPause(pauseId: string, reason: string) {
  return request<MonitoringPause>({ url: `/monitoring-pauses/${encodeURIComponent(pauseId)}/end`, method: 'post', data: { reason } });
}
